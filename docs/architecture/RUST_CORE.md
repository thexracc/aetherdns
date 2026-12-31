# AetherDNS — Rust Core Architecture (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `ARCHITECTURE.md` §3/§7, `NETWORKING.md` (pipeline, limits, failure matrix, config schema), `SECURITY.md` (invariants, FFI safety), `ANDROID_INTEGRATION.md` §4/§5 (FFI contract), `DECISIONS.md` (ADR-002/003/004/005/009/010/011/016/018)
**Grounding:** Phase 0 audit §1.2/§4.1 (reference has no Rust; all DNS logic is ~600 lines of Kotlin in `DnsVpnService.kt`), registry metadata checked 2026-12-31 (versions below marked `[VERIFIED registry]`); platform routing/TUN behavior per `NETWORK_ROUTING_REVIEW.md` (historical record).
**v2.2 sign-off:** Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3); `compileSdk`/`targetSdk 36` fixed with no 35 fallback; canonical MIT copyright line `Copyright (c) 2026 AetherDNS contributors`; ADR-008 signing procedure clarified. Technical baseline unchanged.
**v2.1 revision:** TUN reader is poll-based on the non-blocking fd + eventfd; packet validation enforces destination = enabled synthetic virtual DNS constant and drops non-UDP/non-53/non-virtual traffic; MTU-derived client caps 1472/1452 replace 4096; config validation requires an IPv4 address when `ipv6=false`; `curated-routes.json` removed; FFI contract unchanged in shape.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Scope

### 1.1 Rust owns `[DECISION]` ADR-002

- IPv4/IPv6/UDP packet validation and reply construction on the TUN fd.
- DNS wire parsing, validation, canonicalization, upstream query construction, response validation and client shape/truncation.
- Upstream transports: plain UDP, internal TCP fallback, DoT, DoH (HTTP/2 POST).
- Socket creation through the Kotlin `protect(fd)` callback, **before** `connect()`.
- Query lifecycle: deadlines, ordered failover, coalescing (M3+), cache (M3+), fixed limits, metrics/events.
- Engine config schema validation (schema 1, strict).
- The C ABI and the JNI shim (`aetherdns-ffi` only).

### 1.2 Rust does not own

- `VpnService`, consent, `Builder`, TUN fd lifetime, foreground service, notification, permissions, boot receiver, network callbacks, DataStore, UI.
- Persistence of config, secrets, logs (Kotlin does this; Rust receives a validated in-memory config JSON and returns JSON).
- Resolver management UI/validation of owner documents (Kotlin `:core` owns user-facing validation; Rust re-validates config received over FFI as defense in depth).
- A general-purpose proxy for non-DNS traffic, client TCP/53, QUIC/DoQ, DNSSEC validation, background health probes, auto-selection, remote catalog, or SPKI pinning. These are not in scope (ADR-017).

Rust calls Android only through three callbacks: `protect_socket`, `on_state`, `on_log` (`ANDROID_INTEGRATION.md` §5.3). No JNI types appear outside `aetherdns-ffi`.

---

## 2. Workspace layout and dependency graph

**3 crates** (down from 7 in the v1.0 baseline):

```
rust/
├── Cargo.toml                  # [workspace], shared lints, release profile
├── Cargo.lock                  # committed
├── rust-toolchain.toml         # stable channel pinned + targets
├── deny.toml                   # optional cargo-deny policy
├── crates/
│   ├── aetherdns-core/         # pure library, #![forbid(unsafe_code)]
│   │   └── src/
│   │       ├── proto/          # DNS wire codec + validation + shaping (pure, no I/O)
│   │       ├── tun/            # IP/UDP codec + TUN reader/writer + queues + PacketIo trait
│   │       ├── transport/      # ProtectedSocketFactory, UDP, internal TCP, DoT, DoH
│   │       ├── resolver/       # engine pipeline, inflight/coalescing, cache (lru), failover, limits, stats
│   │       └── config/         # EngineConfig schema 1 validation
│   ├── aetherdns-ffi/          # cdylib `aetherdns_core` + rlib: C ABI + JNI shim (only unsafe)
│   └── aetherdns-testkit/      # dev-only fixtures: UDP/TCP/DoT/DoH servers, certs, recording protector, fake TUN
└── fuzz/                       # cargo-fuzz targets (dns_query, dns_response, tun_packet, config_json)
```

Dependency direction (no cycles):

```
aetherdns-core::proto ◀── transport ◀── resolver ◀── aetherdns-ffi
        ▲                    ▲               ▲
aetherdns-core::tun ────────┘ (resolver consumes parsed packets; ffi wires both)
aetherdns-core::config (consumed by resolver/ffi)
aetherdns-testkit (dev-dependency only; never linked into the cdylib)
```

Rules:

