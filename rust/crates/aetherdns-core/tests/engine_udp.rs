//! Deterministic L3 UDP fixtures for the M2 resolver engine (M2 UDP-only).
#![allow(clippy::unwrap_used, clippy::expect_used)]

use std::net::{SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use aetherdns_core::config::{DnsProtocol, EngineConfig, ResolverConfig};
use aetherdns_core::proto::{self, parse_query};
use aetherdns_core::resolver::{ClientCtx, Engine, EngineState, EventSink};
use aetherdns_core::transport::{SocketProtector, SystemSocketFactory};
use aetherdns_core::tun::{IpFamily, TunCounters};

struct RecordingProtector {
    allow: bool,
    calls: AtomicUsize,
}

impl RecordingProtector {
    fn new(allow: bool) -> Self {
        Self {
            allow,
            calls: AtomicUsize::new(0),
        }
    }

    fn calls(&self) -> usize {
        self.calls.load(Ordering::Relaxed)
    }
}

impl SocketProtector for RecordingProtector {
    fn protect(&self, _fd: i32) -> bool {
        self.calls.fetch_add(1, Ordering::Relaxed);
        self.allow
    }
}

#[derive(Default)]
struct CapturingSink {
    logs: Mutex<Vec<(i32, String, String)>>,
}

impl CapturingSink {
    fn snapshot(&self) -> Vec<(i32, String, String)> {
        self.logs.lock().unwrap().clone()
    }
}

impl EventSink for CapturingSink {
    fn log(&self, level: i32, event_code: &str, message: &str) {
        self.logs
            .lock()
            .unwrap()
            .push((level, event_code.to_string(), message.to_string()));
    }
}

fn resolver(id: &str, port: u16, addresses: &[&str]) -> ResolverConfig {
    ResolverConfig {
        id: id.to_string(),
        protocol: DnsProtocol::PlainUdp,
        host: None,
        port: Some(port),
        doh_path: None,
        addresses: addresses.iter().map(|value| (*value).to_string()).collect(),
        local_resolver: true,
    }
}

fn config(primary_port: u16, fallback_ports: &[u16], ipv6: bool) -> EngineConfig {
    EngineConfig {
        schema: 1,
        ipv6,
        primary: resolver("primary", primary_port, &["127.0.0.1"]),
        fallbacks: fallback_ports
            .iter()
            .enumerate()
            .map(|(index, port)| resolver(&format!("fallback-{index}"), *port, &["127.0.0.1"]))
            .collect(),
    }
}

fn make_engine(
    config: EngineConfig,
    allow_protect: bool,
) -> (Engine, Arc<RecordingProtector>, Arc<CapturingSink>) {
    let protector = Arc::new(RecordingProtector::new(allow_protect));
    let factory = Arc::new(SystemSocketFactory::new(protector.clone()));
    let sink = Arc::new(CapturingSink::default());
    let counters = Arc::new(TunCounters::default());
    let engine = Engine::new(config, factory, sink.clone(), counters).expect("engine construction");
    (engine, protector, sink)
}

fn v4_ctx() -> ClientCtx {
    ClientCtx {
        family: IpFamily::V4,
        client_ip: "10.111.222.1".parse().unwrap(),
        client_port: 50000,
    }
}

fn v6_ctx() -> ClientCtx {
    ClientCtx {
        family: IpFamily::V6,
        client_ip: "fd00::2".parse().unwrap(),
        client_port: 50001,
    }
}

fn response(query: &[u8], rcode: u8, tc: bool, answers: usize, ip: [u8; 4]) -> Vec<u8> {
    let parsed = parse_query(query).expect("valid upstream query");
    let mut out = Vec::new();
    out.extend_from_slice(&parsed.id.to_be_bytes());
    let mut flags = 0x8180u16 | u16::from(rcode & 0x0f);
    if tc {
        flags |= 0x0200;
    }
    out.extend_from_slice(&flags.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&(answers as u16).to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    out.extend_from_slice(&0u16.to_be_bytes());
    parsed.question.encode(&mut out);
    for index in 0..answers {
        out.extend_from_slice(&[0xc0, 0x0c]);
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&1u16.to_be_bytes());
        out.extend_from_slice(&60u32.to_be_bytes());
        out.extend_from_slice(&4u16.to_be_bytes());
        let mut addr = ip;
        addr[3] = addr[3].wrapping_add(index as u8);
        out.extend_from_slice(&addr);
    }
    out
}

struct ServerHandle {
    port: u16,
    queries: Arc<Mutex<Vec<Vec<u8>>>>,
    join: Option<JoinHandle<()>>,
}

impl ServerHandle {
    fn join(mut self) -> Vec<Vec<u8>> {
        self.join.take().unwrap().join().unwrap();
        self.queries.lock().unwrap().clone()
    }
}

fn spawn_server<F>(expected: usize, handler: F) -> ServerHandle
where
    F: Fn(&UdpSocket, &[u8], SocketAddr, usize) + Send + 'static,
{
    let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
    socket
        .set_read_timeout(Some(Duration::from_secs(4)))
        .unwrap();
    let port = socket.local_addr().unwrap().port();
    let queries = Arc::new(Mutex::new(Vec::new()));
    let recorder = queries.clone();
    let join = thread::spawn(move || {
        let mut buf = [0u8; 4096];
        for index in 0..expected {
            let (len, peer) = socket.recv_from(&mut buf).expect("fixture query recv");
            let query = buf[..len].to_vec();
            recorder.lock().unwrap().push(query.clone());
            handler(&socket, &query, peer, index);
        }
    });
    ServerHandle {
        port,
        queries,
        join: Some(join),
    }
}

fn spawn_answer_server(expected: usize, answers: usize, ip: [u8; 4]) -> ServerHandle {
    spawn_server(expected, move |socket, query, peer, _| {
        let reply = response(query, 0, false, answers, ip);
        socket.send_to(&reply, peer).unwrap();
    })
}

#[tokio::test]
async fn happy_path_validates_upstream_and_rewrites_client_id() {
    let server = spawn_answer_server(1, 1, [93, 184, 216, 34]);
    let (engine, protector, sink) = make_engine(config(server.port, &[], true), true);
    let query = proto::build_simple_query(0x1234, &["Example", "test"], 1, 1);
    let encoded = engine.handle_client_query(v4_ctx(), &query).await.unwrap();

    assert_eq!(&encoded[0..2], &0x1234u16.to_be_bytes());
    assert_eq!(encoded[2] & 0x80, 0x80, "QR set");
    assert_eq!(encoded[3] & 0x0f, 0, "NOERROR");
    assert_eq!(&encoded[6..8], &1u16.to_be_bytes(), "one answer");
    assert!(encoded.ends_with(&[93, 184, 216, 34]));
    assert_eq!(protector.calls(), 1);

    let queries = server.join();
    assert_eq!(queries.len(), 1);
    let upstream = parse_query(&queries[0]).unwrap();
    assert!(upstream.recursion_desired());
    assert!(upstream.has_opt);
    assert_eq!(upstream.question.labels[0], b"Example");
    assert!(
        queries[0]
            .windows(2)
            .any(|window| window == 1232u16.to_be_bytes()),
        "upstream EDNS payload must be 1232"
    );

    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.queries, 1);
    assert_eq!(stats.upstream_attempts, 1);
    assert_eq!(stats.timeouts, 0);
    assert_eq!(stats.upstream_errors, 0);
    assert_eq!(stats.protect_failures, 0);
    assert_eq!(stats.resolvers.len(), 1);
    assert_eq!(stats.resolvers[0].failures, 0);
    assert!(stats.resolvers[0].latency_ms_p50.is_some());
    assert_eq!(stats.rcode.get("NOERROR"), Some(&1));

    let logs = sink.snapshot();
    for (_, code, message) in &logs {
        assert!(code.len() <= 48);
        assert!(message.len() <= 512);
        assert!(!message.to_ascii_lowercase().contains("example"));
    }
}

