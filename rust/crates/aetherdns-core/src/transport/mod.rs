//! Upstream transports. M2 implements only `PLAIN_UDP`; DoT/DoH/internal TCP
//! arrive in M3.
//!
//! Every socket is created through [`ProtectedSocketFactory`], which calls
//! `protect(fd)` synchronously before `connect()`. If protection fails the
//! socket is dropped and the query fails closed (`PROTECT_FAILED`/SERVFAIL);
//! no unprotected fallback exists.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::fd::AsRawFd;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use tokio::net::UdpSocket;
use tokio::time::Instant;

use crate::config::DnsProtocol;
use crate::proto::{ResponseError, parse_query, validate_response};

/// Per-attempt upstream timeout (2.5 s).
pub const ATTEMPT_TIMEOUT: Duration = Duration::from_millis(2500);
/// Upstream UDP receive buffer (4096 bytes).
pub const UDP_RECEIVE_BUFFER: usize = 4096;

/// Socket protector callback (synchronous, called before connect).
pub trait SocketProtector: Send + Sync {
    /// Call `VpnService.protect(fd)`; `true` on success.
    fn protect(&self, fd: i32) -> bool;
}

/// Factory that creates connected UDP sockets after protecting them.
pub trait ProtectedSocketFactory: Send + Sync {
    /// Create a connected, protected UDP socket for the exact upstream address.
    fn connect_udp(&self, addr: SocketAddr) -> Result<UdpSocket, TransportError>;
}

/// Production factory using std sockets + the injected protector.
pub struct SystemSocketFactory {
    protector: Arc<dyn SocketProtector>,
}

impl SystemSocketFactory {
    /// Construct from a synchronous protector.
    pub fn new(protector: Arc<dyn SocketProtector>) -> Self {
        Self { protector }
    }
}

impl ProtectedSocketFactory for SystemSocketFactory {
    fn connect_udp(&self, addr: SocketAddr) -> Result<UdpSocket, TransportError> {
        let bind_addr: SocketAddr = match addr {
            SocketAddr::V4(_) => SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0),
            SocketAddr::V6(_) => SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), 0),
        };
        let std_socket = std::net::UdpSocket::bind(bind_addr)
            .map_err(|err| TransportError::Connect(format!("udp bind failed: {}", err.kind())))?;
        // Protection strictly precedes connect.
        if !self.protector.protect(std_socket.as_raw_fd()) {
            return Err(TransportError::ProtectFailed);
        }
        std_socket.connect(addr).map_err(|err| {
            TransportError::Connect(format!("udp connect failed: {}", err.kind()))
        })?;
        std_socket.set_nonblocking(true).map_err(|err| {
            TransportError::Connect(format!("udp nonblocking failed: {}", err.kind()))
        })?;
        UdpSocket::from_std(std_socket).map_err(|err| {
            TransportError::Connect(format!("udp registration failed: {}", err.kind()))
        })
    }
}

/// Transport-layer failure modes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TransportError {
    /// `protect(fd)` returned false or panicked; no unprotected connect occurred.
    ProtectFailed,
    /// Socket create/connect/send/recv error (ICMP unreachable, ENETUNREACH...).
    Connect(String),
    /// Per-attempt timeout elapsed without a valid response.
    Timeout,
    /// `query` could not build/parse its own validated upstream query.
    InvalidQuery,
    /// Protocol is not implemented in M2.
    Unsupported(DnsProtocol),
}

impl std::fmt::Display for TransportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::ProtectFailed => write!(f, "PROTECT_FAILED"),
            Self::Connect(message) => write!(f, "UPSTREAM_UNAVAILABLE: {message}"),
            Self::Timeout => write!(f, "UPSTREAM_TIMEOUT"),
            Self::InvalidQuery => write!(f, "UPSTREAM_UNAVAILABLE: invalid upstream query"),
            Self::Unsupported(protocol) => write!(f, "UNSUPPORTED: {}", protocol.as_str()),
        }
    }
}

impl std::error::Error for TransportError {}

impl TransportError {
    /// Stable short event code for diagnostics/counters.
    pub fn event_code(&self) -> &'static str {
        match self {
            Self::ProtectFailed => "protect_failed",
            Self::Connect(_) => "upstream_connect_error",
            Self::Timeout => "upstream_timeout",
            Self::InvalidQuery => "upstream_invalid_query",
            Self::Unsupported(_) => "unsupported_protocol",
        }
    }
}