- `aetherdns-core` and `aetherdns-testkit` declare `#![forbid(unsafe_code)]` and have no Android or JVM dependency.
- Inside `aetherdns-core`, module boundaries are enforced by convention/review/tests: `proto` and `tun` are pure (no I/O); `transport` does sockets/TLS; `resolver` owns the engine and does not know about TUN fds or JNI; `config` owns schema types.
- `aetherdns-ffi` is the only crate with `unsafe`, `extern "C"`, `jni`, threading glue, and the handle table.
- `aetherdns-testkit` is never a normal dependency; release builds cannot enable test trust roots.
- No `aetherdns-catalog` crate, no signature/Ed25519 dependencies, no QUIC dependency.

---

## 3. Dependency evaluation

Versions are the latest stable on crates.io on 2026-12-31 (checked via `crates.io` API). Exact versions are pinned in `Cargo.lock`; caret requirements + lockfile enforce them. Licenses are permissive families (MIT / Apache-2.0 / ISC / BSD-3-Clause as applicable); optional `cargo-deny` can enforce SPDX policy in CI.

| Need | Chosen crate (verified version) | License family | Why chosen / alternatives rejected |
|---|---|---|---|
| Async runtime | `tokio` 1.55.1, features `rt-multi-thread, net, time, sync, io-util, macros` (no `full`, no `signal`) | MIT | Mature Android cross-compile story; `async-std`/`smol` rejected (smaller ecosystem, weaker timer/test tooling). |
| DNS message codec | `hickory-proto` 0.26.4 (codec features only) | MIT/Apache-2.0 | Mature parser/serializer, EDNS, DNSSEC record types. We wrap it and re-validate limits. **`hickory-resolver` rejected as the engine**: it owns resolver config, socket creation, caching and retries, which conflicts with protect-before-connect, coalescing and our response-acceptance rules. `domain` rejected (less complete DNS record/EDNS coverage, steeper API). Own codec kept as fallback only if a blocking bug appears. `[RECOMMENDATION]` validated by M2 spike. |
| TLS | `rustls` 0.23.49 + `tokio-rustls` 0.26.6 + `rustls-pki-types` 1.16.0 + `webpki-roots` 1.0.12 | Apache-2.0/MIT/ISC | Pure Rust, Android cross-compiles without `openssl-sys`; memory safe. `native-tls`/OpenSSL rejected (NDK build pain, C code). `rustls-platform-verifier` rejected (user CAs, extra Android/JNI wiring; ADR-011). Crypto provider: `ring` vs `aws-lc-rs` is an implementation sub-decision (§3.1). |
| HTTP/2 for DoH | `h2` 0.4.21 (+ `http` 1.x, `bytes` 1.12.2) | MIT | DoH is HTTP/2 POST only: `h2` gives streams, flow control and pooling without HTTP/1, redirects, cookies or a URL-fetching client. `hyper`/`reqwest` rejected: a general client hides connector/socket creation and makes bootstrap-IP + protect-before-connect control harder. Revisit only if HTTP/1.1-only DoH is required. |
| Socket control | `socket2` 0.6.7 | MIT/Apache-2.0 | Create socket → obtain fd → protect → connect with explicit control. `std::net` alone cannot call protect before connect. |
| Packet codec | `etherparse` 0.21.2 | MIT/Apache-2.0 | IPv4/IPv6/UDP parse/build, IPv6 extension-header iteration, checksum helpers. `pnet_packet` rejected (larger, datalink-oriented). Own cross-check checksum functions and fixtures guard against library changes. |
| Serialization | `serde` 1.0.230 + `serde_json` 1.0.158 + `serde_bytes` (as needed) | MIT/Apache-2.0 | Boundary JSON (config/stats). `prost`/protobuf rejected (codegen + extra tool; JSON is inspectable and small). `#[serde(deny_unknown_fields)]` on config. |
| Randomness | `rand` 0.10.5 (`OsRng`) | MIT/Apache-2.0 | Query IDs from OS CSPRNG. Pin minor: rand's API changes between minors. |
| Errors | `thiserror` 2.0.28 | MIT/Apache-2.0 | Typed errors in library crates. `anyhow` not used in libraries (only tests if needed). |
| Cache | `lru` 0.19.3 (fixed; ADR-005) | MIT | Small sharded `Mutex<LruCache>`: predictable, synchronous, no async runtime integration needed for one phone. `moka` rejected (extra async/sharding machinery for no benefit here). |
| URL/IDN/IP policy | `url` 2.5.9, `idna` 1.1.0, `ipnet` 2.12.3 | MIT/Apache-2.0 | Strict DoH URL parsing, IDNA host normalization, CIDR/IP policy for resolver config. |
| Diagnostics | `tracing` 0.1.45 + `tracing-subscriber` 0.3.24 | MIT | Structured events filtered to event codes; no `dbg!`/`println!` in release. Output is bridged to `on_log`, not stdout. |
| JNI | `jni` 0.22.5 | MIT/Apache-2.0 | Used only in `aetherdns-ffi::jni_shim`. |
| Async utilities | `tokio-util` 0.7.20 (`CancellationToken`), `futures` 0.3.34 | MIT | Cancellation and combinators. |
| Dev/test | `rcgen` 0.14.12, `proptest` 1.12.0, `tokio` `test-util`, `tempfile` | MIT/Apache-2.0 | Fixture certificates, property tests, paused time. `cargo-fuzz` (libFuzzer) for optional fuzz targets. |

