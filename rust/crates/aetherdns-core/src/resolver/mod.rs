//! Resolver engine state, result codes, and stats schema 1.

use std::collections::{BTreeMap, VecDeque};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::Serialize;
use tokio::sync::Semaphore;
use tokio::time::Instant;

use crate::config::{DnsProtocol, EngineConfig};
use crate::proto::{
    self, ParsedQuery, ShapeOptions, ValidatedResponse, build_error_response, build_upstream_query,
    parse_query, rcode, shape_client_response, validate_response,
};
use crate::transport::{
    ProtectedSocketFactory, TransportCounters, TransportError, UdpTransport, UpstreamTransport,
    resolver_socket_addrs, transports_supported,
};
use crate::tun::{IpFamily, TunCounters};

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

/// Total per-query deadline (6 s).
pub const TOTAL_QUERY_DEADLINE: Duration = Duration::from_millis(6000);
/// Global in-flight upstream query limit.
pub const MAX_GLOBAL_INFLIGHT: usize = 1024;
/// Per-upstream in-flight limit.
pub const MAX_PER_UPSTREAM_INFLIGHT: usize = 256;
/// Maximum DNS payload for IPv4 clients.
pub const CLIENT_IPV4_MAX_DNS: usize = crate::tun::CLIENT_IPV4_MAX_REPLY_PAYLOAD;
/// Maximum DNS payload for IPv6 clients.
pub const CLIENT_IPV6_MAX_DNS: usize = crate::tun::CLIENT_IPV6_MAX_REPLY_PAYLOAD;

/// Minimal client context passed to the resolver engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClientCtx {
    /// Client address family.
    pub family: IpFamily,
    /// Client source address.
    pub client_ip: std::net::IpAddr,
    /// Client UDP source port.
    pub client_port: u16,
}

impl ClientCtx {
    /// Maximum DNS payload the client can receive unfragmented.
    pub const fn family_max(&self) -> usize {
        match self.family {
            IpFamily::V4 => CLIENT_IPV4_MAX_DNS,
            IpFamily::V6 => CLIENT_IPV6_MAX_DNS,
        }
    }
}

/// Event sink for short, redacted diagnostic events (never qnames).
pub trait EventSink: Send + Sync {
    /// Record one event: level (0 error, 1 warn, 2 info, 3 debug), event code
    /// (<= 48 chars), message (<= 512 bytes).
    fn log(&self, level: i32, event_code: &str, message: &str);
}

/// Sink that discards events (unit tests, default).
#[derive(Debug, Default)]
pub struct NoopEventSink;

impl EventSink for NoopEventSink {
    fn log(&self, _level: i32, _event_code: &str, _message: &str) {}
}

/// Engine creation failure.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EngineError {
    /// Protocol not implemented in M2 (only `PLAIN_UDP`).
    UnsupportedProtocol(DnsProtocol),
    /// Resolver address list could not be built.
    InvalidResolver(String),
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::UnsupportedProtocol(protocol) => {
                write!(f, "protocol {} is not implemented in M2", protocol.as_str())
            }
            Self::InvalidResolver(message) => write!(f, "invalid resolver: {message}"),
        }
    }
}

impl std::error::Error for EngineError {}

struct ResolverRuntime {
    id: String,
    protocol: &'static str,
    failures: AtomicU64,
    last_error: Mutex<Option<String>>,
    latency_samples: Mutex<VecDeque<u64>>,
}

impl ResolverRuntime {
    fn new(id: String, protocol: &'static str) -> Self {
        Self {
            id,
            protocol,
            failures: AtomicU64::new(0),
            last_error: Mutex::new(None),
            latency_samples: Mutex::new(VecDeque::with_capacity(10)),
        }
    }

