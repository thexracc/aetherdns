//! C ABI, handle table, panic containment, and callback dispatch.

use std::collections::HashMap;
use std::ffi::{CStr, CString, c_char, c_int, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::sync::atomic::{AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use aetherdns_core_rs::config::EngineConfig;
use aetherdns_core_rs::resolver::{EngineState, EngineStats, result};

/// Callback invoked before connecting an upstream socket; returns `true` when
/// `VpnService.protect(fd)` succeeded.
pub type ProtectSocketFn = unsafe extern "C" fn(*mut c_void, c_int) -> bool;
/// Callback for engine state transitions (0..=5).
pub type OnStateFn = unsafe extern "C" fn(*mut c_void, c_int);
/// Callback for short log events (level, event code <= 48 chars, message <=
/// 512 bytes).
pub type OnLogFn = unsafe extern "C" fn(*mut c_void, c_int, *const c_char, *const c_char);

/// C callback table passed to [`aether_engine_new`].
#[repr(C)]
#[derive(Clone, Copy)]
pub struct AetherCallbacks {
    /// Opaque caller context forwarded to every callback.
    pub ctx: *mut c_void,
    /// Optional socket-protection callback.
    pub protect_socket: Option<ProtectSocketFn>,
    /// Optional state callback.
    pub on_state: Option<OnStateFn>,
    /// Optional log callback.
    pub on_log: Option<OnLogFn>,
}

// SAFETY: The callback table is an opaque user pointer plus function pointers.
// Thread-safety is part of the C ABI contract: callbacks may be invoked from
// engine threads and must not mutate the table.
unsafe impl Send for AetherCallbacks {}
unsafe impl Sync for AetherCallbacks {}

/// Opaque C handle token. The actual engine state lives in the handle table;
/// this token only carries the generational handle id.
#[repr(C)]
pub struct AetherEngine {
    id: u64,
}

pub(crate) enum CallbackSink {
    C(AetherCallbacks),
    #[cfg(target_os = "android")]
    Jni(crate::jni_shim::JniCallbacks),
}

pub(crate) struct EngineHandle {
    pub(crate) config: EngineConfig,
    pub(crate) state: AtomicI32,
    pub(crate) last_error: Mutex<String>,
    pub(crate) callbacks: CallbackSink,
    pub(crate) network_epoch: AtomicU64,
}

impl EngineHandle {
    pub(crate) fn set_error(&self, message: impl Into<String>) {
        if let Ok(mut guard) = self.last_error.lock() {
            *guard = message.into();
        }
    }

    pub(crate) fn get_error(&self) -> String {
        self.last_error
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_else(|_| "PANIC: last_error lock poisoned".to_string())
    }

    pub(crate) fn set_state(&self, state: EngineState) {
        self.state.store(state as i32, Ordering::SeqCst);
        self.emit_state(state as i32);
    }

    pub(crate) fn current_state(&self) -> EngineState {
        EngineState::from_code(self.state.load(Ordering::SeqCst)).unwrap_or(EngineState::Fatal)
    }

    pub(crate) fn emit_state(&self, state: i32) {
        match &self.callbacks {
            CallbackSink::C(cb) => {
                if let Some(callback) = cb.on_state {
                    let ctx = cb.ctx;
                    // SAFETY: `cb` is the caller-provided table; callback lifetime
                    // is guaranteed by the C contract until destroy.
                    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
                        callback(ctx, state);
                    }));
                }
            }
            #[cfg(target_os = "android")]
            CallbackSink::Jni(callbacks) => callbacks.on_state(state),
        }
    }

    pub(crate) fn emit_log(&self, level: i32, code: &str, message: &str) {
        let code = truncate_utf8(code, 48);
        let message = truncate_utf8(message, 512);
        match &self.callbacks {
            CallbackSink::C(cb) => {
                if let Some(callback) = cb.on_log {
                    let ctx = cb.ctx;
                    let code_str: &str = code.as_ref();
                    let message_str: &str = message.as_ref();
                    let code_c = CString::new(code_str).unwrap_or_default();
                    let msg_c = CString::new(message_str).unwrap_or_default();
                    // SAFETY: pointers are valid for the duration of the call;
                    // C contract forbids retaining them.
                    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
                        callback(ctx, level, code_c.as_ptr(), msg_c.as_ptr());
                    }));
                }
            }
            #[cfg(target_os = "android")]
            CallbackSink::Jni(callbacks) => callbacks.on_log(level, &code, &message),
        }
    }

    // Called by the Android JNI layer (or future transport wiring); host tests
    // exercise only the C ABI surface.
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub(crate) fn protect_socket(&self, fd: i32) -> bool {
        match &self.callbacks {
            CallbackSink::C(cb) => {
                let Some(callback) = cb.protect_socket else {
                    return false;
                };
                let ctx = cb.ctx;
                // SAFETY: callback table is valid until destroy; failures are
                // treated as `false` per the socket-protection contract.
                catch_unwind(AssertUnwindSafe(|| unsafe { callback(ctx, fd) })).unwrap_or(false)
            }
            #[cfg(target_os = "android")]
            CallbackSink::Jni(callbacks) => callbacks.protect_socket(fd),
        }
    }

    pub(crate) fn stats_json(&self) -> String {
        let stats = EngineStats::new(&self.config, self.current_state());
        match stats.to_json() {
            Ok(json) if json.len() <= 16 * 1024 => json,
            _ => {
                // Defensive fallback: a minimal but schema-valid payload.
                format!(
                    r#"{{"schema":1,"engineVersion":"{}","state":"{}"}}"#,
                    aetherdns_core_rs::ENGINE_VERSION,
                    self.current_state().as_str()
                )
            }
        }
    }
}