Banned: `openssl`, `openssl-sys`, `native-tls`, any GPL/AGPL crate, unmaintained advisory crates, `unsafe` in non-FFI crates, `reqwest`, QUIC/DoQ crates, catalog-signature crates, `uniffi`.

### 3.1 Crypto provider sub-decision `[OPEN]`

`rustls` 0.23 defaults to `aws-lc-rs`, which needs CMake/assembly for Android cross-compilation; `ring` builds with the NDK C compiler and is simpler in `cargo-ndk`. **Recommendation:** start with `ring` (rustls feature) and verify the arm64 build + 16 KB alignment in the M0/M2 CI spike. Switching providers is a dependency-only change; it does not affect TLS policy. Record the result in `DECISIONS.md` change log (T-2).

---

## 4. Crate internals

### 4.1 `aetherdns-core::proto`

Pure DNS message layer over `hickory-proto` with our own policy:

- `parse_query(bytes) -> Result<Query, ProtoError>`: length ≤ family/client input cap (max 1472 IPv4 / 1452 IPv6 unfragmented at MTU 1500), header ≥ 12, `QR=0`, opcode QUERY, `QDCOUNT==1`, single question, compression pointers backward-only with a loop/step limit, label/name length limits (`NETWORKING.md` §11), exactly one OPT, strip unknown additional records, reject TSIG/TKEY/SIG(0).
- `ParseOutcome` distinguishes **drop silently** (header not trustworthy) from **FORMERR/NOTIMP/BADVERS reply** (question boundary safe). This mapping is table-driven from `NETWORKING.md` §10.
- `build_upstream_query(query, do_bit, id) -> Vec<u8>`: builds from typed validated fields, never patches the client buffer; `RD=1`, `AD=0`, EDNS payload 1232, no ECS, question case preserved.
- `validate_response(bytes, expected) -> Result<Response, ResponseError>`: `QR=1`, opcode, ID, question match (case-insensitive name, exact type/class), parse limits, no trailing garbage, RCODE accepted-set.
- `shape_client_response(response, client_id, client_edns_size, family_max) -> Vec<u8>`: rewrite ID, restore question case, strip upstream OPT/unknown options, add client-appropriate OPT, truncate at RR boundary with `TC=1` if over the effective limit `min(512 or client EDNS, family_max)` where `family_max` is 1472 (IPv4) / 1452 (IPv6); never emit > limit or > MTU 1500.
- `cache_key(query) -> CacheKey`: `(lowercase qname, qtype, qclass, DO, CD)`; TTL extraction helpers (min TTL, negative SOA rules per RFC 2308) live in `resolver`.
- Property tests: parse→serialize round-trip for generated messages; truncated inputs never panic; compression-loop inputs rejected in bounded time.

### 4.2 `aetherdns-core::tun`

- `TunReader` (dedicated OS thread): **polls** the borrowed non-blocking TUN fd together with an eventfd using `poll`/`epoll` (via safe abstraction), reads one packet per readiness event (64 KiB buffer), handles `EAGAIN`/`EINTR` without busy-looping, and wakes immediately when the eventfd is signaled on stop/network change. It never issues a blocking `read()` and never calls `setBlocking(true)`. The reader lives in `aetherdns-core`, which forbids unsafe; `aetherdns-ffi` wraps the borrowed fd in a safe `ManuallyDrop<File>`/`BorrowedFd`-based adapter implementing a small safe trait `PacketIo` (`poll`/eventfd registration, read/write) and passes it in. The unsafe raw-fd wrapper is in `aetherdns-ffi` and never closes the borrowed fd.
- `parse_packet(bytes, len, expected_v4, expected_v6_enabled, expected_v6) -> Result<ClientDatagram, TunDrop>`: IPv4/IPv6 per `NETWORKING.md` §3, destination MUST equal the canonical synthetic virtual DNS address for an enabled family (`10.111.222.3`, and `fd00::3` only when `ipv6=true`); other destinations drop (`drop_unexpected_destination`/`drop_ip_family_disabled`); IPv6 extension-header walk (≤ 8; reject Fragment/AH/ESP); UDP validation; protocol != UDP drops (`drop_non_udp`, including client TCP/53/TCP/853, no forwarding/RST/ICMP); dport 53 (`drop_non_dns`); payload ≤ family MTU cap (`drop_oversize_udp`); checksum policy; returns `{client_ip, client_port, dest_ip, dest_port, dns_payload_offset/len, family}`.
- `build_reply(client, dns_payload) -> Vec<u8>`: swaps addresses/ports, preserves IPv6 flow label/class, builds IPv4/UDP headers with checksums (or IPv6 with mandatory UDP checksum), sets DF on IPv4, never fragments, total length ≤ MTU 1500 and DNS payload ≤ 1472/1452.
- `TunWriter` (dedicated thread) drains a bounded channel of reply packets and calls `write_packet`; on `EAGAIN` retries via poll writable; other write errors increment `tun_write_error` and leave policy to the engine (fatal only on EBADF/ENODEV).
- Backpressure: `tokio::sync::mpsc` bounded 2048; overflow drops the incoming packet and increments `drop_backpressure` (input) or drops the response (output), matching `NETWORKING.md` §9.
- Unit fixtures: hex packets for IPv4, IPv6, IPv6 with Hop-by-Hop + Destination Options, fragmented v4/v6, truncated headers, wrong checksums, UDP with checksum 0 (v4), MTU boundary packets (1472/1452 payload max; 1473/1453 rejected; total > 1500 rejected), wrong-destination and non-UDP/TCP/53 packets dropped, and `ipv6=false` IPv6 packet rejected; client-output packets checked ≤ 1500 bytes.