    fn record_failure(&self, code: &str) {
        self.failures.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut guard) = self.last_error.lock() {
            *guard = Some(truncate_event_code(code));
        }
    }

    fn record_success(&self) {
        if let Ok(mut guard) = self.last_error.lock() {
            *guard = None;
        }
    }

    fn record_latency(&self, elapsed: Duration) {
        let millis = elapsed.as_millis().min(u64::MAX as u128) as u64;
        if let Ok(mut guard) = self.latency_samples.lock() {
            if guard.len() >= 10 {
                guard.pop_front();
            }
            guard.push_back(millis);
        }
    }

    fn snapshot(&self) -> ResolverStats {
        let mut samples: Vec<u64> = self
            .latency_samples
            .lock()
            .map(|guard| guard.iter().copied().collect())
            .unwrap_or_default();
        samples.sort_unstable();
        let p50 = if samples.is_empty() {
            None
        } else if samples.len() % 2 == 1 {
            samples.get(samples.len() / 2).copied()
        } else {
            let mid = samples.len() / 2;
            let low = samples.get(mid.saturating_sub(1)).copied().unwrap_or(0);
            let high = samples.get(mid).copied().unwrap_or(low);
            Some(low.saturating_add(high) / 2)
        };
        ResolverStats {
            id: self.id.clone(),
            protocol: self.protocol,
            latency_ms_p50: p50,
            failures: self.failures.load(Ordering::Relaxed),
            last_error: self.last_error.lock().ok().and_then(|g| g.clone()),
        }
    }
}

fn truncate_event_code(code: &str) -> String {
    code.chars().take(48).collect()
}

struct EngineMetrics {
    queries: AtomicU64,
    resource_exhausted: AtomicU64,
    upstream_attempts: AtomicU64,
    timeouts: AtomicU64,
    upstream_errors: AtomicU64,
    truncated_client: AtomicU64,
    dns_malformed: AtomicU64,
    global_inflight: AtomicUsize,
    transport: Arc<TransportCounters>,
    resolvers: Vec<Arc<ResolverRuntime>>,
    rcode: Mutex<BTreeMap<String, u64>>,
}

impl EngineMetrics {
    fn new(config: &EngineConfig, tun_counters: Arc<TunCounters>) -> Self {
        let transport = Arc::new(TransportCounters::default());
        let _ = tun_counters;
        let mut resolvers = Vec::with_capacity(config.fallbacks.len() + 1);
        resolvers.push(Arc::new(ResolverRuntime::new(
            config.primary.id.clone(),
            config.primary.protocol.as_str(),
        )));
        for fallback in &config.fallbacks {
            resolvers.push(Arc::new(ResolverRuntime::new(
                fallback.id.clone(),
                fallback.protocol.as_str(),
            )));
        }
        Self {
            queries: AtomicU64::new(0),
            resource_exhausted: AtomicU64::new(0),
            upstream_attempts: AtomicU64::new(0),
            timeouts: AtomicU64::new(0),
            upstream_errors: AtomicU64::new(0),
            truncated_client: AtomicU64::new(0),
            dns_malformed: AtomicU64::new(0),
            global_inflight: AtomicUsize::new(0),
            transport,
            resolvers,
            rcode: Mutex::new(BTreeMap::new()),
        }
    }

    fn record_rcode(&self, rcode: u16) {
        let name = rcode_name(rcode);
        if let Ok(mut guard) = self.rcode.lock() {
            *guard.entry(name).or_insert(0) += 1;
        }
    }
}

fn rcode_name(code: u16) -> String {
    match code {
        0 => "NOERROR".to_string(),
        1 => "FORMERR".to_string(),
        2 => "SERVFAIL".to_string(),
        3 => "NXDOMAIN".to_string(),
        4 => "NOTIMP".to_string(),
        5 => "REFUSED".to_string(),
        other => format!("RCODE_{other}"),
    }
}

struct InflightGuard<'a> {
    counter: &'a AtomicUsize,
}

impl Drop for InflightGuard<'_> {
    fn drop(&mut self) {
        self.counter.fetch_sub(1, Ordering::Relaxed);
    }
}

/// M2 resolver engine: ordered primary + fallback UDP forwarding with no cache
/// or coalescing, strict validation, fixed admission limits, and 6 s deadline.
pub struct Engine {
    config: EngineConfig,
    transports: Vec<Arc<dyn UpstreamTransport>>,
    semaphores: Vec<Arc<Semaphore>>,
    metrics: Arc<EngineMetrics>,
    tun_counters: Arc<TunCounters>,
    sink: Arc<dyn EventSink>,
    started_at: Instant,
    network_epoch: AtomicU64,
}

