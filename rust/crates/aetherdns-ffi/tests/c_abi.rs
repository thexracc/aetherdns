//! Host tests for the stable C ABI (M0 FFI smoke).
#![allow(clippy::unwrap_used, clippy::expect_used)]

use std::ffi::{CStr, CString, c_char, c_void};

use aetherdns_core::{
    AetherCallbacks, aether_engine_destroy, aether_engine_last_error, aether_engine_new,
    aether_engine_on_network_changed, aether_engine_start, aether_engine_stats_json,
    aether_engine_stop, aether_free_string,
};

const VALID_CONFIG: &str = r#"{
  "schema": 1,
  "ipv6": true,
  "primary": {
    "id": "example-udp",
    "protocol": "PLAIN_UDP",
    "addresses": ["9.9.9.9"]
  },
  "fallbacks": []
}"#;

const BAD_CONFIG: &str =
    r#"{"schema":1,"primary":{"id":"bad","protocol":"PLAIN_UDP","addresses":["127.0.0.1"]}}"#;

fn null_callbacks() -> AetherCallbacks {
    AetherCallbacks {
        ctx: std::ptr::null_mut(),
        protect_socket: None,
        on_state: None,
        on_log: None,
    }
}

fn take_string(ptr: *mut c_char) -> String {
    assert!(!ptr.is_null(), "expected allocated string");
    let value = unsafe { CStr::from_ptr(ptr) }.to_str().unwrap().to_string();
    unsafe { aether_free_string(ptr) };
    value
}

#[test]
fn ffi_smoke_create_stats_destroy_without_tun_fd() {
    let config = CString::new(VALID_CONFIG).unwrap();
    let mut err = [0 as c_char; 256];
    let engine = unsafe {
        aether_engine_new(
            config.as_ptr(),
            null_callbacks(),
            err.as_mut_ptr(),
            err.len(),
        )
    };
    assert!(!engine.is_null());

    let stats = take_string(unsafe { aether_engine_stats_json(engine) });
    let value: serde_json::Value = serde_json::from_str(&stats).unwrap();
    assert_eq!(value["schema"], 1);
    assert_eq!(value["engineVersion"], env!("CARGO_PKG_VERSION"));
    assert_eq!(value["state"], "CREATED");
    assert_eq!(value["resolvers"][0]["id"], "example-udp");
    assert_eq!(value["resolvers"][0]["protocol"], "PLAIN_UDP");

    unsafe { aether_engine_stop(engine) };
    let after_stop: serde_json::Value =
        serde_json::from_str(&take_string(unsafe { aether_engine_stats_json(engine) })).unwrap();
    assert_eq!(after_stop["state"], "STOPPED");

    unsafe { aether_engine_destroy(engine) };
}

#[test]
fn bad_config_returns_invalid_config_message() {
    let config = CString::new(BAD_CONFIG).unwrap();
    let mut err = [0 as c_char; 256];
    let engine = unsafe {
        aether_engine_new(
            config.as_ptr(),
            null_callbacks(),
            err.as_mut_ptr(),
            err.len(),
        )
    };
    assert!(engine.is_null());
    let message = unsafe { CStr::from_ptr(err.as_ptr()) }.to_str().unwrap();
    assert!(
        message.starts_with("INVALID_CONFIG:"),
        "unexpected message: {message}"
    );
    assert!(
        message.contains("primary.addresses[0]"),
        "missing path context: {message}"
    );
}