### 4.3 `aetherdns-core::transport`

```rust
pub trait ProtectedSocketFactory: Send + Sync {
    fn protect(&self, fd: RawFd) -> bool;                 // synchronous, before connect
    fn udp_socket(&self, domain: Domain) -> Result<UdpSocket, TransportError>;
    fn tcp_socket(&self, domain: Domain) -> Result<TcpSocket, TransportError>; // unconnected
}

pub trait UpstreamTransport: Send + Sync {
    fn protocol(&self) -> DnsProtocol;
    async fn query(&self, msg: &[u8], deadline: Instant) -> Result<Vec<u8>, TransportError>;
    fn on_network_change(&self);
}
```

- **Only** `ProtectedSocketFactory` creates upstream sockets. It uses `socket2` to create the socket, obtains the raw fd, calls `protect(fd)`, and aborts with `PROTECT_FAILED` if false. It then sets non-blocking and converts to a Tokio socket (`TcpSocket::from_std_stream`/`UdpSocket::from_std`). For `connect()`, the socket must be connected **after** protection: `TcpSocket::new_*` creates an unconnected socket; protect; then `connect()`. A recording protector test asserts the order for UDP, TCP, DoT, DoH (`SI-01`).
- **`UdpTransport`**: connected UDP socket per pool slot (2 per upstream), 4096 receive buffer, per-socket in-flight map `{u16 id -> Pending}`, `OsRng` random unused ID, question recorded; one send, deadline 2.5 s; ICMP/connection errors or timeout → `TransportError::Timeout/Connect`. Late/mismatched datagrams are dropped and counted. Socket recycled on 60 s idle or network change.
- **`TcpTransport`** (internal): length-prefixed framing, one query per connection, pool 1, connect 3 s / query 2.5 s / idle 30 s, used when a UDP response has `TC=1`.
- **`DotTransport`**: `tokio-rustls` over a protected TCP socket; SNI = configured host; hostname verification against configured host; ALPN none; pipelining ≤ 32 in-flight per connection with ID+question matching; reconnect with jittered exponential backoff (0.5 s → 30 s); idle 30 s; 0-RTT disabled; any certificate/handshake failure is terminal (`UPSTREAM_TLS`) with **no plaintext fallback** (`SI-02`/`SI-03`).
- **`DohTransport`**: protected TCP socket → `tokio-rustls` (ALPN `h2`, SNI/Host = configured host, connect to a **bootstrap IP**, certificate verified against host) → `h2::client::handshake` → one multiplexed HTTP/2 connection per origin; POST `https://<host><dohPath>` with `content-type`/`accept: application/dns-message`, body = wire query, response limited to 65535 bytes; non-200 and 3xx are errors (no redirects); idle 60 s; reconnect with backoff; stream concurrency capped (100). DNS ID remains random (HTTP/2 stream already isolates responses).
- **Bootstrap + happy eyeballs**: encrypted resolvers require configured `addresses`. For DoT/DoH, connection attempts to configured IPs (v4/v6) are staggered by 250 ms; first successful TLS handshake wins and the others are cancelled (`NETWORKING.md` §12.4). No system resolver is ever called. If all fail → `UPSTREAM_UNAVAILABLE`/`UPSTREAM_TLS`.
- **Trust**: `rustls::ClientConfig` built from `webpki-roots` (bundled Mozilla roots) at engine creation; `ServerName::try_from(host)`; no dangerous verifier; no pinning. TLS 1.2 minimum, TLS 1.3 preferred; no compression; no early data.
- **Timeouts** use `tokio::time::timeout_at(deadline, ...)`; cancellation drops sockets/streams (TLS close_notify best-effort).

