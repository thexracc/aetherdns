//! C ABI, handle table, panic containment, callback dispatch, and the M2
//! runtime/TUN thread orchestration.

use std::collections::HashMap;
use std::ffi::{CStr, CString, c_char, c_int, c_void};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};

use aetherdns_core_rs::config::EngineConfig;
use aetherdns_core_rs::resolver::{
    ClientCtx, Engine, EngineError, EngineState, EngineStats, EventSink, result,
};
use aetherdns_core_rs::transport::{
    ProtectedSocketFactory, SocketProtector, SystemSocketFactory, transports_supported,
};
use aetherdns_core_rs::tun::{
    self, PacketIo, ReadPacket, TunCounters, TunIoError, WaitOutcome, WritePacket,
};
use tokio::sync::mpsc;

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

impl CallbackSink {
    pub(crate) fn emit_state(&self, state: i32) {
        match self {
            Self::C(cb) => {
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
            Self::Jni(callbacks) => callbacks.on_state(state),
        }
    }

    pub(crate) fn emit_log(&self, level: i32, code: &str, message: &str) {
        let code = truncate_utf8(code, 48);
        let message = truncate_utf8(message, 512);
        match self {
            Self::C(cb) => {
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
            Self::Jni(callbacks) => callbacks.on_log(level, &code, &message),
        }
    }

    pub(crate) fn protect_socket(&self, fd: i32) -> bool {
        match self {
            Self::C(cb) => {
                let Some(callback) = cb.protect_socket else {
                    return false;
                };
                let ctx = cb.ctx;
                // SAFETY: callback table is valid until destroy; failures are
                // treated as `false` per the socket-protection contract.
                catch_unwind(AssertUnwindSafe(|| unsafe { callback(ctx, fd) })).unwrap_or(false)
            }
            #[cfg(target_os = "android")]
            Self::Jni(callbacks) => callbacks.protect_socket(fd),
        }
    }
}

struct FfiProtector {
    callbacks: Arc<CallbackSink>,
}

impl SocketProtector for FfiProtector {
    fn protect(&self, fd: i32) -> bool {
        self.callbacks.protect_socket(fd)
    }
}

struct FfiEventSink {
    callbacks: Arc<CallbackSink>,
}

impl EventSink for FfiEventSink {
    fn log(&self, level: i32, event_code: &str, message: &str) {
        self.callbacks.emit_log(level, event_code, message);
    }
}

/// Safe `PacketIo` implementation over a borrowed non-blocking TUN fd plus an
/// owned eventfd. The borrowed TUN fd is never closed here.
struct FfiPacketIo {
    tun_fd: RawFd,
    event_fd: OwnedFd,
}

impl FfiPacketIo {
    fn new(tun_fd: RawFd) -> Result<Self, TunIoError> {
        // SAFETY: `eventfd` is a plain syscall; the returned fd is immediately
        // wrapped in an owning `OwnedFd`.
        let raw = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
        if raw < 0 {
            return Err(TunIoError::fatal("eventfd creation failed"));
        }
        // SAFETY: `raw` is a fresh, valid, owned file descriptor.
        let event_fd = unsafe { OwnedFd::from_raw_fd(raw) };
        Ok(Self { tun_fd, event_fd })
    }

    fn poll(&self, events: i16, timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
        let mut fds = [
            libc::pollfd {
                fd: self.tun_fd,
                events,
                revents: 0,
            },
            libc::pollfd {
                fd: self.event_fd.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        let timeout_ms: c_int = match timeout {
            None => -1,
            Some(duration) => {
                let ms = duration.as_millis();
                if ms == 0 {
                    0
                } else {
                    ms.min(c_int::MAX as u128) as c_int
                }
            }
        };
        loop {
            // SAFETY: `fds` is a valid mutable array of two pollfd entries.
            let rc = unsafe { libc::poll(fds.as_mut_ptr(), 2, timeout_ms) };
            if rc < 0 {
                let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                if errno == libc::EINTR {
                    continue;
                }
                return Err(if errno == libc::EBADF {
                    TunIoError::fatal("TUN poll failed: EBADF")
                } else {
                    TunIoError::transient("TUN poll failed")
                });
            }
            if rc == 0 {
                return Ok(WaitOutcome::Timeout);
            }
            let tun_revents = fds[0].revents;
            let event_revents = fds[1].revents;
            if event_revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR) != 0 {
                return Ok(WaitOutcome::Woken);
            }
            if tun_revents & libc::POLLNVAL != 0 {
                return Err(TunIoError::fatal("TUN fd is not valid"));
            }
            if tun_revents & (libc::POLLIN | libc::POLLOUT | libc::POLLHUP | libc::POLLERR) != 0 {
                return Ok(WaitOutcome::Ready);
            }
            return Ok(WaitOutcome::Timeout);
        }
    }
}

impl PacketIo for FfiPacketIo {
    fn wait_readable(&self, timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
        self.poll(libc::POLLIN, timeout)
    }

    fn wait_writable(&self, timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
        self.poll(libc::POLLOUT, timeout)
    }

    fn read_packet(&self, buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
        // SAFETY: `buf` is writable for its full length; tun_fd is borrowed
        // and only read from.
        let rc = unsafe { libc::read(self.tun_fd, buf.as_mut_ptr().cast::<c_void>(), buf.len()) };
        if rc > 0 {
            return Ok(ReadPacket::Packet(rc as usize));
        }
        if rc == 0 {
            return Ok(ReadPacket::WouldBlock);
        }
        let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        match errno {
            errno
                if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR =>
            {
                Ok(ReadPacket::WouldBlock)
            }
            libc::EBADF | libc::ENODEV => Err(TunIoError::fatal("TUN read failed: EBADF/ENODEV")),
            _ => Err(TunIoError::fatal("TUN read failed")),
        }
    }

    fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
        // SAFETY: `packet` is readable for its full length; tun_fd is
        // borrowed and only written to.
        let rc =
            unsafe { libc::write(self.tun_fd, packet.as_ptr().cast::<c_void>(), packet.len()) };
        if rc >= 0 {
            return Ok(WritePacket::Written(rc as usize));
        }
        let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        match errno {
            errno
                if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR =>
            {
                Ok(WritePacket::WouldBlock)
            }
            libc::EBADF | libc::ENODEV => Err(TunIoError::fatal("TUN write failed: EBADF/ENODEV")),
            _ => Err(TunIoError::transient("TUN write failed")),
        }
    }

    fn wake(&self) {
        let value: u64 = 1;
        // SAFETY: writes 8 bytes from a valid stack variable to our eventfd.
        let _ = unsafe {
            libc::write(
                self.event_fd.as_raw_fd(),
                (&value as *const u64).cast::<c_void>(),
                std::mem::size_of::<u64>(),
            )
        };
    }

    fn clear_wake(&self) {
        let mut value: u64 = 0;
        // SAFETY: reads 8 bytes into a valid stack variable from our eventfd.
        let _ = unsafe {
            libc::read(
                self.event_fd.as_raw_fd(),
                (&mut value as *mut u64).cast::<c_void>(),
                std::mem::size_of::<u64>(),
            )
        };
    }
}

struct RunningEngine {
    runtime: Option<tokio::runtime::Runtime>,
    io: Arc<FfiPacketIo>,
    stop: Arc<AtomicBool>,
    reader: Option<std::thread::JoinHandle<()>>,
    writer: Option<std::thread::JoinHandle<()>>,
    outbound_tx: Option<mpsc::Sender<Vec<u8>>>,
}

pub(crate) struct EngineHandle {
    pub(crate) config: EngineConfig,
    pub(crate) state: AtomicI32,
    pub(crate) last_error: Mutex<String>,
    pub(crate) callbacks: Arc<CallbackSink>,
    pub(crate) network_epoch: AtomicU64,
    running: Mutex<Option<RunningEngine>>,
    last_engine: Mutex<Option<Arc<Engine>>>,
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
        self.callbacks.emit_state(state);
    }

    pub(crate) fn emit_log(&self, level: i32, code: &str, message: &str) {
        self.callbacks.emit_log(level, code, message);
    }

    pub(crate) fn stats_json(&self) -> String {
        let stats = {
            let engine = self.last_engine.lock().ok().and_then(|guard| guard.clone());
            match engine {
                Some(engine) => engine.stats(self.current_state()),
                None => EngineStats::new(&self.config, self.current_state()),
            }
        };
        match stats.to_json() {
            Ok(json) if json.len() <= 16 * 1024 => json,
            _ => format!(
                r#"{{"schema":1,"engineVersion":"{}","state":"{}"}}"#,
                aetherdns_core_rs::ENGINE_VERSION,
                self.current_state().as_str()
            ),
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
        callbacks: Arc::new(callbacks),
        network_epoch: AtomicU64::new(0),
        running: Mutex::new(None),
        last_engine: Mutex::new(None),
    });
    let mut table = handles()
        .lock()
        .map_err(|_| (result::PANIC, "PANIC: handle table poisoned".to_string()))?;
    table.insert(id, handle);
    Ok(id)
}

fn join_bounded(handle: Option<std::thread::JoinHandle<()>>, deadline: Instant) -> bool {
    let Some(handle) = handle else {
        return true;
    };
    while !handle.is_finished() {
        if Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(Duration::from_millis(5));
    }
    let _ = handle.join();
    true
}

fn stop_running(handle: &Arc<EngineHandle>) -> bool {
    let running_opt = match handle.running.lock() {
        Ok(mut guard) => guard.take(),
        Err(_) => None,
    };
    let had_running = running_opt.is_some();
    if let Some(mut running) = running_opt {
        running.stop.store(true, Ordering::SeqCst);
        running.io.wake();
        // Drop the engine-side outbound sender so the writer can observe
        // channel closure after draining/aborting.
        running.outbound_tx.take();
        if let Some(runtime) = running.runtime.take() {
            runtime.shutdown_timeout(Duration::from_secs(2));
        }
        let join_deadline = Instant::now() + Duration::from_secs(2);
        let reader_joined = join_bounded(running.reader.take(), join_deadline);
        let writer_joined = join_bounded(running.writer.take(), join_deadline);
        if !reader_joined || !writer_joined {
            handle.emit_log(
                1,
                "STOP_TIMEOUT",
                "TUN thread did not exit within 2 s; detaching without closing fd",
            );
        }
        // The borrowed tun_fd was never wrapped in an owning descriptor and is
        // untouched here. `running.io` owns only the eventfd.
        drop(running);
    }
    let current = handle.current_state();
    if current == EngineState::Fatal {
        // Fatal is terminal until destroy/recreate; do not mask it as Stopped.
        return had_running;
    }
    if had_running
        || matches!(
            current,
            EngineState::Ready | EngineState::Degraded | EngineState::Starting
        )
    {
        handle.set_state(EngineState::Stopped);
        true
    } else {
        handle
            .state
            .store(EngineState::Stopped as i32, Ordering::SeqCst);
        false
    }
}

pub(crate) fn destroy_engine(id: u64) -> bool {
    let removed = handles()
        .lock()
        .ok()
        .and_then(|mut table| table.remove(&id));
    if let Some(handle) = removed {
        // Stop/join threads before dropping the final callback reference.
        let _ = stop_running(&handle);
        if let Ok(mut engine) = handle.last_engine.lock() {
            *engine = None;
        }
        drop(handle);
        true
    } else {
        false
    }
}

pub(crate) fn start_engine(id: u64, tun_fd: i32) -> i32 {
    start_engine_with_factory(id, tun_fd, None)
}

fn start_engine_with_factory(
    id: u64,
    tun_fd: i32,
    factory_override: Option<Arc<dyn ProtectedSocketFactory>>,
) -> i32 {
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
    // Check descriptor validity without taking ownership.
    // SAFETY: `fcntl(F_GETFL)` only queries the provided descriptor.
    let flags = unsafe { libc::fcntl(tun_fd, libc::F_GETFL) };
    if flags < 0 {
        handle.set_error("TUN_IO: TUN file descriptor is not open");
        return result::TUN_IO;
    }
    if !transports_supported(&handle.config) {
        let protocol =
            if handle.config.primary.protocol != aetherdns_core_rs::config::DnsProtocol::PlainUdp {
                handle.config.primary.protocol
            } else {
                handle
                    .config
                    .fallbacks
                    .iter()
                    .find(|f| f.protocol != aetherdns_core_rs::config::DnsProtocol::PlainUdp)
                    .map(|f| f.protocol)
                    .unwrap_or(aetherdns_core_rs::config::DnsProtocol::PlainUdp)
            };
        handle.set_error(format!(
            "UNSUPPORTED: protocol {} is not implemented in M2",
            protocol.as_str()
        ));
        return result::UNSUPPORTED;
    }
    // Clean up any stale state before starting a new session.
    if handle
        .running
        .lock()
        .map(|guard| guard.is_some())
        .unwrap_or(false)
    {
        let _ = stop_running(&handle);
    }

    let io = match FfiPacketIo::new(tun_fd) {
        Ok(io) => Arc::new(io),
        Err(error) => {
            handle.set_error(format!("RUNTIME: {}", error.message));
            return result::RUNTIME;
        }
    };
    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("aetherdns-io")
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(_) => {
            handle.set_error("RUNTIME: failed to start Tokio runtime");
            return result::RUNTIME;
        }
    };
    let factory: Arc<dyn ProtectedSocketFactory> = match factory_override {
        Some(factory) => factory,
        None => {
            let protector: Arc<dyn SocketProtector> = Arc::new(FfiProtector {
                callbacks: handle.callbacks.clone(),
            });
            Arc::new(SystemSocketFactory::new(protector))
        }
    };
    let tun_counters = Arc::new(TunCounters::default());
    let sink: Arc<dyn EventSink> = Arc::new(FfiEventSink {
        callbacks: handle.callbacks.clone(),
    });
    let engine = match Engine::new(
        handle.config.clone(),
        factory,
        sink.clone(),
        tun_counters.clone(),
    ) {
        Ok(engine) => Arc::new(engine),
        Err(EngineError::UnsupportedProtocol(protocol)) => {
            handle.set_error(format!(
                "UNSUPPORTED: protocol {} is not implemented in M2",
                protocol.as_str()
            ));
            return result::UNSUPPORTED;
        }
        Err(error) => {
            handle.set_error(format!("INVALID_CONFIG: {error}"));
            return result::INVALID_CONFIG;
        }
    };