#[test]
fn null_and_malformed_inputs_are_rejected_without_crashing() {
    let mut err = [0 as c_char; 128];
    let engine = unsafe {
        aether_engine_new(
            std::ptr::null(),
            null_callbacks(),
            err.as_mut_ptr(),
            err.len(),
        )
    };
    assert!(engine.is_null());
    assert!(
        unsafe { CStr::from_ptr(err.as_ptr()) }
            .to_str()
            .unwrap()
            .starts_with("INVALID_CONFIG:")
    );

    let invalid_utf8 = [0xff_u8 as c_char, 0];
    let engine = unsafe {
        aether_engine_new(
            invalid_utf8.as_ptr(),
            null_callbacks(),
            err.as_mut_ptr(),
            err.len(),
        )
    };
    assert!(engine.is_null());

    unsafe {
        aether_engine_stop(std::ptr::null_mut());
        aether_engine_destroy(std::ptr::null_mut());
        aether_engine_on_network_changed(std::ptr::null_mut());
        aether_free_string(std::ptr::null_mut());
    }
    assert!(unsafe { aether_engine_stats_json(std::ptr::null_mut()) }.is_null());
    assert!(unsafe { aether_engine_last_error(std::ptr::null_mut()) }.is_null());
    assert_eq!(
        unsafe { aether_engine_start(std::ptr::null_mut(), 0) },
        aetherdns_core::result::NOT_RUNNING
    );
}

#[test]
fn start_rejects_unsupported_protocol_and_invalid_tun_fd_without_closing() {
    // DOT is not implemented in M2 and must be rejected before any TUN use.
    let dot_config = r#"{
      "schema": 1,
      "primary": {
        "id": "dot-example",
        "protocol": "DOT",
        "host": "dns.example",
        "addresses": ["9.9.9.9"]
      },
      "fallbacks": []
    }"#;
    let config = CString::new(dot_config).unwrap();
    let engine =
        unsafe { aether_engine_new(config.as_ptr(), null_callbacks(), std::ptr::null_mut(), 0) };
    assert!(!engine.is_null());
    let code = unsafe { aether_engine_start(engine, -1) };
    assert_eq!(code, aetherdns_core::result::TUN_IO);
    let code = unsafe { aether_engine_start(engine, 0) };
    assert_eq!(code, aetherdns_core::result::UNSUPPORTED);
    let error = take_string(unsafe { aether_engine_last_error(engine) });
    assert!(
        error.starts_with("UNSUPPORTED:"),
        "unexpected error: {error}"
    );
    unsafe {
        aether_engine_on_network_changed(engine);
        aether_engine_destroy(engine);
    }

    let config = CString::new(VALID_CONFIG).unwrap();
    let engine =
        unsafe { aether_engine_new(config.as_ptr(), null_callbacks(), std::ptr::null_mut(), 0) };
    assert!(!engine.is_null());
    let code = unsafe { aether_engine_start(engine, -1) };
    assert_eq!(code, aetherdns_core::result::TUN_IO);
    let error = take_string(unsafe { aether_engine_last_error(engine) });
    assert!(error.starts_with("TUN_IO:"), "unexpected error: {error}");
    unsafe { aether_engine_destroy(engine) };
}

#[test]
fn callbacks_are_accepted_and_context_is_preserved() {
    unsafe extern "C" fn protect(_ctx: *mut c_void, _fd: i32) -> bool {
        true
    }
    unsafe extern "C" fn on_state(_ctx: *mut c_void, _state: i32) {}
    unsafe extern "C" fn on_log(
        _ctx: *mut c_void,
        _level: i32,
        _code: *const c_char,
        _message: *const c_char,
    ) {
    }

    let callbacks = AetherCallbacks {
        ctx: 0x1234 as *mut c_void,
        protect_socket: Some(protect),
        on_state: Some(on_state),
        on_log: Some(on_log),
    };
    let config = CString::new(VALID_CONFIG).unwrap();
    let engine = unsafe { aether_engine_new(config.as_ptr(), callbacks, std::ptr::null_mut(), 0) };
    assert!(!engine.is_null());
    unsafe { aether_engine_destroy(engine) };
}

#[test]
fn concurrent_create_destroy_stress_is_safe() {
    let mut handles = Vec::new();
    for _ in 0..8 {
        handles.push(std::thread::spawn(|| {
            for _ in 0..12 {
                let config = CString::new(VALID_CONFIG).unwrap();
                let engine = unsafe {
                    aether_engine_new(config.as_ptr(), null_callbacks(), std::ptr::null_mut(), 0)
                };
                assert!(!engine.is_null());
                unsafe {
                    aether_engine_stop(engine);
                    aether_engine_destroy(engine);
                }
            }
        }));
    }
    for handle in handles {
        handle.join().unwrap();
    }
}