### 4.4 `aetherdns-core::resolver`

The query engine is a plain struct driven by the FFI layer:

```rust
pub struct Engine { /* config, transports, cache, inflight, metrics, cancel, network_epoch */ }

impl Engine {
    pub fn new(config: EngineConfig, factory: Arc<dyn ProtectedSocketFactory>, sink: Arc<dyn EventSink>) -> Result<Self, EngineError>;
    pub async fn handle_client_query(&self, ctx: ClientCtx, query: &[u8]) -> Option<Vec<u8>>;
    pub fn stats(&self) -> StatsSnapshot;
    pub fn on_network_changed(&self);
}
```

Pipeline (`NETWORKING.md` §2, §4–§8):

1. Parse/policy via `proto`; on parse failure produce FORMERR/NOTIMP/BADVERS or drop exactly per the failure matrix.
2. Cache lookup by `CacheKey`; hit → shape (TTL decremented, ID restored) → return. (M3+; M2 bypasses cache.)
3. In-flight coalescing: if the same key is already being resolved, await the leader's result via a `broadcast`/`watch` channel (followers get the same response or the same error; no re-election). (M3+.)
4. Ordered selection: primary then `fallbacks` in configured order; selection before send, never mid-query; no scoring/circuit breaker/probes.
5. Upstream query built with fresh `OsRng` ID and fixed EDNS policy; `query` executed with per-attempt deadline 2.5 s and overall deadline 6 s.
6. Response validation; UDP `TC=1` → internal TCP to the same resolver; on connect/TLS/timeout/SERVFAIL/REFUSED/FORMERR failure try the next resolver in order per the failure matrix (final RCODE surfaced; never synthesized NOERROR/NXDOMAIN).
7. Cache insert only validated, cacheable responses (no TC/SERVFAIL/REFUSED/FORMERR/NOTIMP/oversize); TTL rules, negative caching, caps 8192 entries / 8 MiB. (M3+.)
8. Shape to client; return bytes to the TUN writer. Late responses after client deadline are dropped; the task is cancelled and the upstream ID freed.

Concurrency/locking:

- Cache: 4 shards, `Mutex<LruCache<CacheKey, CacheValue>>` (short critical sections; never hold a lock across `.await`).
- In-flight table: `tokio::sync::Mutex<HashMap<CacheKey, Arc<InFlight>>>` only for short insert/remove; actual work runs in a spawned task holding a semaphore permit (global 1024, per-upstream 256).
- Metrics: atomics (`AtomicU64`) for counters; latency as lock-free ring of u16 ms samples per resolver (last 10 samples); stats snapshot built on demand.
- Bounded admission: if global in-flight is at cap, immediately synthesize SERVFAIL with `RA=1` and increment `resource_exhausted`; never queue unboundedly.
- Engine state: `Created → Starting → Ready → (Degraded) → Stopped/Fatal`; `Degraded` means running but recent upstream failures across all configured resolvers; it remains usable and never triggers automatic mode changes.

### 4.5 `aetherdns-core::config`

- Owns schema types mirroring `ARCHITECTURE.md` §4 and `NETWORKING.md` §18: `EngineConfig { schema, ipv6, primary, fallbacks }`, `ResolverConfig`, `DnsProtocol` (`PLAIN_UDP`, `DOT`, `DOH` — no `DOQ`), with `serde` (`camelCase`, `deny_unknown_fields`). Shape is unchanged from v2.0. When `ipv6=false`, semantic validation requires every resolver to retain at least one IPv4 address in `addresses` (IPv6-only resolver config rejected `INVALID_CONFIG`); IPv6 addresses are skipped/fail fast while disabled.
- Validation rules: `schema == 1`; IDs `[a-z0-9._-]{1,64}`, unique (primary + fallbacks); `PLAIN_UDP` has no host/`dohPath` and 1..8 addresses; `DOT`/`DOH` have host (IDNA/punycode normalized) + 1..8 addresses unless host is an IP literal; port 1..65535; DoH path starts `/`, no fragment, no whitespace, length ≤ 2048; IP policy per `SECURITY.md` §6.2 (no 0.0.0.0, loopback, link-local, multicast, unspecified, broadcast; RFC1918/ULA only with `localResolver=true`); `fallbacks.len() <= 4`; depth ≤ flat.
- `host`/`port`/`dohPath` are optional (`Option`), `addresses`/`fallbacks` default `[]` (semantic validation requires ≥ 1 address), `localResolver` defaults `false`, `ipv6` defaults `true`. Limits are fixed constants, not config.
- No profile/routingMode/limits/trust/autoSelect/pins/dohMethod fields; removed features have no placeholders.
- Bundled `presets.json` is the only bundled resolver asset (validated by Kotlin JVM tests and a small repo script/test); `curated-routes.json` was removed in v2.1. There is no catalog crate, route asset, or remote signature verification. The Rust engine still validates config received over FFI (defense in depth). TUN virtual-DNS/local-address constants are compile-time Rust/Kotlin constants verified by contract tests.