    let (inbound_tx, mut inbound_rx) =
        mpsc::channel::<tun::ClientDatagram>(tun::TUN_QUEUE_CAPACITY);
    let (outbound_tx, outbound_rx) = mpsc::channel::<Vec<u8>>(tun::TUN_QUEUE_CAPACITY);
    let (fatal_tx, fatal_rx) = std::sync::mpsc::channel::<String>();
    let stop = Arc::new(AtomicBool::new(false));

    // Monitor TUN fatal errors reported by the reader/writer threads.
    let weak: Weak<EngineHandle> = Arc::downgrade(&handle);
    let monitor_stop = stop.clone();
    let monitor_io = io.clone();
    runtime.spawn(async move {
        loop {
            match fatal_rx.try_recv() {
                Ok(message) => {
                    monitor_stop.store(true, Ordering::SeqCst);
                    monitor_io.wake();
                    if let Some(handle) = weak.upgrade() {
                        handle.set_error(message.clone());
                        handle.set_state(EngineState::Fatal);
                        handle.emit_log(0, "tun_io", "fatal TUN I/O error");
                    }
                    break;
                }
                Err(std::sync::mpsc::TryRecvError::Empty) => {
                    if monitor_stop.load(Ordering::Relaxed) {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(20)).await;
                }
                Err(std::sync::mpsc::TryRecvError::Disconnected) => break,
            }
        }
    });