fn truncate_utf8(input: &str, max_bytes: usize) -> std::borrow::Cow<'_, str> {
    if input.len() <= max_bytes {
        return std::borrow::Cow::Borrowed(input);
    }
    if max_bytes <= 3 {
        let mut end = max_bytes;
        while end > 0 && !input.is_char_boundary(end) {
            end -= 1;
        }
        return std::borrow::Cow::Borrowed(&input[..end]);
    }
    let mut end = max_bytes - 3;
    while end > 0 && !input.is_char_boundary(end) {
        end -= 1;
    }
    let mut truncated = String::with_capacity(end + 3);
    truncated.push_str(&input[..end]);
    truncated.push_str("...");
    std::borrow::Cow::Owned(truncated)
}

static HANDLES: OnceLock<Mutex<HashMap<u64, Arc<EngineHandle>>>> = OnceLock::new();
static NEXT_SEQ: AtomicU64 = AtomicU64::new(0);
// Android `nativeCreate`/`nativeGetLastError(0)` use this slot; the C ABI
// reports create errors synchronously in `err_buf`.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
static LAST_CREATE_ERROR: OnceLock<Mutex<String>> = OnceLock::new();

fn handles() -> &'static Mutex<HashMap<u64, Arc<EngineHandle>>> {
    HANDLES.get_or_init(|| Mutex::new(HashMap::new()))
}