### 4.6 `aetherdns-ffi`

- `cdylib` name `aetherdns_core` → `libaetherdns_core.so` (plus `rlib` so the C ABI is testable from Rust).
- C ABI (authoritative, matches `ANDROID_INTEGRATION.md` §5.3):

```c
typedef struct AetherEngine AetherEngine;
typedef struct AetherCallbacks {
  void* ctx;
  bool (*protect_socket)(void* ctx, int fd);
  void (*on_state)(void* ctx, int state);
  void (*on_log)(void* ctx, int level, const char* event_code, const char* message);
} AetherCallbacks;

AetherEngine* aether_engine_new(const char* config_json, AetherCallbacks cb,
                                char* err_buf, size_t err_buf_len);
int  aether_engine_start(AetherEngine* e, int tun_fd);
void aether_engine_stop(AetherEngine* e);
void aether_engine_destroy(AetherEngine* e);
char* aether_engine_stats_json(AetherEngine* e);
char* aether_engine_last_error(AetherEngine* e);
void aether_engine_on_network_changed(AetherEngine* e);
void aether_free_string(char* p);
```

- JNI symbols on `app.aetherdns.native.NativeBridge` wrap the C ABI one-to-one (`nativeCreate`, `nativeStart`, `nativeStop`, `nativeDestroy`, `nativeGetStats`, `nativeGetLastError`, `nativeOnNetworkChanged`).
- Every `extern "C"` and JNI entry wraps its body in `catch_unwind` (`AssertUnwindSafe`), maps panics to `PANIC`/`INTERNAL`, and never unwinds across the boundary. Release profile stays `panic = "unwind"`.
- Handle table: `Mutex<HashMap<u64, Arc<Handle>>>` with a generation in the upper bits; stale handles return `NOT_RUNNING`; destroy removes the entry and waits for the Arc refcount to drain before freeing; callback `GlobalRef` is deleted only after threads have joined and no call can fire.
- `aether_engine_start`: validates state (`Created`/`Stopped`; `ALREADY_RUNNING` if running), starts a Tokio multi-thread runtime (`worker_threads = 2`, `enable_all`, `thread_name("aetherdns-io")`), launches the TUN reader thread (dedicated, poll-based on the non-blocking borrowed fd + eventfd; blocks in poll, not read) and writer thread, emits `on_state(STARTING)` then `READY` when the TUN reader is alive and the writer is ready. Returns `0` on successful launch; asynchronous failures arrive as `on_state(FATAL)` + `last_error`.
- `aether_engine_stop`: idempotent. Sets the cancellation token, wakes the TUN reader (poll on fd + eventfd — **not** the borrowed fd), cancels in-flight tasks via `JoinSet::abort_all` + drop, closes transports (best-effort TLS close), asks the writer to drain/abort, then waits for threads with a 2 s timeout. The borrowed TUN fd is **never closed** by Rust.
- `aether_engine_destroy`: calls stop if needed, joins/aborts (bounded), deletes callback refs, invalidates handle, frees memory.
- `aether_engine_on_network_changed`: increments an atomic epoch + notifies a `Notify`; the engine closes idle pooled sockets and re-creates pools lazily on the new network epoch. Never blocks the caller.
- Strings: Rust→Kotlin results are Rust-allocated `CString` freed by `aether_free_string` after Kotlin copies to a `jstring`; Kotlin→Rust strings are copied and validated; no pointer outlives the call; callbacks receive only primitives + short UTF-8 strings (event code ≤ 48 chars, message ≤ 512 bytes, truncated with an ellipsis marker by Rust).
- Config size limit 64 KiB; stats ≤ 16 KiB; on oversize, return `INVALID_CONFIG` / truncated stats with a counter.

---

## 5. Threading and runtime lifecycle `[DECISION]` ADR-004

| Thread | Created by | Purpose | Blocking? |
|---|---|---|---|
| Caller (Kotlin `Dispatchers.IO`) | Kotlin | `nativeCreate`/`nativeStart`/`nativeStop`/`nativeDestroy`/stats | Short; start/stop bounded |
| TUN reader | Rust (`aetherdns-ffi` + core `tun`) | poll(fd + eventfd) on non-blocking TUN fd → read → parse → dispatch | Blocks in poll (dedicated OS thread), never blocking read |
| Tokio workers (2) | Rust engine runtime | All upstream I/O, timers, cache, shaping | No blocking calls |
| TUN writer | Rust | Serialized write to TUN fd from bounded channel; poll on EAGAIN | Dedicated OS thread |