#[tokio::test]
async fn no_cache_every_query_is_forwarded_to_upstream() {
    let server = spawn_answer_server(2, 1, [198, 51, 100, 7]);
    let (engine, protector, _) = make_engine(config(server.port, &[], true), true);
    let first = proto::build_simple_query(0x0101, &["nocache", "test"], 1, 1);
    let second = proto::build_simple_query(0x0102, &["nocache", "test"], 1, 1);
    let first_reply = engine.handle_client_query(v4_ctx(), &first).await.unwrap();
    let second_reply = engine.handle_client_query(v4_ctx(), &second).await.unwrap();
    assert_eq!(&first_reply[0..2], &0x0101u16.to_be_bytes());
    assert_eq!(&second_reply[0..2], &0x0102u16.to_be_bytes());
    assert!(first_reply.ends_with(&[198, 51, 100, 7]));
    assert!(second_reply.ends_with(&[198, 51, 100, 7]));
    let queries = server.join();
    assert_eq!(queries.len(), 2);
    assert_eq!(protector.calls(), 2);
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.queries, 2);
    assert_eq!(stats.upstream_attempts, 2);
}

#[tokio::test]
async fn silent_primary_times_out_then_ordered_fallback_answers() {
    let silent = spawn_server(1, |_socket, _query, _peer, _| {});
    let fallback = spawn_answer_server(1, 1, [1, 2, 3, 4]);
    let (engine, _, _) = make_engine(config(silent.port, &[fallback.port], true), true);
    let query = proto::build_simple_query(0x5555, &["failover", "test"], 1, 1);
    let started = Instant::now();
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    let elapsed = started.elapsed();
    assert_eq!(&reply[0..2], &0x5555u16.to_be_bytes());
    assert!(reply.ends_with(&[1, 2, 3, 4]));
    assert!(
        elapsed >= Duration::from_millis(2300) && elapsed < Duration::from_secs(5),
        "unexpected failover elapsed: {elapsed:?}"
    );
    assert_eq!(silent.join().len(), 1);
    assert_eq!(fallback.join().len(), 1);

    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.upstream_attempts, 2);
    assert_eq!(stats.timeouts, 1);
    assert_eq!(stats.resolvers[0].failures, 1);
    assert_eq!(
        stats.resolvers[0].last_error.as_deref(),
        Some("upstream_timeout")
    );
    assert_eq!(stats.resolvers[1].failures, 0);
    assert!(stats.resolvers[1].latency_ms_p50.is_some());
}