    // Dispatch loop: one spawned task per client datagram so a slow upstream
    // never blocks other queries.
    let dispatch_engine = engine.clone();
    let dispatch_outbound = outbound_tx.clone();
    let dispatch_counters = tun_counters.clone();
    let dispatch_sink = sink.clone();
    let dispatch_stop = stop.clone();
    runtime.spawn(async move {
        while let Some(datagram) = inbound_rx.recv().await {
            if dispatch_stop.load(Ordering::Relaxed) {
                break;
            }
            let engine = dispatch_engine.clone();
            let outbound = dispatch_outbound.clone();
            let counters = dispatch_counters.clone();
            let sink = dispatch_sink.clone();
            tokio::spawn(async move {
                let ctx = ClientCtx {
                    family: datagram.family,
                    client_ip: datagram.client_ip,
                    client_port: datagram.client_port,
                };
                let Some(response_payload) =
                    engine.handle_client_query(ctx, &datagram.payload).await
                else {
                    return;
                };
                match tun::build_reply(&datagram, &response_payload) {
                    Ok(packet) => match outbound.try_send(packet) {
                        Ok(()) => {}
                        Err(mpsc::error::TrySendError::Full(_)) => {
                            counters.backpressure.fetch_add(1, Ordering::Relaxed);
                        }
                        Err(mpsc::error::TrySendError::Closed(_)) => {}
                    },
                    Err(error) => {
                        sink.log(1, "reply_build_failed", &error.to_string());
                    }
                }
            });
        }
    });