- One Tokio runtime **per engine handle** (one per VPN session), created in `aether_engine_start`, shut down in `aether_engine_stop`. No global runtime, no runtime shared across sessions. This keeps state, pools, cache and cancellation scoped to a TUN lifetime and makes stop deterministic.
- `protect_socket` callbacks run on the Tokio worker that creates a socket. The JNI shim attaches that thread once (`attach_current_thread_permanently`) and detaches at worker shutdown; it never stores a `JNIEnv` in a `Send` type. The JVM `GlobalRef` for callbacks is held by the handle.
- `on_state`/`on_log` callbacks are non-blocking: the JNI shim calls the Kotlin callback, which only enqueues into a `Channel`/ring buffer. `protect_socket` is synchronous (must return before connect) and is the only callback Kotlin must answer inline.
- No `std::sync::Mutex` guard lives across `.await`; async locks are `tokio::sync`; counters are atomics.
- Deterministic tests use `tokio::time::pause()` for timeout/backoff logic; transport tests use real loopback fixtures and paused time where safe.

Shutdown ordering (matches `ANDROID_INTEGRATION.md` §5.8):

```
Kotlin: nativeStop ─▶ cancel token + wake TUN reader
Rust:   stop admitting → abort/await in-flight (deadline ≤ 2 s) → close pools
        → reader thread exits → writer drains/aborts → runtime.shutdown_timeout(2 s) → join
Kotlin: close ParcelFileDescriptor → nativeDestroy
Rust:   release callback GlobalRef → invalidate handle → free
Timeout path: log STOP_TIMEOUT, leave fd untouched, no further callbacks, mark destroyed (tested by fault injection)
```

---

## 6. FFI data contract

### 6.1 Config (`schema = 1`)

Matches `NETWORKING.md` §18. Serde uses `#[serde(rename_all = "camelCase", deny_unknown_fields)]`; enum values are uppercase strings (`PLAIN_UDP`, `DOT`, `DOH`). Limits are fixed constants, not config.

```rust
fn default_true() -> bool { true }

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct EngineConfig {
    pub schema: u32,                       // must be 1
    #[serde(default = "default_true")]
    pub ipv6: bool,
    pub primary: ResolverConfig,
    #[serde(default)]
    pub fallbacks: Vec<ResolverConfig>,    // 0..4
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ResolverConfig {
    pub id: String,                        // [a-z0-9._-]{1,64}
    pub protocol: DnsProtocol,             // PLAIN_UDP | DOT | DOH
    #[serde(default)]
    pub host: Option<String>,              // required for DOT/DOH; absent for PLAIN_UDP
    #[serde(default)]
    pub port: Option<u16>,                 // default 53 / 853 / 443
    #[serde(default)]
    pub doh_path: Option<String>,          // DOH only; starts '/', no fragment, ≤ 2048; may carry secret token in memory only
    #[serde(default)]
    pub addresses: Vec<String>,            // 1..8 IPs (upstream or bootstrap); default []; semantic validation requires ≥ 1
    #[serde(default)]
    pub local_resolver: bool,              // permits RFC1918/ULA addresses with warning; default false
}
```

- `Option<T>` fields may be omitted or `null`. `fallbacks`/`addresses` default to `[]`; `localResolver` defaults to `false`; `ipv6` defaults to `true`. All other fields are required. With these defaults, the example in `NETWORKING.md` §18 is a valid config.
- Kotlin resolves secrets (DoH token/path) into `dohPath` at service start from `SecretStore`; the config is decrypted in memory, never logged, never persisted in plaintext by Rust (`ANDROID_INTEGRATION.md` §5.4).
- Unknown fields, wrong types, missing required fields, invalid enum strings → `INVALID_CONFIG` with a path-qualified message in `last_error` (e.g. `primary.addresses[0]: invalid IP`).
- Adding a field requires `schema` 2; Kotlin and Rust ship together, so v1 rejects unknown fields (fail closed).
- No `profile`, `routingMode`, `autoSelect`, `limits`, `trust`, `spkiPins`, `dohMethod`, `ipv4`/`ipv6` lists, `tags`, `DOQ`, or `STRICT` fields exist.

### 6.2 Stats (`schema = 1`, ≤ 16 KiB)

```json
{
  "schema": 1,
  "engineVersion": "0.1.0",
  "state": "READY",
  "uptimeMs": 123456,
  "queries": 4201,
  "cacheHits": 1730,
  "cacheMisses": 2471,
  "coalesced": 88,
  "upstreamAttempts": 3011,
  "timeouts": 12,
  "upstreamErrors": 4,
  "tlsFailures": 0,
  "protectFailures": 0,
  "resourceExhausted": 0,
  "truncatedClient": 3,
  "drops": {"ipMalformed": 0, "ipFragment": 0, "nonUdp": 0, "nonDns": 0, "backpressure": 0, "dnsMalformed": 0},
  "cache": {"entries": 512, "bytes": 1048576},
  "queue": {"in": 0, "out": 0},
  "resolvers": [
    {"id": "cloudflare-doh", "protocol": "DOH", "latencyMsP50": 21, "failures": 0, "lastError": null}
  ],
  "rcode": {"NOERROR": 3900, "NXDOMAIN": 180, "SERVFAIL": 5}
}
```