mod datapath {
    use super::*;
    use std::sync::Mutex;
    use std::time::{Duration, Instant};

    use aetherdns_core_rs::tun::build_test_ipv4_packet;

    #[derive(Default)]
    struct TestCtx {
        states: Mutex<Vec<i32>>,
        logs: Mutex<Vec<(i32, String, String)>>,
        protect_fds: Mutex<Vec<i32>>,
        protect_connected: Mutex<Vec<bool>>,
    }

    unsafe extern "C" fn test_protect(ctx: *mut c_void, fd: i32) -> bool {
        // SAFETY: ctx is the Box<TestCtx> kept alive by the test.
        let ctx = unsafe { &*(ctx as *const TestCtx) };
        let mut addr = std::mem::MaybeUninit::<libc::sockaddr_storage>::zeroed();
        let mut len = std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        // SAFETY: addr/len are writable and fd is a valid socket fd during the call.
        let rc =
            unsafe { libc::getpeername(fd, addr.as_mut_ptr().cast::<libc::sockaddr>(), &mut len) };
        if let Ok(mut fds) = ctx.protect_fds.lock() {
            fds.push(fd);
        }
        if let Ok(mut connected) = ctx.protect_connected.lock() {
            connected.push(rc == 0);
        }
        true
    }

    unsafe extern "C" fn test_state(ctx: *mut c_void, state: i32) {
        // SAFETY: ctx is the Box<TestCtx> kept alive by the test.
        let ctx = unsafe { &*(ctx as *const TestCtx) };
        if let Ok(mut states) = ctx.states.lock() {
            states.push(state);
        }
    }