    // Emit Starting before launching I/O threads; do not transition to Ready
    // until reader and writer threads have actually entered their loops.
    handle.set_state(EngineState::Starting);
    let reader_ready = Arc::new(AtomicBool::new(false));
    let writer_ready = Arc::new(AtomicBool::new(false));

    let reader = tun::spawn_tun_reader(
        io.clone(),
        stop.clone(),
        tun_counters.clone(),
        inbound_tx,
        handle.config.ipv6,
        Some(fatal_tx.clone()),
        Some(reader_ready.clone()),
    );
    let writer = tun::spawn_tun_writer(
        io.clone(),
        stop.clone(),
        tun_counters,
        outbound_rx,
        Some(fatal_tx),
        Some(writer_ready.clone()),
    );

    if let Ok(mut last_engine) = handle.last_engine.lock() {
        *last_engine = Some(engine.clone());
    }
    let running = RunningEngine {
        runtime: Some(runtime),
        io,
        stop: stop.clone(),
        reader: Some(reader),
        writer: Some(writer),
        outbound_tx: Some(outbound_tx),
    };
    if let Ok(mut guard) = handle.running.lock() {
        *guard = Some(running);
    }
    // Asynchronous readiness notification from a Tokio worker. If stop races
    // with startup the stop flag is checked before publishing Ready.
    let ready_handle = Arc::downgrade(&handle);
    let ready_stop = stop;
    let ready_reader = reader_ready;
    let ready_writer = writer_ready;
    // Publish Ready from a short-lived OS thread once both TUN threads have
    // entered their loops, so nativeStart returns before readiness arrives.
    std::thread::Builder::new()
        .name("aetherdns-ready".to_string())
        .spawn(move || {
            for _ in 0..1000 {
                if ready_stop.load(Ordering::Acquire)
                    || (ready_reader.load(Ordering::Acquire)
                        && ready_writer.load(Ordering::Acquire))
                {
                    break;
                }
                std::thread::sleep(Duration::from_millis(1));
            }
            let Some(handle) = ready_handle.upgrade() else {
                return;
            };
            if ready_stop.load(Ordering::Acquire) {
                return;
            }
            if ready_reader.load(Ordering::Acquire)
                && ready_writer.load(Ordering::Acquire)
                && handle.state.load(Ordering::SeqCst) == EngineState::Starting as i32
            {
                handle.set_state(EngineState::Ready);
            } else if handle.state.load(Ordering::SeqCst) == EngineState::Starting as i32 {
                handle.set_error("RUNTIME: TUN threads did not start");
                handle.set_state(EngineState::Fatal);
            }
        })
        .ok();
    result::OK
}

