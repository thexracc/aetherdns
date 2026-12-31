//! Resolver engine state, result codes, and stats schema 1.

use std::collections::BTreeMap;

use serde::Serialize;

use crate::config::{DnsProtocol, EngineConfig};

/// Native result codes (frozen contract, 0..=9).
pub mod result {
    /// Success.
    pub const OK: i32 = 0;
    /// JSON/schema/semantic config error.
    pub const INVALID_CONFIG: i32 = 1;
    /// Start requested on an already-running engine.
    pub const ALREADY_RUNNING: i32 = 2;
    /// Stop/destroy on a stopped/stale handle.
    pub const NOT_RUNNING: i32 = 3;
    /// TUN fd read/write failure.
    pub const TUN_IO: i32 = 4;
    /// Tokio/runtime setup failure.
    pub const RUNTIME: i32 = 5;
    /// Caught panic at the FFI boundary.
    pub const PANIC: i32 = 6;
    /// Socket protect callback failed.
    pub const PROTECT_FAILED: i32 = 7;
    /// Resource limits hit.
    pub const RESOURCE_EXHAUSTED: i32 = 8;
    /// Feature/mode not implemented.
    pub const UNSUPPORTED: i32 = 9;
}

/// Engine state codes (0..=5) and canonical names.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EngineState {
    /// Created, not started.
    Created = 0,
    /// Starting runtime/TUN reader.
    Starting = 1,
    /// Ready and serving.
    Ready = 2,
    /// Running with degraded upstream health.
    Degraded = 3,
    /// Stopped, handle still valid.
    Stopped = 4,
    /// Fatal error; Kotlin must tear down the VPN.
    Fatal = 5,
}

impl EngineState {
    /// Convert from the JNI/C integer code.
    pub const fn from_code(code: i32) -> Option<Self> {
        match code {
            0 => Some(Self::Created),
            1 => Some(Self::Starting),
            2 => Some(Self::Ready),
            3 => Some(Self::Degraded),
            4 => Some(Self::Stopped),
            5 => Some(Self::Fatal),
            _ => None,
        }
    }

    /// Canonical stats string.
    pub const fn as_str(&self) -> &'static str {
        match self {
            Self::Created => "CREATED",
            Self::Starting => "STARTING",
            Self::Ready => "READY",
            Self::Degraded => "DEGRADED",
            Self::Stopped => "STOPPED",
            Self::Fatal => "FATAL",
        }
    }
}

/// Drop/routing counters included in stats.
#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DropCounters {
    /// Malformed IP packets.
    pub ip_malformed: u64,
    /// Fragmented IP packets.
    pub ip_fragment: u64,
    /// Non-UDP packets to the virtual DNS destination (includes client TCP/53).
    pub non_udp: u64,
    /// UDP packets not addressed to port 53.
    pub non_dns: u64,
    /// Packets dropped due to queue backpressure.
    pub backpressure: u64,
    /// Malformed DNS payloads.
    pub dns_malformed: u64,
    /// Packets to an unexpected destination address (defense in depth).
    pub unexpected_destination: u64,
    /// IPv6 packets while IPv6 interception is disabled.
    pub ip_family_disabled: u64,
    /// UDP DNS payloads above the family MTU cap.
    pub oversize_udp: u64,
    /// Client TCP/53 attempts observed and dropped (help counter).
    pub client_tcp_unsupported: u64,
}

/// Cache occupancy counters.
#[derive(Debug, Clone, Default, Serialize)]
pub struct CacheStats {
    /// Cached entries.
    pub entries: u64,
    /// Cached bytes.
    pub bytes: u64,
}

/// Queue occupancy counters.
#[derive(Debug, Clone, Default, Serialize)]
pub struct QueueStats {
    /// Inbound queue depth.
    #[serde(rename = "in")]
    pub inbound: u64,
    /// Outbound queue depth.
    pub out: u64,
}

/// Per-resolver stats.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ResolverStats {
    /// Resolver id.
    pub id: String,
    /// Protocol wire name.
    pub protocol: &'static str,
    /// Median latency of last real-query samples, or null.
    pub latency_ms_p50: Option<u64>,
    /// Cumulative failures.
    pub failures: u64,
    /// Last event code (<= 48 chars) or null.
    pub last_error: Option<String>,
}

/// Stats JSON schema 1 (<= 16 KiB).
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EngineStats {
    /// Schema version (1).
    pub schema: u32,
    /// Rust workspace version.
    pub engine_version: String,
    /// Uppercase engine state.
    pub state: String,
    /// Monotonic uptime since start.
    pub uptime_ms: u64,
    /// Queries accepted.
    pub queries: u64,
    /// Cache hits.
    pub cache_hits: u64,
    /// Cache misses.
    pub cache_misses: u64,
    /// Coalesced in-flight queries.
    pub coalesced: u64,
    /// Upstream attempts.
    pub upstream_attempts: u64,
    /// Timeouts.
    pub timeouts: u64,
    /// Upstream errors.
    pub upstream_errors: u64,
    /// TLS failures.
    pub tls_failures: u64,
    /// Protect callback failures.
    pub protect_failures: u64,
    /// Resource exhaustion events.
    pub resource_exhausted: u64,
    /// Client responses truncated.
    pub truncated_client: u64,
    /// Drop/routing counters.
    pub drops: DropCounters,
    /// Cache counters.
    pub cache: CacheStats,
    /// Queue counters.
    pub queue: QueueStats,
    /// Per-resolver stats.
    pub resolvers: Vec<ResolverStats>,
    /// Response code histogram.
    pub rcode: BTreeMap<String, u64>,
}