/// Atomic transport counters aggregated into engine stats.
#[derive(Debug, Default)]
pub struct TransportCounters {
    /// Queries sent on a protected socket.
    pub sent: AtomicU64,
    /// Valid responses received.
    pub received: AtomicU64,
    /// Attempt timeouts.
    pub timeouts: AtomicU64,
    /// Connect/send/receive errors.
    pub connect_errors: AtomicU64,
    /// Protect callback failures.
    pub protect_failures: AtomicU64,
    /// Mismatched responses dropped (wrong ID/question/opcode/QR).
    pub mismatches: AtomicU64,
    /// Malformed responses dropped.
    pub malformed: AtomicU64,
}

impl TransportCounters {
    fn inc(counter: &AtomicU64) {
        counter.fetch_add(1, Ordering::Relaxed);
    }

    /// Record a dropped invalid response.
    pub fn record_response_error(&self, error: ResponseError) {
        match error {
            ResponseError::Malformed | ResponseError::TrailingBytes => Self::inc(&self.malformed),
            _ => Self::inc(&self.mismatches),
        }
    }
}

/// Upstream transport interface (UDP in M2).
pub trait UpstreamTransport: Send + Sync {
    /// Protocol implemented by this transport.
    fn protocol(&self) -> DnsProtocol;
    /// Send one validated query and wait for one validated response before
    /// `deadline` (capped by the 2.5 s per-attempt timeout).
    fn query<'a>(
        &'a self,
        msg: &'a [u8],
        deadline: Instant,
    ) -> std::pin::Pin<
        Box<dyn std::future::Future<Output = Result<Vec<u8>, TransportError>> + Send + 'a>,
    >;
    /// Network-change hook (M2 sockets are per-attempt; no pool retained).
    fn on_network_change(&self);
}

/// Connected protected UDP transport for one resolver.
pub struct UdpTransport {
    addresses: Vec<SocketAddr>,
    factory: Arc<dyn ProtectedSocketFactory>,
    counters: Arc<TransportCounters>,
}

impl UdpTransport {
    /// Build a UDP transport. IPv6 configured addresses are skipped when
    /// `ipv6_enabled` is false (IPv4-only mode); an empty list means every
    /// attempt fails fast with `UPSTREAM_UNAVAILABLE`.
    pub fn new(
        addresses: Vec<SocketAddr>,
        ipv6_enabled: bool,
        factory: Arc<dyn ProtectedSocketFactory>,
        counters: Arc<TransportCounters>,
    ) -> Self {
        let filtered = addresses
            .into_iter()
            .filter(|addr| ipv6_enabled || addr.is_ipv4())
            .collect();
        Self {
            addresses: filtered,
            factory,
            counters,
        }
    }

    /// Configured usable addresses.
    pub fn addresses(&self) -> &[SocketAddr] {
        &self.addresses
    }
}

impl UpstreamTransport for UdpTransport {
    fn protocol(&self) -> DnsProtocol {
        DnsProtocol::PlainUdp
    }

    fn query<'a>(
        &'a self,
        msg: &'a [u8],
        deadline: Instant,
    ) -> std::pin::Pin<
        Box<dyn std::future::Future<Output = Result<Vec<u8>, TransportError>> + Send + 'a>,
    > {
        Box::pin(async move {
            let parsed = parse_query(msg).map_err(|_| TransportError::InvalidQuery)?;
            let expected_id = parsed.id;
            if self.addresses.is_empty() {
                TransportCounters::inc(&self.counters.connect_errors);
                return Err(TransportError::Connect(
                    "no usable upstream address".to_string(),
                ));
            }
            let mut last_error: Option<TransportError> = None;
            for addr in &self.addresses {
                if Instant::now() >= deadline {
                    return Err(last_error.unwrap_or(TransportError::Timeout));
                }
                let attempt_deadline = deadline.min(Instant::now() + ATTEMPT_TIMEOUT);
                let socket = match self.factory.connect_udp(*addr) {
                    Ok(socket) => socket,
                    Err(TransportError::ProtectFailed) => {
                        TransportCounters::inc(&self.counters.protect_failures);
                        return Err(TransportError::ProtectFailed);
                    }
                    Err(err) => {
                        TransportCounters::inc(&self.counters.connect_errors);
                        last_error = Some(err);
                        continue;
                    }
                };
                match tokio::time::timeout_at(attempt_deadline, socket.send(msg)).await {
                    Ok(Ok(sent)) if sent == msg.len() => {
                        TransportCounters::inc(&self.counters.sent);
                    }
                    Ok(Ok(_)) => {
                        TransportCounters::inc(&self.counters.connect_errors);
                        last_error = Some(TransportError::Connect(
                            "short UDP datagram send".to_string(),
                        ));
                        continue;
                    }
                    Ok(Err(err)) => {
                        TransportCounters::inc(&self.counters.connect_errors);
                        last_error = Some(TransportError::Connect(format!(
                            "udp send failed: {}",
                            err.kind()
                        )));
                        continue;
                    }
                    Err(_) => {
                        TransportCounters::inc(&self.counters.timeouts);
                        last_error = Some(TransportError::Timeout);
                        continue;
                    }
                }

                let mut buf = [0u8; UDP_RECEIVE_BUFFER];
                loop {
                    let now = Instant::now();
                    if now >= attempt_deadline {
                        TransportCounters::inc(&self.counters.timeouts);
                        last_error = Some(TransportError::Timeout);
                        break;
                    }
                    match tokio::time::timeout_at(attempt_deadline, socket.recv(&mut buf)).await {
                        Err(_) => {
                            TransportCounters::inc(&self.counters.timeouts);
                            last_error = Some(TransportError::Timeout);
                            break;
                        }
                        Ok(Err(err)) => {
                            TransportCounters::inc(&self.counters.connect_errors);
                            last_error = Some(TransportError::Connect(format!(
                                "udp recv failed: {}",
                                err.kind()
                            )));
                            break;
                        }
                        Ok(Ok(len)) => {
                            let data = &buf[..len];
                            match validate_response(data, expected_id, &parsed.question) {
                                Ok(_) => {
                                    TransportCounters::inc(&self.counters.received);
                                    return Ok(data.to_vec());
                                }
                                Err(error) => {
                                    // Drop mismatched/malformed responses and keep
                                    // waiting until this address attempt deadline.
                                    self.counters.record_response_error(error);
                                }
                            }
                        }
                    }
                }
            }
            Err(last_error.unwrap_or(TransportError::Timeout))
        })
    }

    fn on_network_change(&self) {}
}