    unsafe extern "C" fn test_log(
        ctx: *mut c_void,
        level: i32,
        code: *const c_char,
        message: *const c_char,
    ) {
        // SAFETY: ctx is the Box<TestCtx> kept alive by the test; C strings are
        // valid for the duration of the callback.
        let ctx = unsafe { &*(ctx as *const TestCtx) };
        let code = unsafe { CStr::from_ptr(code) }
            .to_string_lossy()
            .into_owned();
        let message = unsafe { CStr::from_ptr(message) }
            .to_string_lossy()
            .into_owned();
        if let Ok(mut logs) = ctx.logs.lock() {
            logs.push((level, code, message));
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

    fn build_client_query() -> Vec<u8> {
        let mut q = Vec::new();
        q.extend_from_slice(&0xabcd_u16.to_be_bytes());
        q.extend_from_slice(&0x0100_u16.to_be_bytes());
        q.extend_from_slice(&1u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&[7, b'e', b'x', b'a', b'm', b'p', b'l', b'e']);
        q.extend_from_slice(&[3, b'c', b'o', b'm']);
        q.push(0);
        q.extend_from_slice(&1u16.to_be_bytes());
        q.extend_from_slice(&1u16.to_be_bytes());
        q
    }

    fn read_one(fd: i32, timeout_ms: i32) -> Option<Vec<u8>> {
        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: pfd is a valid pollfd array of length 1.
        let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        if rc <= 0 {
            return None;
        }
        let mut buf = [0u8; 4096];
        // SAFETY: buf is writable and fd is the peer side of the test socketpair.
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n <= 0 {
            None
        } else {
            Some(buf[..n as usize].to_vec())
        }
    }

    fn write_datagram(fd: i32, bytes: &[u8]) {
        // SAFETY: bytes is readable and fd is the peer side of socketpair.
        let n = unsafe { libc::write(fd, bytes.as_ptr().cast(), bytes.len()) };
        assert_eq!(n, bytes.len() as isize);
    }

    fn build_formerr_query() -> Vec<u8> {
        // 12-byte header with QDCOUNT=0 triggers a synthesized FORMERR.
        let mut q = Vec::new();
        q.extend_from_slice(&0x1111_u16.to_be_bytes());
        q.extend_from_slice(&0x0100_u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q.extend_from_slice(&0u16.to_be_bytes());
        q
    }

    #[test]
    fn ffi_packet_flow_protect_order_counters_and_lifecycle() {
        // 192.0.2.0/24 (TEST-NET-1) is syntactically valid unicast and needs
        // no live network; the FFI test only checks protect-before-connect and
        // the TUN read/parse/write path (synthesized FORMERR reply).
        let config_json = r#"{
          "schema": 1,
          "ipv6": true,
          "primary": {
            "id": "local-upstream",
            "protocol": "PLAIN_UDP",
            "addresses": ["192.0.2.1"]
          },
          "fallbacks": []
        }"#;
        let config = CString::new(config_json).unwrap();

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

        let ctx = Box::new(TestCtx::default());
        let ctx_ptr: *mut TestCtx = Box::into_raw(ctx);
        let callbacks = AetherCallbacks {
            ctx: ctx_ptr.cast::<c_void>(),
            protect_socket: Some(test_protect),
            on_state: Some(test_state),
            on_log: Some(test_log),
        };
        let engine =
            unsafe { aether_engine_new(config.as_ptr(), callbacks, std::ptr::null_mut(), 0) };
        assert!(!engine.is_null());

        assert_eq!(
            unsafe { aether_engine_start(engine, tun_fd) },
            aetherdns_core::result::OK
        );
        {
            // SAFETY: ctx_ptr lives until the end of this test.
            let ctx = unsafe { &*ctx_ptr };
            assert!(wait_for(Duration::from_secs(2), || {
                ctx.states.lock().unwrap().contains(&2)
            }));
            let states = ctx.states.lock().unwrap().clone();
            assert_eq!(states.first().copied(), Some(1), "first state Starting");
            let starting = states.iter().position(|s| *s == 1).unwrap();
            let ready = states.iter().position(|s| *s == 2).unwrap();
            assert!(starting < ready, "Starting must precede Ready: {states:?}");
            assert!(ctx.protect_fds.lock().unwrap().is_empty());
        }

        // Malformed packet and client TCP/53 to virtual DNS are dropped with
        // counters and produce no output.
        write_datagram(peer_fd, &[0x45, 0x00, 0x01]);
        let mut tcp_packet = build_test_ipv4_packet(
            "10.111.222.1".parse().unwrap(),
            50000,
            "10.111.222.3".parse().unwrap(),
            53,
            &[0u8; 20],
        );
        tcp_packet[9] = 6; // TCP
        write_datagram(peer_fd, &tcp_packet);
        assert!(
            read_one(peer_fd, 150).is_none(),
            "dropped packets must not produce output"
        );

        // Synthesized FORMERR proves TUN read -> DNS parse -> TUN write.
        let formerr = build_formerr_query();
        let formerr_packet = build_test_ipv4_packet(
            "10.111.222.1".parse().unwrap(),
            50000,
            "10.111.222.3".parse().unwrap(),
            53,
            &formerr,
        );
        write_datagram(peer_fd, &formerr_packet);
        let reply = read_one(peer_fd, 2000).expect("expected FORMERR reply packet");
        assert_eq!(reply[0], 0x45);
        assert_eq!(reply[9], 17);
        assert_eq!(&reply[12..16], &[10, 111, 222, 3]);
        assert_eq!(&reply[16..20], &[10, 111, 222, 1]);
        let udp = &reply[20..];
        assert_eq!(u16::from_be_bytes([udp[0], udp[1]]), 53);
        assert_eq!(u16::from_be_bytes([udp[2], udp[3]]), 50000);
        let dns = &udp[8..];
        assert_eq!(u16::from_be_bytes([dns[0], dns[1]]), 0x1111);
        assert_eq!(dns[2] & 0x80, 0x80, "QR=1");
        assert_eq!(dns[3] & 0x0f, 1, "FORMERR rcode");

        // A well-formed query creates a protected upstream socket; protect is
        // recorded before connect (getpeername fails with ENOTCONN).
        let query = build_client_query();
        let client_packet = build_test_ipv4_packet(
            "10.111.222.1".parse().unwrap(),
            50000,
            "10.111.222.3".parse().unwrap(),
            53,
            &query,
        );
        write_datagram(peer_fd, &client_packet);
        {
            // SAFETY: ctx_ptr lives until the end of this test.
            let ctx = unsafe { &*ctx_ptr };
            assert!(wait_for(Duration::from_secs(2), || {
                !ctx.protect_fds.lock().unwrap().is_empty()
            }));
            let fds_seen = ctx.protect_fds.lock().unwrap().clone();
            assert!(!fds_seen.is_empty(), "protect must be called");
            let connected = ctx.protect_connected.lock().unwrap().clone();
            assert!(
                connected.iter().all(|c| !*c),
                "protect must be called before connect: {connected:?}"
            );
            let logs = ctx.logs.lock().unwrap().clone();
            for (_, code, message) in &logs {
                assert!(code.len() <= 48, "event code too long: {code}");
                assert!(message.len() <= 512, "message too long: {message}");
                assert!(
                    !message.contains("example"),
                    "qname leaked into log message: {message}"
                );
            }
        }

        let stats: serde_json::Value =
            serde_json::from_str(&take_string(unsafe { aether_engine_stats_json(engine) }))
                .unwrap();
        assert_eq!(stats["schema"], 1);
        assert_eq!(stats["state"], "READY");
        assert_eq!(stats["queries"], 1);
        assert_eq!(stats["upstreamAttempts"], 1);
        assert_eq!(stats["drops"]["ipMalformed"], 1);
        assert_eq!(stats["drops"]["nonUdp"], 1);
        assert_eq!(stats["drops"]["clientTcpUnsupported"], 1);
        assert_eq!(stats["drops"]["dnsMalformed"], 1);
        assert_eq!(stats["resolvers"][0]["id"], "local-upstream");

        unsafe {
            aether_engine_stop(engine);
        }
        wait_for(Duration::from_secs(2), || {
            // SAFETY: ctx_ptr lives until the end of this test.
            let ctx = unsafe { &*ctx_ptr };
            ctx.states.lock().unwrap().last().copied() == Some(4)
        });
        // Idempotent stop and stable state stream.
        let state_count_after_stop = {
            // SAFETY: ctx_ptr lives until end of test.
            let ctx = unsafe { &*ctx_ptr };
            ctx.states.lock().unwrap().len()
        };
        unsafe {
            aether_engine_stop(engine);
        }
        std::thread::sleep(Duration::from_millis(80));
        {
            // SAFETY: ctx_ptr lives until end of test.
            let ctx = unsafe { &*ctx_ptr };
            assert_eq!(ctx.states.lock().unwrap().len(), state_count_after_stop);
        }
        // Rust never closes the borrowed TUN fd.
        // SAFETY: fcntl only queries the descriptor.
        assert!(unsafe { libc::fcntl(tun_fd, libc::F_GETFD) } >= 0);

        // Repeated start after stop works on the same handle.
        assert_eq!(
            unsafe { aether_engine_start(engine, tun_fd) },
            aetherdns_core::result::OK
        );
        {
            // SAFETY: ctx_ptr lives until end of test.
            let ctx = unsafe { &*ctx_ptr };
            assert!(wait_for(Duration::from_secs(2), || {
                ctx.states
                    .lock()
                    .unwrap()
                    .iter()
                    .filter(|s| **s == 2)
                    .count()
                    >= 2
            }));
        }
        unsafe {
            aether_engine_stop(engine);
            aether_engine_destroy(engine);
        }
        std::thread::sleep(Duration::from_millis(80));
        // No callbacks after destroy: record state count, then verify stable.
        let final_state_count = {
            // SAFETY: ctx_ptr is still valid; we free it last.
            let ctx = unsafe { &*ctx_ptr };
            ctx.states.lock().unwrap().len()
        };
        std::thread::sleep(Duration::from_millis(80));
        {
            // SAFETY: ctx_ptr valid until Box::from_raw below.
            let ctx = unsafe { &*ctx_ptr };
            assert_eq!(ctx.states.lock().unwrap().len(), final_state_count);
        }
        // SAFETY: peer side was manually created and is still open.
        unsafe {
            libc::close(tun_fd);
            libc::close(peer_fd);
        }
        // SAFETY: ownership of the context is returned exactly once.
        drop(unsafe { Box::from_raw(ctx_ptr) });
    }
}