impl Engine {
    /// Build an engine from a validated config and injected socket factory.
    /// Rejects DoT/DoH (M3) with [`EngineError::UnsupportedProtocol`].
    pub fn new(
        config: EngineConfig,
        factory: Arc<dyn ProtectedSocketFactory>,
        sink: Arc<dyn EventSink>,
        tun_counters: Arc<TunCounters>,
    ) -> Result<Self, EngineError> {
        if !transports_supported(&config) {
            if config.primary.protocol != DnsProtocol::PlainUdp {
                return Err(EngineError::UnsupportedProtocol(config.primary.protocol));
            }
            if let Some(bad) = config
                .fallbacks
                .iter()
                .find(|fallback| fallback.protocol != DnsProtocol::PlainUdp)
            {
                return Err(EngineError::UnsupportedProtocol(bad.protocol));
            }
        }
        let metrics = Arc::new(EngineMetrics::new(&config, tun_counters.clone()));
        let mut transports: Vec<Arc<dyn UpstreamTransport>> =
            Vec::with_capacity(config.fallbacks.len() + 1);
        let mut semaphores = Vec::with_capacity(config.fallbacks.len() + 1);
        let resolvers: Vec<&crate::config::ResolverConfig> = std::iter::once(&config.primary)
            .chain(config.fallbacks.iter())
            .collect();
        for resolver in resolvers {
            let addresses = resolver_socket_addrs(resolver, config.ipv6).map_err(|_| {
                EngineError::InvalidResolver(format!("{}: invalid addresses", resolver.id))
            })?;
            let transport = UdpTransport::new(
                addresses,
                config.ipv6,
                factory.clone(),
                metrics.transport.clone(),
            );
            transports.push(Arc::new(transport));
            semaphores.push(Arc::new(Semaphore::new(MAX_PER_UPSTREAM_INFLIGHT)));
        }
        Ok(Self {
            config,
            transports,
            semaphores,
            metrics,
            tun_counters,
            sink,
            started_at: Instant::now(),
            network_epoch: AtomicU64::new(0),
        })
    }

    /// Access the config used by this engine.
    pub fn config(&self) -> &EngineConfig {
        &self.config
    }

    /// Access TUN counters shared with the reader/writer threads.
    pub fn tun_counters(&self) -> &Arc<TunCounters> {
        &self.tun_counters
    }

    /// Current network epoch (incremented by [`Self::on_network_changed`]).
    pub fn network_epoch(&self) -> u64 {
        self.network_epoch.load(Ordering::Relaxed)
    }

    /// Notify the engine of a network change (fire-and-forget).
    pub fn on_network_changed(&self) {
        self.network_epoch.fetch_add(1, Ordering::Relaxed);
        for transport in &self.transports {
            transport.on_network_change();
        }
        self.sink
            .log(2, "network_changed", "network change epoch bumped");
    }

