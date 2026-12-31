//! `aetherdns-ffi`: the C ABI and thin JNI shim for the AetherDNS Rust core.
//!
//! This is the only crate allowed to contain `unsafe` code in the workspace. The
//! C ABI (`c_api`) is the stable boundary used by host tests; the JNI shim
//! (`jni_shim`) wraps the same engine operations one-to-one for the seven
//! Kotlin `NativeBridge` functions.

#![deny(unsafe_op_in_unsafe_fn)]

pub mod c_api;
#[cfg(target_os = "android")]
pub mod jni_shim;

pub use aetherdns_core_rs::resolver::result;
pub use c_api::{
    AetherCallbacks, AetherEngine, OnLogFn, OnStateFn, ProtectSocketFn, aether_engine_destroy,
    aether_engine_last_error, aether_engine_new, aether_engine_on_network_changed,
    aether_engine_start, aether_engine_stats_json, aether_engine_stop, aether_free_string,
};
