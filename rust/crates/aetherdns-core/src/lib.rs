#![forbid(unsafe_code)]
#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used))]
//! AetherDNS Rust core (M0 contracts).
//!
//! This crate contains the pure, platform-independent engine contracts: config
//! validation (schema 1), stats serialization (schema 1), TUN routing
//! constants, and module boundaries for the future data plane. It must never
//! contain `unsafe`, Android, or JNI code.

pub mod config;
pub mod proto;
pub mod resolver;
pub mod transport;
pub mod tun;

/// Version reported in `stats.engineVersion`; matches the workspace version.
pub const ENGINE_VERSION: &str = env!("CARGO_PKG_VERSION");
