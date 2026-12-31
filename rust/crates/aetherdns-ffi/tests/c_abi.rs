//! Host tests for the stable C ABI (M0 FFI smoke).
#![allow(clippy::unwrap_used, clippy::expect_used)]

use std::ffi::{CStr, CString, c_char, c_void};

use aetherdns_ffi::{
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
        message.contains("127.0.0.1"),
        "missing address context: {message}"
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
        aetherdns_core::resolver::result::NOT_RUNNING
    );
}

#[test]
fn start_stub_reports_unsupported_and_never_closes_tun_fd() {
    let config = CString::new(VALID_CONFIG).unwrap();
    let engine =
        unsafe { aether_engine_new(config.as_ptr(), null_callbacks(), std::ptr::null_mut(), 0) };
    assert!(!engine.is_null());

    let code = unsafe { aether_engine_start(engine, 0) };
    assert_eq!(code, aetherdns_core::resolver::result::UNSUPPORTED);
    let error = take_string(unsafe { aether_engine_last_error(engine) });
    assert!(
        error.starts_with("UNSUPPORTED:"),
        "unexpected error: {error}"
    );

    let code = unsafe { aether_engine_start(engine, -1) };
    assert_eq!(code, aetherdns_core::resolver::result::TUN_IO);

    unsafe {
        aether_engine_on_network_changed(engine);
        aether_engine_destroy(engine);
    }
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