    /// Handle one client DNS message. Returns the DNS payload to write back
    /// through the TUN, or `None` when the packet must be dropped silently.
    pub async fn handle_client_query(&self, ctx: ClientCtx, query: &[u8]) -> Option<Vec<u8>> {
        if query.len() > ctx.family_max() {
            self.metrics.dns_malformed.fetch_add(1, Ordering::Relaxed);
            self.sink.log(
                1,
                "drop_oversize_udp",
                "client DNS payload exceeds family limit",
            );
            return None;
        }
        let parsed = match parse_query(query) {
            Ok(parsed) => parsed,
            Err(error) => {
                self.metrics.dns_malformed.fetch_add(1, Ordering::Relaxed);
                self.sink
                    .log(1, error.reason.code(), "client DNS query rejected");
                return error.response;
            }
        };
        self.metrics.queries.fetch_add(1, Ordering::Relaxed);

        // Global admission: immediate SERVFAIL + resource_exhausted at cap.
        if !self.try_admit_global() {
            self.metrics
                .resource_exhausted
                .fetch_add(1, Ordering::Relaxed);
            self.sink.log(
                1,
                "resource_exhausted",
                "global in-flight query limit reached",
            );
            let response = build_error_response(&parsed, u16::from(rcode::SERVFAIL));
            return self.finish_client_response(response, u16::from(rcode::SERVFAIL));
        }
        let _inflight_guard = InflightGuard {
            counter: &self.metrics.global_inflight,
        };

        let overall_deadline = Instant::now() + TOTAL_QUERY_DEADLINE;
        let mut last_failure_response: Option<(Vec<u8>, u16)> = None;

        for (index, transport) in self.transports.iter().enumerate() {
            if Instant::now() >= overall_deadline {
                break;
            }
            let Some(semaphore) = self.semaphores.get(index) else {
                break;
            };
            let permit =
                match tokio::time::timeout_at(overall_deadline, semaphore.clone().acquire_owned())
                    .await
                {
                    Ok(Ok(permit)) => permit,
                    Ok(Err(_)) => break,
                    Err(_) => {
                        self.metrics.timeouts.fetch_add(1, Ordering::Relaxed);
                        self.sink
                            .log(1, "upstream_busy", "per-upstream queue deadline reached");
                        break;
                    }
                };
            let Some(runtime) = self.metrics.resolvers.get(index) else {
                drop(permit);
                break;
            };
            let attempt_id: u16 = rand::random();
            let upstream_query = build_upstream_query(&parsed, attempt_id);
            self.metrics
                .upstream_attempts
                .fetch_add(1, Ordering::Relaxed);
            let attempt_started = Instant::now();
            let result = transport.query(&upstream_query, overall_deadline).await;
            drop(permit);
            match result {
                Ok(raw) => {
                    let validated = match validate_response(&raw, attempt_id, &parsed.question) {
                        Ok(validated) => validated,
                        Err(error) => {
                            self.metrics.transport.record_response_error(error);
                            self.metrics.upstream_errors.fetch_add(1, Ordering::Relaxed);
                            runtime.record_failure(error.code());
                            self.sink.log(1, error.code(), "upstream response rejected");
                            continue;
                        }
                    };
                    runtime.record_latency(attempt_started.elapsed());
                    let full_rcode = validated.full_rcode();
                    let header_rcode = validated.header_rcode();
                    let is_failover_rcode = matches!(
                        header_rcode,
                        rcode::FORMERR | rcode::SERVFAIL | rcode::REFUSED
                    );
                    if is_failover_rcode {
                        self.metrics.upstream_errors.fetch_add(1, Ordering::Relaxed);
                        runtime.record_failure(if header_rcode == rcode::FORMERR {
                            "upstream_formerr"
                        } else {
                            "upstream_rcode"
                        });
                        self.sink.log(
                            1,
                            if header_rcode == rcode::FORMERR {
                                "upstream_formerr"
                            } else {
                                "upstream_rcode"
                            },
                            "upstream returned failover RCODE",
                        );
                        let shaped = self.shape_response(&validated, &parsed, ctx);
                        last_failure_response = Some((shaped.bytes, full_rcode));
                        continue;
                    }
                    runtime.record_success();
                    if validated.truncated() {
                        self.sink.log(
                            2,
                            "truncated_upstream",
                            "upstream UDP response has TC set; passing TC (internal TCP is M3)",
                        );
                    }
                    let shaped = self.shape_response(&validated, &parsed, ctx);
                    return self.finish_client_response(shaped.bytes, full_rcode);
                }
                Err(TransportError::ProtectFailed) => {
                    runtime.record_failure("protect_failed");
                    self.sink
                        .log(1, "protect_failed", "socket protect callback rejected");
                    // Fail closed: no further unprotected attempt.
                    break;
                }
                Err(TransportError::Timeout) => {
                    self.metrics.timeouts.fetch_add(1, Ordering::Relaxed);
                    runtime.record_failure("upstream_timeout");
                    self.sink
                        .log(1, "upstream_timeout", "upstream attempt timed out");
                    continue;
                }
                Err(error) => {
                    self.metrics.upstream_errors.fetch_add(1, Ordering::Relaxed);
                    runtime.record_failure(error.event_code());
                    self.sink
                        .log(1, error.event_code(), "upstream attempt failed");
                    continue;
                }
            }
        }

        if let Some((bytes, full_rcode)) = last_failure_response {
            return self.finish_client_response(bytes, full_rcode);
        }
        let response = build_error_response(&parsed, u16::from(rcode::SERVFAIL));
        self.finish_client_response(response, u16::from(rcode::SERVFAIL))
    }

    fn shape_response(
        &self,
        validated: &ValidatedResponse<'_>,
        parsed: &ParsedQuery,
        ctx: ClientCtx,
    ) -> proto::ShapedResponse {
        shape_client_response(
            validated,
            parsed,
            ShapeOptions {
                family_max: ctx.family_max(),
            },
        )
    }