/// Build `UdpTransport` instances for a config only when every resolver uses
/// `PLAIN_UDP`; M2 rejects DoT/DoH before starting.
pub fn transports_supported(config: &crate::config::EngineConfig) -> bool {
    config.primary.protocol == DnsProtocol::PlainUdp
        && config
            .fallbacks
            .iter()
            .all(|fallback| fallback.protocol == DnsProtocol::PlainUdp)
}

/// Build the ordered socket-address list for a resolver config.
pub fn resolver_socket_addrs(
    resolver: &crate::config::ResolverConfig,
    ipv6_enabled: bool,
) -> Result<Vec<SocketAddr>, TransportError> {
    let port = resolver.effective_port();
    let addresses = resolver
        .effective_addresses()
        .map_err(|_| TransportError::InvalidQuery)?;
    let list: Vec<SocketAddr> = addresses
        .into_iter()
        .filter(|ip| ipv6_enabled || ip.is_ipv4())
        .map(|ip| SocketAddr::new(ip, port))
        .collect();
    Ok(list)
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used, clippy::expect_used)]

    use super::*;
    use crate::proto::build_simple_query;

    struct AlwaysTrue;

    impl SocketProtector for AlwaysTrue {
        fn protect(&self, _fd: i32) -> bool {
            true
        }
    }

    struct Never;

    impl SocketProtector for Never {
        fn protect(&self, _fd: i32) -> bool {
            false
        }
    }

    fn build_response(query: &[u8], answer: [u8; 4]) -> Vec<u8> {
        let parsed = parse_query(query).unwrap();
        let mut out = Vec::new();
        out.extend_from_slice(&parsed.id.to_be_bytes());
        out.extend_from_slice(&0x8180u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&0u16.to_be_bytes());
        out.extend_from_slice(&0u16.to_be_bytes());
        parsed.question.encode(&mut out);
        // Answer: pointer to question name, type A, class IN, TTL 60, RDLEN 4.
        out.extend_from_slice(&[0xc0, 0x0c]);
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&60u32.to_be_bytes());
        out.extend_from_slice(&4u16.to_be_bytes());
        out.extend_from_slice(&answer);
        out
    }

    #[tokio::test]
    async fn protect_failure_aborts_without_connecting_or_sending() {
        // Fixture socket that must receive nothing.
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let factory: Arc<dyn ProtectedSocketFactory> =
            Arc::new(SystemSocketFactory::new(Arc::new(Never)));
        let counters = Arc::new(TransportCounters::default());
        let transport = UdpTransport::new(vec![addr], true, factory, counters.clone());
        let query = build_simple_query(0x1234, &["a", "test"], 1, 1);
        let result = transport
            .query(&query, Instant::now() + Duration::from_secs(6))
            .await;
        assert_eq!(result, Err(TransportError::ProtectFailed));
        assert_eq!(counters.protect_failures.load(Ordering::Relaxed), 1);
        assert_eq!(counters.sent.load(Ordering::Relaxed), 0);
        let mut buf = [0u8; 512];
        let received = tokio::time::timeout(Duration::from_millis(50), server.recv(&mut buf)).await;
        assert!(
            received.is_err(),
            "no datagram may be sent when protect fails"
        );
    }

    #[tokio::test]
    async fn udp_query_returns_validated_response_and_drops_mismatches() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let factory: Arc<dyn ProtectedSocketFactory> =
            Arc::new(SystemSocketFactory::new(Arc::new(AlwaysTrue)));
        let counters = Arc::new(TransportCounters::default());
        let transport = UdpTransport::new(vec![addr], true, factory, counters.clone());
        let query = build_simple_query(0x2222, &["a", "test"], 1, 1);

        let server_task = tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let (len, peer) = server.recv_from(&mut buf).await.unwrap();
            let received_query = buf[..len].to_vec();
            let mut wrong = build_response(&received_query, [1, 2, 3, 4]);
            wrong[0] ^= 0xff; // wrong ID
            server.send_to(&wrong, peer).await.unwrap();
            let good = build_response(&received_query, [5, 6, 7, 8]);
            server.send_to(&good, peer).await.unwrap();
            good
        });

        let response = transport
            .query(&query, Instant::now() + Duration::from_secs(6))
            .await
            .unwrap();
        let expected = server_task.await.unwrap();
        assert_eq!(response, expected);
        assert_eq!(counters.mismatches.load(Ordering::Relaxed), 1);
        assert_eq!(counters.received.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn udp_timeout_maps_to_timeout_without_retransmit() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = server.local_addr().unwrap();
        let factory: Arc<dyn ProtectedSocketFactory> =
            Arc::new(SystemSocketFactory::new(Arc::new(AlwaysTrue)));
        let counters = Arc::new(TransportCounters::default());
        let transport = UdpTransport::new(vec![addr], true, factory, counters.clone());
        let query = build_simple_query(0x3333, &["timeout", "test"], 1, 1);
        let response = transport
            .query(&query, Instant::now() + Duration::from_secs(6))
            .await;
        assert_eq!(response, Err(TransportError::Timeout));
        assert_eq!(counters.timeouts.load(Ordering::Relaxed), 1);
        assert_eq!(counters.sent.load(Ordering::Relaxed), 1);
        // Drain with short timeout: exactly one datagram was sent.
        let mut buf = [0u8; 512];
        let first = tokio::time::timeout(Duration::from_millis(50), server.recv_from(&mut buf))
            .await
            .unwrap()
            .unwrap();
        assert!(first.0 > 0);
        let second =
            tokio::time::timeout(Duration::from_millis(50), server.recv_from(&mut buf)).await;
        assert!(second.is_err());
    }

    #[tokio::test]
    async fn multi_address_falls_back_after_timeout_on_first_address() {
        let silent = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let silent_addr = silent.local_addr().unwrap();
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let server_addr = server.local_addr().unwrap();
        let factory: Arc<dyn ProtectedSocketFactory> =
            Arc::new(SystemSocketFactory::new(Arc::new(AlwaysTrue)));
        let counters = Arc::new(TransportCounters::default());
        let transport = UdpTransport::new(
            vec![silent_addr, server_addr],
            true,
            factory,
            counters.clone(),
        );
        let query = build_simple_query(0x4444, &["multi", "test"], 1, 1);

        let server_task = tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let (len, peer) = server.recv_from(&mut buf).await.unwrap();
            let first = tokio::time::timeout(
                Duration::from_millis(500),
                silent.recv_from(&mut [0u8; 512]),
            )
            .await
            .expect("first address should receive the first attempt")
            .expect("first address recv");
            assert_eq!(first.0, len);
            let reply = build_response(&buf[..len], [7, 7, 7, 7]);
            server.send_to(&reply, peer).await.unwrap();
            reply
        });

        let started = Instant::now();
        let response = transport
            .query(&query, Instant::now() + Duration::from_secs(6))
            .await
            .unwrap();
        assert!(started.elapsed() >= Duration::from_millis(2400));
        assert_eq!(response, server_task.await.unwrap());
        assert_eq!(counters.timeouts.load(Ordering::Relaxed), 1);
        assert_eq!(counters.sent.load(Ordering::Relaxed), 2);
        assert_eq!(counters.received.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn ipv6_addresses_skipped_when_disabled() {
        let factory: Arc<dyn ProtectedSocketFactory> =
            Arc::new(SystemSocketFactory::new(Arc::new(AlwaysTrue)));
        let counters = Arc::new(TransportCounters::default());
        let v6: SocketAddr = "[::1]:53".parse().unwrap();
        let v4: SocketAddr = "127.0.0.1:53".parse().unwrap();
        let transport = UdpTransport::new(vec![v6, v4], false, factory, counters);
        assert_eq!(transport.addresses(), &[v4]);
    }
}