impl EngineStats {
    /// Build a fresh stats snapshot for a config and state.
    pub fn new(config: &EngineConfig, state: EngineState) -> Self {
        let mut resolver_stats = Vec::with_capacity(config.fallbacks.len() + 1);
        resolver_stats.push(ResolverStats {
            id: config.primary.id.clone(),
            protocol: config.primary.protocol.as_str(),
            latency_ms_p50: None,
            failures: 0,
            last_error: None,
        });
        for fallback in &config.fallbacks {
            resolver_stats.push(ResolverStats {
                id: fallback.id.clone(),
                protocol: fallback.protocol.as_str(),
                latency_ms_p50: None,
                failures: 0,
                last_error: None,
            });
        }
        Self {
            schema: 1,
            engine_version: crate::ENGINE_VERSION.to_string(),
            state: state.as_str().to_string(),
            uptime_ms: 0,
            queries: 0,
            cache_hits: 0,
            cache_misses: 0,
            coalesced: 0,
            upstream_attempts: 0,
            timeouts: 0,
            upstream_errors: 0,
            tls_failures: 0,
            protect_failures: 0,
            resource_exhausted: 0,
            truncated_client: 0,
            drops: DropCounters::default(),
            cache: CacheStats::default(),
            queue: QueueStats::default(),
            resolvers: resolver_stats,
            rcode: BTreeMap::new(),
        }
    }

    /// Serialize to JSON (schema 1).
    pub fn to_json(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string(self)
    }
}

/// Protocol label helper for forward compatibility in Kotlin-facing contracts.
pub const SUPPORTED_PROTOCOLS: [DnsProtocol; 3] =
    [DnsProtocol::PlainUdp, DnsProtocol::Dot, DnsProtocol::Doh];

#[cfg(test)]
mod tests {
    use super::*;

    const CONFIG: &str =
        r#"{"schema":1,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}}"#;

    #[test]
    fn result_codes_are_frozen() {
        assert_eq!(result::OK, 0);
        assert_eq!(result::INVALID_CONFIG, 1);
        assert_eq!(result::ALREADY_RUNNING, 2);
        assert_eq!(result::NOT_RUNNING, 3);
        assert_eq!(result::TUN_IO, 4);
        assert_eq!(result::RUNTIME, 5);
        assert_eq!(result::PANIC, 6);
        assert_eq!(result::PROTECT_FAILED, 7);
        assert_eq!(result::RESOURCE_EXHAUSTED, 8);
        assert_eq!(result::UNSUPPORTED, 9);
    }

    #[test]
    fn state_codes_are_frozen() {
        let states = [
            (0, EngineState::Created, "CREATED"),
            (1, EngineState::Starting, "STARTING"),
            (2, EngineState::Ready, "READY"),
            (3, EngineState::Degraded, "DEGRADED"),
            (4, EngineState::Stopped, "STOPPED"),
            (5, EngineState::Fatal, "FATAL"),
        ];
        for (code, state, name) in states {
            assert_eq!(EngineState::from_code(code), Some(state));
            assert_eq!(state as i32, code);
            assert_eq!(state.as_str(), name);
        }
        assert_eq!(EngineState::from_code(6), None);
    }

    #[test]
    fn stats_contract_serializes_schema_one() {
        let config = EngineConfig::parse(CONFIG).unwrap();
        let stats = EngineStats::new(&config, EngineState::Created);
        let value: serde_json::Value =
            serde_json::from_str(&stats.to_json().unwrap()).expect("valid json");
        assert_eq!(value["schema"], 1);
        assert_eq!(value["engineVersion"], crate::ENGINE_VERSION);
        assert_eq!(value["state"], "CREATED");
        assert_eq!(value["drops"]["nonUdp"], 0);
        assert_eq!(value["drops"]["unexpectedDestination"], 0);
        assert_eq!(value["drops"]["clientTcpUnsupported"], 0);
        assert_eq!(value["resolvers"][0]["protocol"], "PLAIN_UDP");
        assert!(value.to_string().len() <= 16 * 1024);
    }

    #[test]
    fn stats_roundtrip_is_valid_json_and_protocols_exist() {
        assert_eq!(SUPPORTED_PROTOCOLS.len(), 3);
        assert!(
            serde_json::to_string(&DnsProtocol::Doh)
                .unwrap()
                .contains("DOH")
        );
    }
}