    fn finish_client_response(&self, bytes: Vec<u8>, full_rcode: u16) -> Option<Vec<u8>> {
        self.metrics.record_rcode(full_rcode);
        let truncated = bytes.get(2).is_some_and(|byte| byte & 0x02 != 0);
        if truncated {
            self.metrics
                .truncated_client
                .fetch_add(1, Ordering::Relaxed);
        }
        Some(bytes)
    }

    fn try_admit_global(&self) -> bool {
        let mut current = self.metrics.global_inflight.load(Ordering::Relaxed);
        loop {
            if current >= MAX_GLOBAL_INFLIGHT {
                return false;
            }
            match self.metrics.global_inflight.compare_exchange_weak(
                current,
                current + 1,
                Ordering::AcqRel,
                Ordering::Relaxed,
            ) {
                Ok(_) => return true,
                Err(next) => current = next,
            }
        }
    }

    /// Build a stats schema-1 snapshot for the current state.
    pub fn stats(&self, state: EngineState) -> EngineStats {
        let mut stats = EngineStats::new(&self.config, state);
        stats.uptime_ms = self.started_at.elapsed().as_millis().min(u64::MAX as u128) as u64;
        stats.queries = self.metrics.queries.load(Ordering::Relaxed);
        stats.upstream_attempts = self.metrics.upstream_attempts.load(Ordering::Relaxed);
        stats.timeouts = self.metrics.timeouts.load(Ordering::Relaxed);
        stats.upstream_errors = self.metrics.upstream_errors.load(Ordering::Relaxed);
        stats.resource_exhausted = self.metrics.resource_exhausted.load(Ordering::Relaxed);
        stats.truncated_client = self.metrics.truncated_client.load(Ordering::Relaxed);
        stats.protect_failures = self
            .metrics
            .transport
            .protect_failures
            .load(Ordering::Relaxed);
        let tun = self.tun_counters.snapshot();
        stats.drops = DropCounters {
            ip_malformed: tun.ip_malformed,
            ip_fragment: tun.ip_fragment,
            non_udp: tun.non_udp,
            non_dns: tun.non_dns,
            backpressure: tun.backpressure,
            dns_malformed: self.metrics.dns_malformed.load(Ordering::Relaxed),
            unexpected_destination: tun.unexpected_destination,
            ip_family_disabled: tun.ip_family_disabled,
            oversize_udp: tun.oversize_udp,
            client_tcp_unsupported: tun.client_tcp_unsupported,
        };
        stats.resolvers = self
            .metrics
            .resolvers
            .iter()
            .map(|resolver| resolver.snapshot())
            .collect();
        stats.rcode = self
            .metrics
            .rcode
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default();
        stats
    }
}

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

    #[tokio::test]
    async fn global_admission_cap_returns_servfail_resource_exhausted() {
        let config = EngineConfig::parse(CONFIG).unwrap();
        let tun_counters = Arc::new(TunCounters::default());
        let metrics = Arc::new(EngineMetrics::new(&config, tun_counters.clone()));
        let engine = Engine {
            config: config.clone(),
            transports: Vec::new(),
            semaphores: Vec::new(),
            metrics: metrics.clone(),
            tun_counters,
            sink: Arc::new(NoopEventSink),
            started_at: Instant::now(),
            network_epoch: AtomicU64::new(0),
        };
        metrics
            .global_inflight
            .store(MAX_GLOBAL_INFLIGHT, Ordering::Relaxed);
        let query = proto::build_simple_query(0x4321, &["cap", "test"], 1, 1);
        let ctx = ClientCtx {
            family: IpFamily::V4,
            client_ip: "10.111.222.1".parse().unwrap(),
            client_port: 50000,
        };
        let response = engine.handle_client_query(ctx, &query).await.unwrap();
        assert_eq!(response[0..2], [0x43, 0x21]);
        assert_eq!(response[3] & 0x0f, u16::from(rcode::SERVFAIL) as u8);
        assert_eq!(metrics.resource_exhausted.load(Ordering::Relaxed), 1);
        let stats = engine.stats(EngineState::Ready);
        assert_eq!(stats.resource_exhausted, 1);
        assert_eq!(stats.queries, 1);
        assert_eq!(stats.upstream_attempts, 0);
        // Guard was not acquired, so the counter stays at the cap.
        assert_eq!(
            metrics.global_inflight.load(Ordering::Relaxed),
            MAX_GLOBAL_INFLIGHT
        );
    }
}