fn next_handle_id() -> u64 {
    let seq = NEXT_SEQ.fetch_add(1, Ordering::Relaxed);
    // Upper 32 bits: non-zero generation; lower 32 bits: slot counter.
    let generation = ((seq >> 32) + 1).min(0x7fff_ffff);
    let slot = seq & 0xffff_ffff;
    (generation << 32) | slot
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn set_last_create_error(message: impl Into<String>) {
    let store = LAST_CREATE_ERROR.get_or_init(|| Mutex::new(String::new()));
    if let Ok(mut guard) = store.lock() {
        *guard = message.into();
    }
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn last_create_error() -> String {
    LAST_CREATE_ERROR
        .get()
        .and_then(|store| store.lock().ok().map(|guard| guard.clone()))
        .unwrap_or_default()
}

pub(crate) fn lookup(id: u64) -> Option<Arc<EngineHandle>> {
    handles()
        .lock()
        .ok()
        .and_then(|table| table.get(&id).cloned())
}

pub(crate) fn create_engine(
    config_json: &str,
    callbacks: CallbackSink,
) -> Result<u64, (i32, String)> {
    let config = EngineConfig::parse(config_json).map_err(|err| {
        (
            result::INVALID_CONFIG,
            format!("INVALID_CONFIG: {}: {}", err.path, err.message),
        )
    })?;
    let id = next_handle_id();
    let handle = Arc::new(EngineHandle {
        config,
        state: AtomicI32::new(EngineState::Created as i32),
        last_error: Mutex::new(String::new()),
        callbacks,
        network_epoch: AtomicU64::new(0),
    });
    let mut table = handles()
        .lock()
        .map_err(|_| (result::PANIC, "PANIC: handle table poisoned".to_string()))?;
    table.insert(id, handle);
    Ok(id)
}

pub(crate) fn destroy_engine(id: u64) -> bool {
    let removed = handles()
        .lock()
        .ok()
        .and_then(|mut table| table.remove(&id));
    if let Some(handle) = removed {
        // Dropping the final Arc releases callback references; stop any future
        // callbacks by marking the state Stopped first.
        handle
            .state
            .store(EngineState::Stopped as i32, Ordering::SeqCst);
        drop(handle);
        true
    } else {
        false
    }
}

pub(crate) fn start_engine(id: u64, tun_fd: i32) -> i32 {
    let Some(handle) = lookup(id) else {
        return result::NOT_RUNNING;
    };
    let state = handle.current_state();
    match state {
        EngineState::Starting | EngineState::Ready | EngineState::Degraded => {
            return result::ALREADY_RUNNING;
        }
        EngineState::Fatal => {
            handle.set_error("RUNTIME: engine is in FATAL state");
            return result::RUNTIME;
        }
        EngineState::Created | EngineState::Stopped => {}
    }
    if tun_fd < 0 {
        handle.set_error("TUN_IO: invalid TUN file descriptor");
        return result::TUN_IO;
    }
    // M0 skeleton: the VPN/TUN data path is implemented in M2. Fail visibly and
    // honestly rather than pretending to be Ready.
    handle.set_error("UNSUPPORTED: VPN data path is not implemented in M0");
    result::UNSUPPORTED
}

pub(crate) fn stop_engine(id: u64) {
    if let Some(handle) = lookup(id) {
        let state = handle.current_state();
        if matches!(
            state,
            EngineState::Ready | EngineState::Degraded | EngineState::Starting
        ) {
            handle.set_state(EngineState::Stopped);
        } else if state != EngineState::Stopped {
            handle
                .state
                .store(EngineState::Stopped as i32, Ordering::SeqCst);
        }
    }
}

pub(crate) fn network_changed(id: u64) {
    if let Some(handle) = lookup(id) {
        let previous = handle.network_epoch.fetch_add(1, Ordering::Relaxed);
        if previous == u64::MAX {
            handle.emit_log(2, "NETWORK_EPOCH_WRAP", "network epoch wrapped");
        }
    }
}

fn write_err_buf(err_buf: *mut c_char, err_buf_len: usize, message: &str) {
    if err_buf.is_null() || err_buf_len == 0 {
        return;
    }
    let bytes = message.as_bytes();
    let copy_len = bytes.len().min(err_buf_len - 1);
    // SAFETY: the caller provides a writable buffer of `err_buf_len` bytes.
    unsafe {
        ptr::copy_nonoverlapping(bytes.as_ptr(), err_buf.cast::<u8>(), copy_len);
        *err_buf.add(copy_len) = 0;
    }
}

fn to_c_string(value: &str) -> *mut c_char {
    match CString::new(value) {
        Ok(cstring) => cstring.into_raw(),
        Err(_) => {
            // Interior NUL: strip it defensively; JSON strings should never hit
            // this because config validation rejects NULs in IDs and paths.
            let cleaned: String = value.chars().filter(|c| *c != '\0').collect();
            CString::new(cleaned)
                .map(CString::into_raw)
                .unwrap_or(ptr::null_mut())
        }
    }
}

/// Create an engine from a `schema: 1` config JSON string.
///
/// Returns null on failure and writes a path-qualified error into `err_buf`.
/// On invalid config the message starts with `INVALID_CONFIG:`.
///
/// # Safety
/// `config_json` must be a valid NUL-terminated UTF-8 C string; `err_buf` must
/// be writable for `err_buf_len` bytes (or null when `err_buf_len` is 0).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_new(
    config_json: *const c_char,
    cb: AetherCallbacks,
    err_buf: *mut c_char,
    err_buf_len: usize,
) -> *mut AetherEngine {
    match catch_unwind(AssertUnwindSafe(|| {
        if config_json.is_null() {
            let msg = "INVALID_CONFIG: config: null config pointer".to_string();
            write_err_buf(err_buf, err_buf_len, &msg);
            return ptr::null_mut();
        }
        // SAFETY: caller guarantees a valid NUL-terminated C string.
        let Ok(json) = (unsafe { CStr::from_ptr(config_json) }).to_str() else {
            let msg = "INVALID_CONFIG: config: invalid UTF-8".to_string();
            write_err_buf(err_buf, err_buf_len, &msg);
            return ptr::null_mut();
        };
        match create_engine(json, CallbackSink::C(cb)) {
            Ok(id) => Box::into_raw(Box::new(AetherEngine { id })),
            Err((_code, msg)) => {
                write_err_buf(err_buf, err_buf_len, &msg);
                ptr::null_mut()
            }
        }
    })) {
        Ok(ptr) => ptr,
        Err(_) => {
            write_err_buf(err_buf, err_buf_len, "PANIC: engine creation panicked");
            ptr::null_mut()
        }
    }
}

/// Start the engine with a borrowed TUN fd. The fd is never closed by Rust.
///
/// # Safety
/// `e` must be a live pointer returned by [`aether_engine_new`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_start(e: *mut AetherEngine, tun_fd: c_int) -> c_int {
    catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return result::NOT_RUNNING;
        }
        // SAFETY: non-null pointer from aether_engine_new is valid until destroy.
        let id = unsafe { (*e).id };
        start_engine(id, tun_fd)
    }))
    .unwrap_or(result::PANIC)
}