#[tokio::test]
async fn upstream_servfail_fails_over_to_next_resolver() {
    let primary = spawn_server(1, |socket, query, peer, _| {
        let reply = response(query, 2, false, 0, [0, 0, 0, 0]);
        socket.send_to(&reply, peer).unwrap();
    });
    let fallback = spawn_answer_server(1, 1, [5, 6, 7, 8]);
    let (engine, _, _) = make_engine(config(primary.port, &[fallback.port], true), true);
    let query = proto::build_simple_query(0x6666, &["servfail", "test"], 1, 1);
    let started = Instant::now();
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert!(started.elapsed() < Duration::from_secs(1));
    assert_eq!(reply[3] & 0x0f, 0, "fallback NOERROR returned");
    assert!(reply.ends_with(&[5, 6, 7, 8]));
    assert_eq!(primary.join().len(), 1);
    assert_eq!(fallback.join().len(), 1);

    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.upstream_attempts, 2);
    assert_eq!(stats.upstream_errors, 1);
    assert_eq!(
        stats.resolvers[0].last_error.as_deref(),
        Some("upstream_rcode")
    );
    assert_eq!(stats.resolvers[1].failures, 0);
}

#[tokio::test]
async fn final_servfail_response_returned_when_all_resolvers_fail() {
    let primary = spawn_server(1, |socket, query, peer, _| {
        let reply = response(query, 2, false, 0, [0, 0, 0, 0]);
        socket.send_to(&reply, peer).unwrap();
    });
    let (engine, _, _) = make_engine(config(primary.port, &[], true), true);
    let query = proto::build_simple_query(0x7777, &["servfail", "test"], 1, 1);
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert_eq!(reply[3] & 0x0f, 2, "SERVFAIL");
    assert_eq!(primary.join().len(), 1);
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.upstream_attempts, 1);
    assert_eq!(stats.upstream_errors, 1);
    assert_eq!(stats.rcode.get("SERVFAIL"), Some(&1));
}