pub(crate) fn stop_engine(id: u64) {
    if let Some(handle) = lookup(id) {
        let _ = stop_running(&handle);
    }
}

pub(crate) fn network_changed(id: u64) {
    if let Some(handle) = lookup(id) {
        let previous = handle.network_epoch.fetch_add(1, Ordering::Relaxed);
        if previous == u64::MAX {
            handle.emit_log(2, "NETWORK_EPOCH_WRAP", "network epoch wrapped");
        }
        let engine = handle
            .last_engine
            .lock()
            .ok()
            .and_then(|guard| guard.clone());
        if let Some(engine) = engine {
            engine.on_network_changed();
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

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used, clippy::expect_used)]

    use super::*;
    use std::net::SocketAddr;
    use std::sync::atomic::AtomicUsize;
    use std::time::Instant;

    use aetherdns_core_rs::proto::build_simple_query;
    use aetherdns_core_rs::transport::TransportError;
    use aetherdns_core_rs::tun::build_test_ipv4_packet;
    use aetherdns_testkit::LoopbackUdpFixture;
    use tokio::net::UdpSocket;

    /// Redirects every upstream connection to the loopback fixture while
    /// preserving the real `SystemSocketFactory` protect-before-connect path.
    struct RedirectFactory {
        inner: SystemSocketFactory,
        target: SocketAddr,
        requested: Mutex<Vec<SocketAddr>>,
    }

    impl ProtectedSocketFactory for RedirectFactory {
        fn connect_udp(&self, addr: SocketAddr) -> Result<UdpSocket, TransportError> {
            self.requested.lock().map(|mut guard| guard.push(addr)).ok();
            self.inner.connect_udp(self.target)
        }
    }

    #[derive(Default)]
    struct FlowCtx {
        states: Mutex<Vec<i32>>,
        logs: Mutex<Vec<(i32, String, String)>>,
        protect_calls: AtomicUsize,
        protect_connected: Mutex<Vec<bool>>,
    }

    unsafe extern "C" fn flow_protect(ctx: *mut c_void, fd: i32) -> bool {
        // SAFETY: ctx is a live Box<FlowCtx> for the duration of the test.
        let ctx = unsafe { &*(ctx as *const FlowCtx) };
        ctx.protect_calls.fetch_add(1, Ordering::Relaxed);
        let mut addr = std::mem::MaybeUninit::<libc::sockaddr_storage>::zeroed();
        let mut len = std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        // SAFETY: addr/len are writable and fd is a valid socket descriptor.
        let rc =
            unsafe { libc::getpeername(fd, addr.as_mut_ptr().cast::<libc::sockaddr>(), &mut len) };
        if let Ok(mut guard) = ctx.protect_connected.lock() {
            guard.push(rc == 0);
        }
        true
    }

    unsafe extern "C" fn flow_state(ctx: *mut c_void, state: i32) {
        // SAFETY: ctx is a live Box<FlowCtx> for the duration of the test.
        let ctx = unsafe { &*(ctx as *const FlowCtx) };
        if let Ok(mut guard) = ctx.states.lock() {
            guard.push(state);
        }
    }

    unsafe extern "C" fn flow_log(
        ctx: *mut c_void,
        level: i32,
        code: *const c_char,
        message: *const c_char,
    ) {
        // SAFETY: ctx is live and the strings are valid during the callback.
        let ctx = unsafe { &*(ctx as *const FlowCtx) };
        let code = unsafe { CStr::from_ptr(code) }
            .to_string_lossy()
            .into_owned();
        let message = unsafe { CStr::from_ptr(message) }
            .to_string_lossy()
            .into_owned();
        if let Ok(mut guard) = ctx.logs.lock() {
            guard.push((level, code, message));
        }
    }

    fn wait_for(timeout: Duration, mut predicate: impl FnMut() -> bool) -> bool {
        let deadline = Instant::now() + timeout;
        while Instant::now() < deadline {
            if predicate() {
                return true;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        predicate()
    }

    fn read_datagram(fd: i32, timeout_ms: i32) -> Option<Vec<u8>> {
        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: pfd is a valid single-entry pollfd array.
        let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        if rc <= 0 {
            return None;
        }
        let mut buf = [0u8; 4096];
        // SAFETY: buf is writable and fd is the peer side of the socketpair.
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n <= 0 {
            None
        } else {
            Some(buf[..n as usize].to_vec())
        }
    }

    fn write_datagram(fd: i32, bytes: &[u8]) {
        // SAFETY: bytes is readable and fd is the peer side of the socketpair.
        let n = unsafe { libc::write(fd, bytes.as_ptr().cast(), bytes.len()) };
        assert_eq!(n, bytes.len() as isize);
    }

    #[test]
    fn ffi_real_udp_packet_flow_and_repeated_lifecycle() {
        let fixture = LoopbackUdpFixture::answer([198, 51, 100, 42]).unwrap();

        let config_json = r#"{
          "schema": 1,
          "ipv6": true,
          "primary": {
            "id": "redirected-upstream",
            "protocol": "PLAIN_UDP",
            "addresses": ["192.0.2.1"]
          },
          "fallbacks": []
        }"#;

        let ctx = Box::new(FlowCtx::default());
        let ctx_ptr: *mut FlowCtx = Box::into_raw(ctx);
        let callbacks = AetherCallbacks {
            ctx: ctx_ptr.cast::<c_void>(),
            protect_socket: Some(flow_protect),
            on_state: Some(flow_state),
            on_log: Some(flow_log),
        };
        let id = create_engine(config_json, CallbackSink::C(callbacks)).expect("valid config");
        let handle_for_factory = lookup(id).expect("handle");
        let factory = Arc::new(RedirectFactory {
            inner: SystemSocketFactory::new(Arc::new(FfiProtector {
                callbacks: handle_for_factory.callbacks.clone(),
            })),
            target: fixture.addr(),
            requested: Mutex::new(Vec::new()),
        });
        let factory_trait: Arc<dyn ProtectedSocketFactory> = factory.clone();

        let mut fds = [0_i32; 2];
        // SAFETY: socketpair initializes both fds on success.
        let rc = unsafe {
            libc::socketpair(
                libc::AF_UNIX,
                libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                0,
                fds.as_mut_ptr(),
            )
        };
        assert_eq!(rc, 0, "socketpair failed");
        let tun_fd = fds[0];
        let peer_fd = fds[1];

        for cycle in 0..4u16 {
            assert_eq!(
                start_engine_with_factory(id, tun_fd, Some(factory_trait.clone())),
                result::OK,
                "cycle {cycle} start"
            );
            {
                // SAFETY: ctx_ptr is live until the end of the test.
                let ctx = unsafe { &*ctx_ptr };
                assert!(
                    wait_for(Duration::from_secs(2), || {
                        ctx.states
                            .lock()
                            .unwrap()
                            .iter()
                            .filter(|s| **s == 2)
                            .count()
                            > cycle as usize
                    }),
                    "cycle {cycle} never reached Ready"
                );
            }

            let query = build_simple_query(0x4000 + cycle, &["flow", "test"], 1, 1);
            let packet = build_test_ipv4_packet(
                "10.111.222.1".parse().unwrap(),
                50000 + cycle,
                "10.111.222.3".parse().unwrap(),
                53,
                &query,
            );
            write_datagram(peer_fd, &packet);
            let reply = read_datagram(peer_fd, 3000)
                .unwrap_or_else(|| panic!("cycle {cycle} produced no reply"));
            assert_eq!(reply[0], 0x45);
            assert_eq!(reply[9], 17);
            assert_eq!(&reply[12..16], &[10, 111, 222, 3]);
            assert_eq!(&reply[16..20], &[10, 111, 222, 1]);
            let udp = &reply[20..];
            assert_eq!(u16::from_be_bytes([udp[0], udp[1]]), 53);
            assert_eq!(u16::from_be_bytes([udp[2], udp[3]]), 50000 + cycle);
            let dns = &udp[8..];
            assert_eq!(&dns[0..2], &(0x4000 + cycle).to_be_bytes());
            assert_eq!(dns[3] & 0x0f, 0);
            assert!(dns.ends_with(&[198, 51, 100, 42]));

            assert_eq!(
                fixture
                    .wait_for_queries(cycle as usize + 1, Duration::from_secs(2))
                    .len(),
                cycle as usize + 1
            );

            stop_engine(id);
            {
                // SAFETY: ctx_ptr is live until the end of the test.
                let ctx = unsafe { &*ctx_ptr };
                assert!(
                    wait_for(Duration::from_secs(2), || {
                        ctx.states
                            .lock()
                            .unwrap()
                            .iter()
                            .filter(|s| **s == 4)
                            .count()
                            > cycle as usize
                    }),
                    "cycle {cycle} never reached Stopped"
                );
            }
        }

        let requested = factory.requested.lock().unwrap().clone();
        assert_eq!(requested.len(), 4, "one redirect per query cycle");
        assert!(
            requested
                .iter()
                .all(|addr| *addr == "192.0.2.1:53".parse().unwrap())
        );
        {
            // SAFETY: ctx_ptr is live until the end of the test.
            let ctx = unsafe { &*ctx_ptr };
            assert_eq!(ctx.protect_calls.load(Ordering::Relaxed), 4);
            assert!(ctx.protect_connected.lock().unwrap().iter().all(|c| !*c));
            let states = ctx.states.lock().unwrap().clone();
            let start = states.iter().position(|s| *s == 1).unwrap();
            let ready = states.iter().position(|s| *s == 2).unwrap();
            assert!(start < ready, "Starting must precede Ready: {states:?}");
            for (_, code, message) in ctx.logs.lock().unwrap().iter() {
                assert!(code.len() <= 48);
                assert!(message.len() <= 512);
            }
        }

        // Stats reflect the real flows on the last cycle only (counters reset
        // per start since a fresh Engine is constructed each session).
        let handle = lookup(id).unwrap();
        let stats: serde_json::Value = serde_json::from_str(&handle.stats_json()).unwrap();
        assert_eq!(stats["schema"], 1);
        assert_eq!(stats["state"], "STOPPED");
        assert_eq!(stats["queries"], 1);
        assert_eq!(stats["upstreamAttempts"], 1);
        assert_eq!(stats["protectFailures"], 0);
        assert_eq!(stats["resolvers"][0]["id"], "redirected-upstream");
        assert_eq!(stats["rcode"]["NOERROR"], 1);

        destroy_engine(id);
        // No callbacks after destroy.
        let counts = {
            // SAFETY: ctx_ptr is still valid; freed below.
            let ctx = unsafe { &*ctx_ptr };
            (
                ctx.states.lock().unwrap().len(),
                ctx.logs.lock().unwrap().len(),
                ctx.protect_calls.load(Ordering::Relaxed),
            )
        };
        std::thread::sleep(Duration::from_millis(80));
        {
            // SAFETY: ctx_ptr is still valid; freed below.
            let ctx = unsafe { &*ctx_ptr };
            assert_eq!(ctx.states.lock().unwrap().len(), counts.0);
            assert_eq!(ctx.logs.lock().unwrap().len(), counts.1);
            assert_eq!(ctx.protect_calls.load(Ordering::Relaxed), counts.2);
        }
        // SAFETY: descriptors were created by socketpair and are still open.
        unsafe {
            libc::close(tun_fd);
            libc::close(peer_fd);
        }
        // SAFETY: ownership of the context returns exactly once.
        drop(unsafe { Box::from_raw(ctx_ptr) });
    }
}