/// Stop the engine. Idempotent; leaves the handle valid for stats and destroy.
///
/// # Safety
/// `e` must be a live pointer from [`aether_engine_new`] or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_stop(e: *mut AetherEngine) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return;
        }
        // SAFETY: non-null pointer from aether_engine_new is valid until destroy.
        let id = unsafe { (*e).id };
        stop_engine(id);
    }));
}

/// Destroy the engine and release callback references. Null is a no-op.
///
/// # Safety
/// `e` must be a live pointer from [`aether_engine_new`] or null. After this
/// call the pointer is invalid and must not be reused.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_destroy(e: *mut AetherEngine) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return;
        }
        // SAFETY: caller transfers ownership of the token back to us.
        let token = unsafe { Box::from_raw(e) };
        destroy_engine(token.id);
    }));
}

/// Return a freshly allocated stats JSON string (freed with
/// [`aether_free_string`]). Returns null for an invalid handle or on panic.
///
/// # Safety
/// `e` must be a live pointer from [`aether_engine_new`] or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_stats_json(e: *mut AetherEngine) -> *mut c_char {
    catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return ptr::null_mut();
        }
        // SAFETY: non-null pointer from aether_engine_new is valid until destroy.
        let id = unsafe { (*e).id };
        let Some(handle) = lookup(id) else {
            return ptr::null_mut();
        };
        to_c_string(&handle.stats_json())
    }))
    .unwrap_or(ptr::null_mut())
}

/// Return the last error message for the handle as an allocated string.
///
/// # Safety
/// `e` must be a live pointer from [`aether_engine_new`] or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_last_error(e: *mut AetherEngine) -> *mut c_char {
    catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return ptr::null_mut();
        }
        // SAFETY: non-null pointer from aether_engine_new is valid until destroy.
        let id = unsafe { (*e).id };
        let Some(handle) = lookup(id) else {
            return ptr::null_mut();
        };
        to_c_string(&handle.get_error())
    }))
    .unwrap_or(ptr::null_mut())
}

/// Notify the engine of a network change (fire-and-forget).
///
/// # Safety
/// `e` must be a live pointer from [`aether_engine_new`] or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_engine_on_network_changed(e: *mut AetherEngine) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if e.is_null() {
            return;
        }
        // SAFETY: non-null pointer from aether_engine_new is valid until destroy.
        let id = unsafe { (*e).id };
        network_changed(id);
    }));
}

/// Free a string allocated by `aether_engine_stats_json` or
/// `aether_engine_last_error`. Null is a no-op.
///
/// # Safety
/// `p` must be a pointer returned by one of this crate's string-returning
/// functions (or null), and must not be freed twice.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn aether_free_string(p: *mut c_char) {
    if p.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: pointer came from CString::into_raw in this crate.
        unsafe {
            drop(CString::from_raw(p));
        }
    }));
}