#[tokio::test]
async fn protect_failure_fails_closed_with_servfail_and_no_upstream_datagram() {
    let receiver = UdpSocket::bind("127.0.0.1:0").unwrap();
    receiver.set_nonblocking(true).unwrap();
    let port = receiver.local_addr().unwrap().port();
    let (engine, protector, _) = make_engine(config(port, &[], true), false);
    let query = proto::build_simple_query(0x8888, &["protect", "test"], 1, 1);
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert_eq!(reply[3] & 0x0f, 2, "SERVFAIL");
    assert_eq!(protector.calls(), 1);
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.protect_failures, 1);
    assert_eq!(stats.upstream_attempts, 1);
    let mut buf = [0u8; 512];
    let err = receiver.recv_from(&mut buf).unwrap_err();
    assert_eq!(err.kind(), std::io::ErrorKind::WouldBlock);
}

#[tokio::test]
async fn mismatched_response_is_dropped_and_later_valid_response_succeeds() {
    let server = spawn_server(1, |socket, query, peer, _| {
        let mut wrong = response(query, 0, false, 1, [9, 9, 9, 9]);
        wrong[0] ^= 0xff;
        socket.send_to(&wrong, peer).unwrap();
        let good = response(query, 0, false, 1, [10, 20, 30, 40]);
        socket.send_to(&good, peer).unwrap();
    });
    let (engine, _, _) = make_engine(config(server.port, &[], true), true);
    let query = proto::build_simple_query(0x9999, &["mismatch", "test"], 1, 1);
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert_eq!(&reply[0..2], &0x9999u16.to_be_bytes());
    assert!(reply.ends_with(&[10, 20, 30, 40]));
    assert_eq!(server.join().len(), 1, "no retransmit to same server");
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.upstream_attempts, 1);
    assert_eq!(stats.upstream_errors, 0);
    assert_eq!(stats.resolvers[0].failures, 0);
}

#[tokio::test]
async fn upstream_tc_response_passes_tc_in_m2_without_internal_tcp() {
    let server = spawn_server(1, |socket, query, peer, _| {
        let reply = response(query, 0, true, 0, [0, 0, 0, 0]);
        socket.send_to(&reply, peer).unwrap();
    });
    let (engine, _, sink) = make_engine(config(server.port, &[], true), true);
    let query = proto::build_simple_query(0xaaaa, &["truncated", "test"], 1, 1);
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert_ne!(reply[2] & 0x02, 0, "TC preserved");
    assert_eq!(reply[3] & 0x0f, 0, "NOERROR");
    assert_eq!(server.join().len(), 1);
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.upstream_attempts, 1);
    assert_eq!(stats.truncated_client, 1);
    assert!(
        sink.snapshot()
            .iter()
            .any(|(_, code, _)| code == "truncated_upstream")
    );
}

