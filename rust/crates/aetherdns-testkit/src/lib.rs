//! Dev-only fixtures and test helpers for AetherDNS. Never linked into the
//! Android artifact.

#![forbid(unsafe_code)]

use aetherdns_core::config::EngineConfig;
use aetherdns_core::resolver::{EngineState, EngineStats};

/// Minimal valid schema-1 config used across Rust and FFI smoke tests.
pub const MINIMAL_CONFIG_JSON: &str = r#"{
  "schema": 1,
  "primary": {
    "id": "test-udp",
    "protocol": "PLAIN_UDP",
    "addresses": ["9.9.9.9"]
  }
}"#;

/// Parse the minimal config fixture.
pub fn minimal_config() -> Result<EngineConfig, aetherdns_core::config::ConfigError> {
    EngineConfig::parse(MINIMAL_CONFIG_JSON)
}

/// Build a fresh stats snapshot for the minimal config.
pub fn fresh_stats() -> Result<EngineStats, aetherdns_core::config::ConfigError> {
    let config = minimal_config()?;
    Ok(EngineStats::new(&config, EngineState::Created))
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn fixture_is_valid_and_stats_serialize() {
        let stats = fresh_stats().unwrap();
        assert!(stats.to_json().unwrap().contains("\"schema\":1"));
    }
}
