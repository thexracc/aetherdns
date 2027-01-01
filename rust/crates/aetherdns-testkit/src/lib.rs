//! Dev-only fixtures and test helpers for AetherDNS. Never linked into the
//! Android artifact.

#![forbid(unsafe_code)]

use std::collections::VecDeque;
use std::net::{SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use aetherdns_core::config::{DnsProtocol, EngineConfig, ResolverConfig};
use aetherdns_core::proto::parse_query;
use aetherdns_core::resolver::{EngineState, EngineStats};
use aetherdns_core::transport::SocketProtector;
use aetherdns_core::tun::{PacketIo, ReadPacket, TunIoError, WaitOutcome, WritePacket};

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

/// Build a plain-UDP resolver config entry.
pub fn resolver_config(
    id: &str,
    port: Option<u16>,
    addresses: &[&str],
    local_resolver: bool,
) -> ResolverConfig {
    ResolverConfig {
        id: id.to_string(),
        protocol: DnsProtocol::PlainUdp,
        host: None,
        port,
        doh_path: None,
        addresses: addresses.iter().map(|value| (*value).to_string()).collect(),
        local_resolver,
    }
}

/// Build a loopback fixture engine config with ordered fallbacks.
pub fn loopback_config(primary_port: u16, fallback_ports: &[u16], ipv6: bool) -> EngineConfig {
    EngineConfig {
        schema: 1,
        ipv6,
        primary: resolver_config("primary", Some(primary_port), &["127.0.0.1"], true),
        fallbacks: fallback_ports
            .iter()
            .enumerate()
            .map(|(index, port)| {
                resolver_config(
                    &format!("fallback-{index}"),
                    Some(*port),
                    &["127.0.0.1"],
                    true,
                )
            })
            .collect(),
    }
}

/// Build a valid DNS response for a parsed upstream query with synthetic A
/// answers (`answers` may be empty).
pub fn build_response_for_query(
    query: &[u8],
    answers: &[[u8; 4]],
    rcode: u8,
    tc: bool,
) -> Option<Vec<u8>> {
    let parsed = parse_query(query).ok()?;
    let mut out = Vec::new();
    out.extend_from_slice(&parsed.id.to_be_bytes());
    let mut flags = 0x8180u16 | u16::from(rcode & 0x0f);
    if tc {
        flags |= 0x0200;
    }
    out.extend_from_slice(&flags.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&(answers.len() as u16).to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    parsed.question.encode(&mut out);
    for answer in answers {
        out.extend_from_slice(&[0xc0, 0x0c]);
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&60u32.to_be_bytes());
        out.extend_from_slice(&4u16.to_be_bytes());
        out.extend_from_slice(answer);
    }
    Some(out)
}

/// Recording socket protector: counts calls and returns a configured verdict.
pub struct RecordingProtector {
    allow: AtomicBool,
    calls: AtomicUsize,
}

impl RecordingProtector {
    /// Create a protector that either allows or rejects every socket.
    pub fn new(allow: bool) -> Self {
        Self {
            allow: AtomicBool::new(allow),
            calls: AtomicUsize::new(0),
        }
    }

    /// Number of `protect` calls observed.
    pub fn calls(&self) -> usize {
        self.calls.load(Ordering::Relaxed)
    }

    /// Change the allow/reject verdict for subsequent calls.
    pub fn set_allow(&self, allow: bool) {
        self.allow.store(allow, Ordering::SeqCst);
    }
}

impl SocketProtector for RecordingProtector {
    fn protect(&self, _fd: i32) -> bool {
        self.calls.fetch_add(1, Ordering::Relaxed);
        self.allow.load(Ordering::SeqCst)
    }
}

/// Behavior of a [`LoopbackUdpFixture`] when it receives a query.
#[derive(Clone)]
pub enum FixtureBehavior {
    /// Reply with a synthetic A answer for the first address (or empty
    /// answer list when `None`).
    Answer {
        /// IPv4 answer bytes.
        ip: Option<[u8; 4]>,
        /// Response RCODE.
        rcode: u8,
        /// Set the TC bit.
        tc: bool,
    },
    /// Receive and record queries without replying.
    Silent,
    /// Reply with SERVFAIL (rcode 2) and no answers.
    ServFail,
}

/// Loopback UDP DNS fixture server on an ephemeral `127.0.0.1` port.
pub struct LoopbackUdpFixture {
    addr: SocketAddr,
    queries: Arc<Mutex<Vec<Vec<u8>>>>,
    stop: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl LoopbackUdpFixture {
    /// Bind a fixture that answers queries according to `behavior`.
    pub fn answer(ip: [u8; 4]) -> std::io::Result<Self> {
        Self::start(FixtureBehavior::Answer {
            ip: Some(ip),
            rcode: 0,
            tc: false,
        })
    }

    /// Bind a fixture that records queries but never answers.
    pub fn silent() -> std::io::Result<Self> {
        Self::start(FixtureBehavior::Silent)
    }

    /// Bind a fixture that always returns SERVFAIL.
    pub fn servfail() -> std::io::Result<Self> {
        Self::start(FixtureBehavior::ServFail)
    }

    fn start(behavior: FixtureBehavior) -> std::io::Result<Self> {
        let socket = UdpSocket::bind("127.0.0.1:0")?;
        socket.set_read_timeout(Some(Duration::from_millis(25)))?;
        let addr = socket.local_addr()?;
        let queries = Arc::new(Mutex::new(Vec::new()));
        let recorder = queries.clone();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_flag = stop.clone();
        let join = thread::spawn(move || {
            let mut buf = [0u8; 4096];
            loop {
                if stop_flag.load(Ordering::Relaxed) {
                    break;
                }
                match socket.recv_from(&mut buf) {
                    Ok((len, peer)) => {
                        let query = buf[..len].to_vec();
                        if let Ok(mut guard) = recorder.lock() {
                            guard.push(query.clone());
                        }
                        let reply = match &behavior {
                            FixtureBehavior::Silent => None,
                            FixtureBehavior::ServFail => {
                                build_response_for_query(&query, &[], 2, false)
                            }
                            FixtureBehavior::Answer { ip, rcode, tc } => {
                                let answers: Vec<[u8; 4]> = ip.iter().copied().collect();
                                build_response_for_query(&query, &answers, *rcode, *tc)
                            }
                        };
                        if let Some(reply) = reply {
                            let _ = socket.send_to(&reply, peer);
                        }
                    }
                    Err(error)
                        if error.kind() == std::io::ErrorKind::WouldBlock
                            || error.kind() == std::io::ErrorKind::TimedOut =>
                    {
                        continue;
                    }
                    Err(_) => break,
                }
            }
        });
        Ok(Self {
            addr,
            queries,
            stop,
            join: Some(join),
        })
    }

    /// Fixture socket address.
    pub fn addr(&self) -> SocketAddr {
        self.addr
    }

    /// Fixture UDP port.
    pub fn port(&self) -> u16 {
        self.addr.port()
    }

    /// Snapshot of recorded query payloads.
    pub fn queries(&self) -> Vec<Vec<u8>> {
        self.queries
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default()
    }

    /// Wait until at least `count` queries were observed (or timeout).
    pub fn wait_for_queries(&self, count: usize, timeout: Duration) -> Vec<Vec<u8>> {
        let deadline = Instant::now() + timeout;
        loop {
            let snapshot = self.queries();
            if snapshot.len() >= count || Instant::now() >= deadline {
                return snapshot;
            }
            thread::sleep(Duration::from_millis(5));
        }
    }

    /// Stop the fixture thread (idempotent).
    pub fn shutdown(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

impl Drop for LoopbackUdpFixture {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// In-memory duplex TUN implementing [`PacketIo`] for host tests.
#[derive(Default)]
pub struct FakeTun {
    inbound: Mutex<VecDeque<Vec<u8>>>,
    outbound: Mutex<Vec<Vec<u8>>>,
    stop: AtomicBool,
}

impl FakeTun {
    /// Create an empty fake TUN.
    pub fn new() -> Self {
        Self::default()
    }

    /// Queue one client packet for the reader thread.
    pub fn push_inbound(&self, packet: Vec<u8>) {
        if let Ok(mut guard) = self.inbound.lock() {
            guard.push_back(packet);
        }
    }

    /// Remove one reply packet written by the engine, if any.
    pub fn pop_outbound(&self) -> Option<Vec<u8>> {
        self.outbound.lock().ok().and_then(|mut guard| {
            if guard.is_empty() {
                None
            } else {
                Some(guard.remove(0))
            }
        })
    }

    /// Wait for one reply packet written by the engine (or timeout).
    pub fn wait_outbound(&self, timeout: Duration) -> Option<Vec<u8>> {
        let deadline = Instant::now() + timeout;
        loop {
            if let Some(packet) = self.pop_outbound() {
                return Some(packet);
            }
            if Instant::now() >= deadline {
                return None;
            }
            thread::sleep(Duration::from_millis(5));
        }
    }

    /// Number of packets written by the engine.
    pub fn outbound_len(&self) -> usize {
        self.outbound
            .lock()
            .map(|guard| guard.len())
            .unwrap_or_default()
    }
}

fn would_block_error() -> TunIoError {
    TunIoError::transient("would block")
}

impl PacketIo for FakeTun {
    fn wait_readable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
        if self.stop.load(Ordering::SeqCst) {
            return Ok(WaitOutcome::Woken);
        }
        let has_packet = self
            .inbound
            .lock()
            .map(|guard| !guard.is_empty())
            .unwrap_or(false);
        if has_packet {
            Ok(WaitOutcome::Ready)
        } else {
            Ok(WaitOutcome::Timeout)
        }
    }

    fn wait_writable(&self, _timeout: Option<Duration>) -> Result<WaitOutcome, TunIoError> {
        if self.stop.load(Ordering::SeqCst) {
            Ok(WaitOutcome::Woken)
        } else {
            Ok(WaitOutcome::Ready)
        }
    }

    fn read_packet(&self, buf: &mut [u8]) -> Result<ReadPacket, TunIoError> {
        let next = self
            .inbound
            .lock()
            .ok()
            .and_then(|mut guard| guard.pop_front());
        match next {
            Some(packet) => {
                let len = packet.len().min(buf.len());
                buf[..len].copy_from_slice(&packet[..len]);
                Ok(ReadPacket::Packet(len))
            }
            None => Err(would_block_error()),
        }
    }

    fn write_packet(&self, packet: &[u8]) -> Result<WritePacket, TunIoError> {
        if let Ok(mut guard) = self.outbound.lock() {
            guard.push(packet.to_vec());
        }
        Ok(WritePacket::Written(packet.len()))
    }

    fn wake(&self) {
        self.stop.store(true, Ordering::SeqCst);
    }

    fn clear_wake(&self) {
        self.stop.store(false, Ordering::SeqCst);
    }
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

    #[test]
    fn loopback_fixture_answers_and_records_query() {
        use aetherdns_core::proto::build_simple_query;

        let fixture = LoopbackUdpFixture::answer([203, 0, 113, 7]).unwrap();
        let client = UdpSocket::bind("127.0.0.1:0").unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let query = build_simple_query(0x1234, &["fixture", "test"], 1, 1);
        client.send_to(&query, fixture.addr()).unwrap();
        let mut buf = [0u8; 512];
        let (len, _) = client.recv_from(&mut buf).unwrap();
        assert_eq!(&buf[..2], &0x1234u16.to_be_bytes());
        assert!(buf[..len].ends_with(&[203, 0, 113, 7]));
        assert_eq!(fixture.wait_for_queries(1, Duration::from_secs(1)).len(), 1);
    }

    #[test]
    fn recording_protector_counts_and_toggles() {
        let protector = RecordingProtector::new(false);
        assert!(!protector.protect(3));
        protector.set_allow(true);
        assert!(protector.protect(4));
        assert_eq!(protector.calls(), 2);
    }

    #[test]
    fn fake_tun_queues_packets_both_directions() {
        let tun = FakeTun::new();
        tun.push_inbound(vec![1, 2, 3]);
        assert_eq!(tun.wait_readable(None).unwrap(), WaitOutcome::Ready);
        let mut buf = [0u8; 8];
        assert_eq!(tun.read_packet(&mut buf).unwrap(), ReadPacket::Packet(3));
        assert!(tun.read_packet(&mut buf).is_err());
        assert_eq!(tun.write_packet(&[9, 8]).unwrap(), WritePacket::Written(2));
        assert_eq!(
            tun.wait_outbound(Duration::from_millis(50)),
            Some(vec![9, 8])
        );
        tun.wake();
        assert_eq!(tun.wait_writable(None).unwrap(), WaitOutcome::Woken);
        tun.clear_wake();
        assert_eq!(tun.wait_writable(None).unwrap(), WaitOutcome::Ready);
    }
}