#[tokio::test]
async fn family_caps_shape_large_reply_and_oversize_input_is_dropped() {
    let server = spawn_answer_server(2, 150, [192, 0, 2, 9]);
    let (engine, _, _) = make_engine(config(server.port, &[], true), true);
    let query = proto::build_simple_query(0xbbbb, &["large", "test"], 1, 1);
    let reply_v6 = engine.handle_client_query(v6_ctx(), &query).await.unwrap();
    assert!(
        reply_v6.len() <= 1452,
        "IPv6 reply exceeds cap: {}",
        reply_v6.len()
    );
    assert_ne!(reply_v6[2] & 0x02, 0, "IPv6 oversized shaped reply sets TC");
    let reply_v4 = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert!(
        reply_v4.len() <= 1472,
        "IPv4 reply exceeds cap: {}",
        reply_v4.len()
    );
    assert_ne!(reply_v4[2] & 0x02, 0, "IPv4 oversized shaped reply sets TC");

    let oversize = vec![0u8; 1453];
    assert!(
        engine
            .handle_client_query(v6_ctx(), &oversize)
            .await
            .is_none()
    );
    assert_eq!(server.join().len(), 2);
    let stats = engine.stats(EngineState::Ready);
    assert_eq!(stats.truncated_client, 2);
    assert_eq!(stats.drops.dns_malformed, 1);
    assert_eq!(stats.queries, 2, "oversize input is not admitted");
}

#[tokio::test]
async fn ipv6_disabled_skips_ipv6_upstream_addresses() {
    let server = spawn_answer_server(1, 1, [4, 4, 4, 4]);
    let config = EngineConfig {
        schema: 1,
        ipv6: false,
        primary: resolver("primary", server.port, &["::1", "127.0.0.1"]),
        fallbacks: Vec::new(),
    };
    let (engine, _, _) = make_engine(config, true);
    let query = proto::build_simple_query(0xcccc, &["v4only", "test"], 1, 1);
    let started = Instant::now();
    let reply = engine.handle_client_query(v4_ctx(), &query).await.unwrap();
    assert!(started.elapsed() < Duration::from_secs(1));
    assert!(reply.ends_with(&[4, 4, 4, 4]));
    assert_eq!(server.join().len(), 1);
}

#[tokio::test]
async fn changing_resolver_config_changes_actual_upstream_server() {
    let server_a = spawn_answer_server(1, 1, [1, 1, 1, 1]);
    let server_b = spawn_answer_server(1, 1, [2, 2, 2, 2]);
    let (engine_a, _, _) = make_engine(config(server_a.port, &[], true), true);
    let (engine_b, _, _) = make_engine(config(server_b.port, &[], true), true);
    let query = proto::build_simple_query(0xdddd, &["select", "test"], 1, 1);

    let reply_a = engine_a
        .handle_client_query(v4_ctx(), &query)
        .await
        .unwrap();
    assert!(reply_a.ends_with(&[1, 1, 1, 1]));
    assert_eq!(server_a.join().len(), 1);

    let reply_b = engine_b
        .handle_client_query(v4_ctx(), &query)
        .await
        .unwrap();
    assert!(reply_b.ends_with(&[2, 2, 2, 2]));
    assert_eq!(server_b.join().len(), 1);

    let stats_a = engine_a.stats(EngineState::Ready);
    assert_eq!(stats_a.queries, 1);
    let stats_b = engine_b.stats(EngineState::Ready);
    assert_eq!(stats_b.queries, 1);
    assert_eq!(stats_b.resolvers[0].id, "primary");
}

#[tokio::test]
async fn unsupported_protocol_is_rejected_before_start() {
    // Engine::new rejects DoT/DoH protocol configs in M2 (M3 scope).
    let dot = EngineConfig {
        schema: 1,
        ipv6: true,
        primary: ResolverConfig {
            id: "dot".to_string(),
            protocol: DnsProtocol::Dot,
            host: Some("dns.example".to_string()),
            port: None,
            doh_path: None,
            addresses: vec!["9.9.9.9".to_string()],
            local_resolver: false,
        },
        fallbacks: Vec::new(),
    };
    let protector = Arc::new(RecordingProtector::new(true));
    let factory = Arc::new(SystemSocketFactory::new(protector));
    let sink = Arc::new(CapturingSink::default());
    let counters = Arc::new(TunCounters::default());
    match Engine::new(dot, factory, sink, counters) {
        Ok(_) => panic!("DOT must be rejected in M2"),
        Err(aetherdns_core::resolver::EngineError::UnsupportedProtocol(DnsProtocol::Dot)) => {}
        Err(other) => panic!("unexpected error: {other}"),
    }
}