- Counters are monotonic since engine start unless reset by a new session; `latencyMsP50` is the median of the last 10 real-query samples (0/null when no samples); `lastError` is an event code string ≤ 48 chars, never a message containing qnames. `engineVersion` is the Rust workspace version (shown in Diagnostics; it is why no separate `nativeVersion` FFI function is needed).
- There is no health/probe field; there are no background probes. `resolvers[]` reports real-query latency/failures only.
- Kotlin parses with bounds and ignores unknown fields (forward-compatible); missing fields default to zero/null.

### 6.3 Result codes and states

Result codes exactly as `ANDROID_INTEGRATION.md` §5.6: `0 OK, 1 INVALID_CONFIG, 2 ALREADY_RUNNING, 3 NOT_RUNNING, 4 TUN_IO, 5 RUNTIME, 6 PANIC, 7 PROTECT_FAILED, 8 RESOURCE_EXHAUSTED, 9 UNSUPPORTED`.
States exactly: `0 Created, 1 Starting, 2 Ready, 3 Degraded, 4 Stopped, 5 Fatal`.

---

## 7. Failure and panic policy

- No `unwrap`/`expect`/indexing on untrusted input in library crates; workspace lints deny `clippy::unwrap_used`/`clippy::expect_used` outside tests (allow with justification only for proven invariants).
- No `panic!` on packet input; parse errors are values. FFI catches panics, marks state `Fatal`, logs `PANIC`, and returns `PANIC`/`INTERNAL`.
- Allocation limits: all buffers tied to message limits (`NETWORKING.md` §9/§11); no `Vec::with_capacity` from an untrusted count without a cap.
- No `static mut`; globals limited to the JVM pointer `OnceLock` in the FFI shim.
- Fatal engine errors (TUN EBADF/ENODEV, runtime failure) → `on_state(Fatal)` → Kotlin stops the VPN (visible failure; no silent proxy).
- Transport errors are per-query values and mapped per the failure matrix; TLS failure is an error for the attempt/resolver, never downgraded to plaintext.

---

## 8. Performance budget (validated in M5 on device)

| Path | Target |
|---|---|
| UDP cache hit (TUN packet in → reply out, Rust only) | ≤ 0.5 ms p95 on device |
| UDP cache miss overhead (excluding upstream RTT) | ≤ 2 ms p95 |
| DoH/DoT connection setup (first query on cold pool) | bounded by network; no per-query handshake after pool warm |
| Engine RSS steady state | ≤ 24 MB; cache ≤ 8 MiB |
| Binary size (`libaetherdns_core.so`, arm64, stripped in APK) | ≤ 4 MB (track per release; no hard gate) |
| CPU idle | no wakeups without queries/timers; 2 workers parked |

Benchmarks: optional `criterion`-style micro-benchmarks for proto/tun (host), on-device `stats` timing in Diagnostics. No benchmark gates merge; regressions > 20% investigated.

---

## 9. Rust testing hooks (details in `TESTING.md`)

- `aetherdns-testkit` exposes fixture resolvers (UDP/TCP/DoT/DoH) with scripted behaviors, an in-memory `ProtectedSocketFactory` recorder, and rcgen certificate chains.
- Engine is generic over the socket factory and event sink, so integration tests exercise the real engine against loopback fixtures without Android.
- The C ABI is tested from Rust integration tests (`extern "C"` calls, null args, double destroy, stale handle, oversize config, panic injection behind a test-only hook).
- Fuzz targets: `dns_query`, `dns_response`, `tun_packet`, `config_json` (optional smoke job/local; findings become regression seeds).

---

## 10. Open Rust questions

1. `[OPEN]` rustls crypto provider `ring` vs `aws-lc-rs` (build spike in M0/M2; §3.1, T-2).
2. `[OPEN]` `hickory-proto` codec feature set vs minimal own codec — validate with the M2 spike and property tests; fallback is own parser for the strict subset we accept (T-3).
3. `[ASSUMPTION]` `etherparse` covers all parsing/building we need (IPv6 extension headers, checksums); verify in M2 with fixtures; own helpers remain for checksum cross-checks.
4. `[ASSUMPTION]` `h2` direct client is sufficient for the DoH resolvers the owner uses (no HTTP/1.1 fallback, no redirects). If a needed resolver requires HTTP/1.1, evaluate a minimal HTTP/1.1 POST client in M3.
5. `[OPEN]` MSRV: pin the workspace MSRV to the stable toolchain chosen at M0 (`BUILD_AND_CI.md` §3); re-evaluate per dependency bump.
6. `[ASSUMPTION]` `cargo-ndk` cross-compile for `aarch64-linux-android` produces 16 KB-aligned `.so`; validated by M0/M2 CI spike.
