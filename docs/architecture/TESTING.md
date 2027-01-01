# AetherDNS — Testing Strategy (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `NETWORKING.md` §9–§16 (limits, failure matrix, leak analysis), `SECURITY.md` §2/§13 (SI-01..SI-17), `ANDROID_INTEGRATION.md` §7, `RUST_CORE.md` §9, `BUILD_AND_CI.md` §7–§10, `OWNER_DECISIONS.md` (O-12), `ROADMAP.md` (M0–M5)
**Grounding:** Phase 0 audit §4.5 (reference has zero tests, no test source sets, no CI test/lint step), §7.6 (on-device checklist); routing/IPv6/MTU/TCP/Private DNS/TUN corrections from `NETWORK_ROUTING_REVIEW.md` (historical record).
**v2.2 sign-off:** Owner approvals/confirmations recorded 2026-12-31 (`OWNER_DECISIONS.md` §3); M0 gate now includes backup restore + fingerprint verification and `v0.0.x` dry run with the real keystore; signing fingerprint normalized to 64 lowercase hex.
**v2.1 revision:** Removed curated-route asset tests; added virtual-DNS-only route/address constants, `allowFamily(AF_INET6)`, MTU/EDNS 1472/1452 boundary, upstream TCP vs client TCP/53, Private DNS device-behavior, and non-blocking TUN poll tests. No physical device tests have been run yet.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Principles

1. **Controlled fixtures are the oracle.** Every protocol, cache, transport, and failure test runs against in-process/loopback fixture servers and packet corpora committed to the repo. A test suite must never fail only because a public resolver is blocked, slow, or changed its answer.
2. **Public DNS is a manual smoke test, not a gate.** A manual query against a chosen public provider (when the owner's network allows it) is recorded as environment-dependent evidence; it is never part of CI gating.
3. **Test the guarantees, not the implementation.** Each security invariant (`SI-01..SI-17`), each row of the failure matrix (`NETWORKING.md` §10), and each fixed limit (`§9`) has at least one named test.
4. **Determinism first.** Time is injectable (`tokio::time::pause()` in Rust, injectable `Clock`/dispatcher in Kotlin); random IDs are asserted statistically or via injected RNG in tests; network changes are events in tests, not real toggles.
5. **CI runs host/JVM tests and builds; the phone is the physical VPN test device.** CI has no emulator matrix, no cloud devices, and no instrumentation gate (O-12). The Galaxy A22 (Android 13/API 33, arm64-v8a) is the only on-device test device; Android 14–16 behavior is code-reviewed and statically checked only.
6. **No test secrets or query data in fixtures.** Test certs are generated locally; qnames are `.invalid`/`.test`; no captured user data.

---

## 2. Test layers and where each runs

| Layer | Scope | Runtime | Where it runs |
|---|---|---|---|
| L1 Rust unit | `aetherdns-core` modules (`proto`, `tun`, `config`, `resolver` policy, `transport` helpers), `aetherdns-ffi` handle table | `cargo test --locked` (host) | CI every PR; optional Termux local |
| L2 Rust property + optional fuzz | parser/serializer invariants, malformed inputs, config JSON, TUN packets | `proptest`; `cargo-fuzz` optional manual/local | Proptest in CI; fuzz smoke manual/local only |
| L3 Rust integration | real engine + loopback fixture resolvers + recording protector + fake TUN | `cargo test --test ...` | CI every PR |
| L4 Kotlin JVM unit | `:core` domain/validation/state machine/error mapping/import-export schema; `:app` pure-JVM helpers (repositories logic, stats parser, native wrapper seams, fixture asset validation) | `./gradlew testDebugUnitTest` | CI every PR |
| L5 Physical device | real Wi-Fi/cellular, consent, FGS/notification, boot, Private DNS, revoke, upgrade, RTL | manual checklist + in-app diagnostics export | Owner's API 33 Galaxy A22 only (O-12) |
| L6 Build/release verification | signing, alignment, manifest, ABI, checksums/manifest, versionCode, R8/JNI keep rules | shell in CI | `release.yml` + debug equivalent in `ci.yml` |

Coverage: line coverage may be reported locally (JaCoCo/Kover or `cargo llvm-cov`) but is **not** a gating target. Required: every failure-matrix row, every SI invariant, and every public API branch of `proto`/`tun`/`resolver` has an explicit test; review untested new code at each milestone exit.

---

## 3. Rust unit tests (L1)

### 3.1 `aetherdns-core::proto`

- Query parse: minimal query, EDNS0 with DO, ECS option stripped, multiple questions (FORMERR), QDCOUNT=0 (FORMERR), opcode NOTIFY/UPDATE (NOTIMP), `QR=1` (drop), TSIG/TKEY/SIG(0) (NOTIMP), unknown additional records stripped, compressed names (backward pointers), forward pointer (reject), pointer loop (reject in bounded steps), label > 63 / name > 255 (reject), trailing garbage after question (FORMERR/drop per policy), header < 12 bytes (drop), EDNS version 1 (BADVERS reply with OPT).
- Upstream query builder: `RD=1`, `AD=0`, `CD` preserved, one OPT with payload 1232, DO preserved, no ECS, question case preserved, fresh ID injected, never reuses client buffer bytes (build from typed fields).
- Response validation: QR=1, opcode match, ID match/mismatch, question match (case-insensitive name, type/class), unmatched question, trailing bytes, compression loop, count mismatch, RCODE set.
- Shaping: ID restored; truncation at RR boundary sets TC and keeps whole RRs; 512-byte limit without client EDNS; advertised EDNS 4096 clamped to family cap 1472 IPv4 / 1452 IPv6; effective limit `min(512 or EDNS, family_max)`; response ≤ limit and ≤ MTU 1500 always; OPT present iff client sent OPT; extended RCODE passthrough; minimal TC response when header+question barely fits; input payload > family cap dropped `drop_oversize_udp`.
- Cache key: case-insensitive qname, qtype/qclass included, DO and CD separate keys.

### 3.2 `aetherdns-core::tun`

- IPv4 parse: valid UDP/53 addressed to virtual DNS `10.111.222.3`, wrong version, IHL < 5, total length > captured, total length < IHL+8, protocol TCP/other (drop `drop_non_udp`, no forwarding/RST/ICMP), client TCP/53 to virtual DNS (drop + timeout expectation/counter), dport != 53 (drop `drop_non_dns`), source port 0 (drop), fragmented (`MF=1` or offset ≠ 0 → drop `drop_ip_fragment`), options present (accepted, reply has none; available payload reduced accordingly), bad UDP checksum (drop), UDP checksum 0 on IPv4 (accept), wrong destination IP (drop `drop_unexpected_destination`), payload > 1472 B (drop `drop_oversize_udp`), 1472 B accepted, 1473 B rejected, total packet > MTU 1500 rejected.
- IPv6 parse: valid UDP/53 addressed to virtual DNS `fd00::3` when `ipv6=true`, payload length mismatch, destination != `fd00::3` dropped, any IPv6 packet dropped with `drop_ip_family_disabled` when `ipv6=false`, Hop-by-Hop + Destination Options chain accepted (reducing available payload below 1452), > 8 extension headers dropped, Fragment header dropped, AH/ESP rejected, non-UDP next header dropped, UDP checksum 0 dropped (illegal v6), bad UDP checksum dropped, payload > 1452 B (minimal headers) dropped, 1452 B accepted, 1453 B rejected.
- Reply builder: swaps addresses/ports, IPv4 header checksum correct (independent checksum function), IPv4 UDP checksum computed (not zero), IPv6 UDP checksum with pseudo-header correct, IPv6 traffic class/flow label preserved, DF set, payload length exact, no fragmentation, total ≤ MTU 1500, DNS payload ≤ 1472/1452.
- Reader/writer: non-blocking fd polled with eventfd; no blocking `read()`; `EAGAIN` does not spin (readiness wait); stop wakes reader promptly; writer retries `EAGAIN` via poll writable; borrowed fd never closed by Rust.
- Fixtures: hex packets committed as `.json`/`.hex` with expected outcome; golden reply bytes compared; contract test asserts Kotlin and Rust share the exact TUN constants (`10.111.222.1`/`.3`, `fd00::2`/`::3`).

### 3.3 `aetherdns-core::config` and static assets

- Valid/invalid resolver invariants (protocol/host/port/`dohPath`/`addresses`/`localResolver`/IDs) per `ARCHITECTURE.md` §4, `NETWORKING.md` §18, and `RUST_CORE.md` §4.5. `ipv6=false` requires ≥1 IPv4 address per resolver; IPv6-only resolver rejected `INVALID_CONFIG` when disabled; `localResolver` never affects routes.
- IP policy: reject `0.0.0.0`, `127.0.0.1`, `::1`, `fe80::1`, `ff02::1`, multicast, unspecified, IPv4-mapped variants; RFC1918/ULA rejected without `localResolver`, accepted with it; malformed IP strings.
- Schema strictness: `schema == 1`; unknown fields rejected; future schema rejected; `fallbacks` > 4 rejected; `addresses` 1..8; duplicate resolver IDs; DoH path must start `/`, no fragment/whitespace, ≤ 2048; ports 1..65535; plain UDP has no host/`dohPath`; DoT/DoH require host/addresses unless host is IP literal; flat depth.
- No removed fields exist (`profile`, `routingMode`, `autoSelect`, `limits`, `trust`, `spkiPins`, `dohMethod`, `DOQ`, `STRICT`); a config containing one fails validation.
- Static assets validated by Kotlin JVM tests (`:app`/`:core`, shared JSON fixtures): `presets.json` schema/unique IDs/protocol fields/IP policy; assert **no** `curated-routes.json` asset and no route-list fields exist (v2.1). There is no catalog crate, signature check, or remote fetch test.
- Builder contract tests (Kotlin/JVM with a fake `VpnService.Builder` recorder): for `ipv6=true` emits local `10.111.222.1/32` + `fd00::2/128`, DNS `10.111.222.3` + `fd00::3`, routes only `10.111.222.3/32` + `fd00::3/128`; for `ipv6=false` emits no IPv6 DNS/route and calls `allowFamily(AF_INET6)`; never emits resolver/fallback/bootstrap/`localResolver` routes, default route, curated routes, or `allowBypass()`; `setMtu(1500)`; does not call `setBlocking(true)`.

### 3.4 `aetherdns-core::resolver` unit-level

- Cache (M3): TTL decrement, expiry (paused time), TTL 0 not cached, cap 8192 entries / 8 MiB eviction, negative caching NXDOMAIN/NODATA with SOA MINIMUM, no negative cache without SOA, SERVFAIL/REFUSED/FORMERR/NOTIMP/TC not cached, DO/CD key separation, 24 h positive cap, 1 h negative cap.
- Selection: configured primary then ordered fallbacks only; failover on connect/timeout/TLS/RCODE failure; selection before send, never mid-query; no scoring/EWMA, no circuit breaker, no background probes.
- Deadline/retry policy: total 6 s, attempt 2.5 s, no blind retry to the same UDP server, failover sequence, final SERVFAIL (or final explicit RCODE per failure matrix), client deadline cancels and frees ID.
- Coalescing (M3): two identical queries → one upstream request, both get response; follower cancelled independently; leader failure propagates to followers; different keys not coalesced; no re-election.
- Admission: 1024 global in-flight → immediate SERVFAIL + `resource_exhausted`; 256 per-upstream queue/limit; queue depth 2048 backpressure drop + counter.
- Stats: counters increment correctly; snapshot schema/field names match `RUST_CORE.md` §6.2 including `engineVersion`; ≤ 16 KiB on overflow/truncation.

### 3.5 `aetherdns-ffi`

- Handle table: create/start/stop/destroy happy path; double stop (idempotent); stop before start; destroy while stopped; use-after-destroy returns `NOT_RUNNING`; concurrent create/destroy stress; generation counter; null pointers for config/callbacks/error buffer; oversize config; invalid JSON; wrong schema; a callback returning false from `protect` → `PROTECT_FAILED`; panic injection (test-only feature) returns `PANIC` and never unwinds; string lifetime (`aether_free_string` once, copied values intact).
- State/result code mapping matches `ANDROID_INTEGRATION.md` §5.6 exactly (table-driven test against constants).
- No callbacks after destroy; `nativeDestroy`/`aether_engine_destroy` frees callback reference only after threads join.

---

## 4. Property tests and fuzzing (L2)

| Target | Properties / assertions | Corpus |
|---|---|---|
| `dns_query` | never panics; parser returns within message bounds; re-serializing a parsed accepted query is valid; random mutations of valid queries never allocate > O(message length) | seed valid queries + edge cases from §3.1 |
| `dns_response` | same + validation never accepts mismatched ID/question; shaping never exceeds client limit; truncation never splits a record | crafted responses, large answers, compression-heavy |
| `tun_packet` | parser never panics and rejects or returns a bounded `ClientDatagram`; reply builder produces a packet ≤ MTU 1500 that re-parses to the same ports/addresses; destination must be enabled virtual DNS; non-UDP dropped | IPv4/v6 fixtures + mutations |
| `config_json` | validation never panics on arbitrary JSON; rejected inputs never reach `Ok`; memory growth bounded for huge nesting/strings | configs + malformed/import files |

- Proptest runs in `cargo test` with a fixed case count on PRs. `cargo-fuzz` is optional: manual `workflow_dispatch` or local run (30 s per target), never a PR gate and no scheduled workflow (ADR-015). Any finding becomes a regression seed before the fix.

---

## 5. Integration testing with controlled fixtures (L3)

`aetherdns-testkit` provides:

- **Fixture resolvers** on loopback (`127.0.0.1`, `::1`) ephemeral ports: UDP, TCP, DoT (rustls with rcgen test CA), DoH (h2 over TLS, test CA). Each accepts a scriptable behavior: answer with canned response; delay N ms; drop first k packets; return `TC=1` then answer over TCP; return SERVFAIL/REFUSED/FORMERR; return wrong ID/question/trailing garbage; return response larger than client limit; return NXDOMAIN with SOA; close connection mid-read; reject TLS handshake; present wrong-host certificate; present expired certificate; present untrusted CA; return HTTP 3xx/non-200/oversized body; hold stream open until deadline.
- **Recording `ProtectedSocketFactory`**: records order of `(create, protect, connect)` per socket, can fail protect for a given transport/fd, and asserts `protect` precedes every `connect` and that no socket is ever created bypassing the factory.
- **Test trust roots:** an rcgen root is injected into the engine builder only through a test-only constructor (Rust API), never through the production config schema; production builds always use bundled `webpki-roots`. This keeps `SI-03` meaningful in production.
- **Fake TUN**: an in-memory duplex channel implementing `PacketIo`, so TUN reader/writer threads can be tested without Android; plus a real-pipe/fd integration test on Linux.
- **Engine harness:** builds an `Engine` with fixture resolvers and a paused/fast clock, submits raw DNS queries, returns raw replies.

Key integration scenarios:

1. **UDP happy path** — query in, fixture answer out; ID rewritten; M3+ cache hit on second query with TTL decremented and no upstream call; M2 forwards each query (no cache).
2. **UDP TC → internal TCP fallback (M3)** — UDP fixture returns `TC=1`, TCP fixture returns full answer; client gets full answer; cache stores only valid final answer. In M2 the `TC=1` reply is passed through to the client without internal TCP (TC pass-through test in `engine_udp.rs`).
3. **TCP fallback fails** — client gets the TC response, no hang beyond deadline.
4. **DoT success (M3)** — TLS to test CA fixture with correct host; `protect` before connect; query answered over TLS; no UDP datagrams sent to the resolver (assert on fixture).
5. **DoH success (M3)** — h2 POST, correct `:authority`/path/headers, answer returned, connection reused for a second query (one TLS handshake recorded).
6. **Fail-closed** — DoT/DoH TLS failure → SERVFAIL; fixture asserts zero plaintext UDP queries (`SI-02`).
7. **Wrong host / expired / untrusted cert** → `UPSTREAM_TLS`, no fallback.
8. **Bootstrap** — resolver configured with host + bootstrap IP; assert fixture receives the connection on the bootstrap IP and no system resolver lookup is performed. Enforced by construction: the transport constructor takes only IP addresses and never a hostname; no `ToSocketAddrs`/system-resolver path exists in the engine.
9. **Response mismatch** — wrong ID, wrong question, source mismatch → dropped, query continues waiting and succeeds with a later correct response or times out; nothing cached.
10. **Timeouts/retries/failover** — first resolver silent, second answers; total ≤ 6 s (paused time); attempt ≤ 2.5 s; deterministic order; no health/circuit-breaker state.
11. **Network change** — `on_network_changed` closes/idles pools and clears cache, bumps epoch; next query creates a new protected socket; in-flight queries complete or fail per policy without panic.
12. **Shutdown** — stop while queries in flight; stop with idle sockets; double stop; assert no callbacks after stop returns; assert borrowed fd is not closed by Rust (harness detects); join within 2 s; timeout-path fault injection (test-only hook to stall a task) handled and logged.
13. **Backpressure** — flood fake TUN beyond queue depth; drops counted; bounded memory (bounded allocator/RSS assertion in stress test).
14. **Coalescing (M3)** — two identical in-flight queries produce one upstream request; both receive the same shaped answer with their own IDs; follower cancellation does not cancel leader.
15. **Cache/network-change reset (M3)** — cached answer served; network change clears cache and pools; next query hits upstream.
16. **MTU/EDNS shaping (M2/M3)** — IPv4/IPv6 fixture answers larger than 1472/1452 B produce truncated `TC=1` responses that never exceed MTU 1500; client EDNS 4096 still receives ≤ family cap; client input > cap dropped with counter; truncated reply causes no crash.
17. **Client TCP/53 unsupported (M2/M3)** — inject a TCP SYN/segment addressed to virtual DNS into fake TUN; assert no response bytes are written, `drop_non_udp`/`client_tcp_unsupported` increments, no forwarding/RST; in M2 an upstream UDP `TC=1` response is passed through to the client with TC set (no internal TCP fallback; protected internal TCP recovery is M3 per `ROADMAP.md`).
18. **IPv6 disabled (M2)** — engine configured `ipv6=false` drops injected IPv6 virtual-DNS packets with `drop_ip_family_disabled`; IPv4 path works; AAAA query over IPv4 path answered; config with IPv6-only resolver rejected.
19. **Non-DNS to virtual DNS (M2)** — ICMP/UDP non-53/TCP packets to `10.111.222.3`/`fd00::3` dropped with counters and no output; packets to any other destination (e.g. `8.8.8.8`, resolver bootstrap IP) arriving unexpectedly are dropped `drop_unexpected_destination` (never forwarded).
20. **Non-blocking TUN (M2)** — fake poll/eventfd harness asserts reader waits in poll, handles `EAGAIN`, wakes on stop eventfd, and exits ≤ 2 s.

---

## 6. Kotlin tests (L4) and optional local instrumentation

### 6.1 JVM unit tests (`./gradlew testDebugUnitTest`)

- `:core` model validation mirrors Rust rules: all invariants from `ARCHITECTURE.md` §4 / `NETWORKING.md` §18; shared JSON fixture files exercised by both Kotlin and Rust tests so schemas agree.
- `:core` `VpnStateMachine`: every transition in `ARCHITECTURE.md` §6.1 including illegal events ignored, `Connected` only after TUN+Ready (`SI-12`), cancel while Starting, Error→Retry, Revoked→disconnected, stale events from an old session/generation ignored.
- `:core` `VpnController` logic with fake engine/service seam: connect → consent needed → start; disconnect while starting; restore banner when desired=Connected but service not running; debouncing repeated taps; no `Connected` before engine Ready.
- `:core` `ErrorMapper`: every native result code and exception maps to expected `AetherErrorCode` and user string resource; detail redaction (no URL userinfo, no qnames, no stack traces).
- `:app` repository logic (pure-JVM-testable parts): JSON atomic write (temp+rename), corrupt file handling preserves previous file, schema migration, caps enforced, import validation (reuse fixtures), export secrets redacted by default, DataStore defaults/validation; SecretStore logic with an injected cipher/fake Keystore plus real Keystore round-trip/tamper check listed in the physical checklist/instrumentation; no plaintext token in files/logs/exports.
- `:app` `NativeEngine` wrapper: result-code mapping; `UnsatisfiedLinkError` propagates (not swallowed); idempotent close; no external call on main thread (assert via test dispatcher/thread check).
- `:app` Stats parser: valid snapshot (`engineVersion`), missing fields default, unknown fields ignored, > 16 KiB rejected/truncated.
- Static assets: parse `presets.json` from assets/resources; enforce schema, unique IDs, IP policy; assert `curated-routes.json` does not exist and no legacy/remote catalog fetcher/route-list asset exists (grep/CI source check).
- Localization completeness: English and Persian string-key parity; no untranslated hardcoded user-visible strings in Compose (lint/check).

### 6.2 Optional local instrumentation (never a CI gate)

- Compose UI: navigation graph (Dashboard/Resolvers/ResolverDetail/ResolverEditor/Settings/Diagnostics/Logs/About — no Profiles), onboarding, connect button states from a fake controller, resolver editor validation errors, edit/delete custom resolver reachable, language switch + RTL smoke, theme switch, content descriptions, back handling.
- Persistence: DataStore read/write, JSON atomicity simulation, real Keystore `SecretStore` encrypt/decrypt and tamper detection (AES-GCM auth failure), manifest/backup assertions.
- Service orchestration with fake `EngineFactory`/TUN: `ACTION_START/STOP/RESTART/RESTORE` sequences; null intent → restore; `ACTION_START` while running → controlled teardown then start; stop while starting cancels; `stopSelf` called once; error paths (establish null, FGS start throws, engine Fatal) update state and desired state; notification content and Disconnect `PendingIntent` immutable/explicit.
- Manifest/security assertions (can run as JVM/CI static check where possible): `AetherVpnService` non-exported + `BIND_VPN_SERVICE`; `BootReceiver` non-exported, no custom actions; permissions exactly the approved set (no `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE`, no storage/location); `allowBackup=false`; `usesCleartextTraffic=false`; `debuggable=false` on release variant.
- `BootReceiver`: with valid persisted snapshot + autoStart → enqueues start; desired=Disconnected → no start; invalid snapshot → no start + event; `ForegroundServiceStartNotAllowedException` caught.

No emulator VPN end-to-end layer exists in this design (O-12). VPN data-path verification is the physical device checklist (§7) plus L3 host fixtures.

---

## 7. Physical-device checklist (L5)

Device: one Samsung Galaxy A22, Android 13 (API 33), arm64-v8a. All items are performed on the signed debug/RC build on this phone; record evidence in the release checklist and export diagnostics when useful. Android 14–16 items are not hardware-tested and remain an explicit residual risk (`SECURITY.md` §12, `OWNER_DECISIONS.md` O-12).

| Area | Test | Required |
|---|---|---|
| Basic connection | consent appears once; Connected; VPN key icon in status bar; notification shows resolver; Disconnect from app and notification restores connectivity | Yes |
| Leak check | browser DNS leak test (or packet check on a test network) shows chosen resolver only for system-resolver DNS; verify hardcoded-resolver query bypasses (no route capture, no blackhole) and non-DNS traffic to a public resolver IP (e.g. HTTPS) works normally; confirm UI copy promises system-resolver interception only, not total leak protection | Yes |
| Routing/TUN | system DNS uses virtual DNS only; engine counters show packets at `10.111.222.3`/`fd00::3`; no resolver/fallback routes present (inspect `ip route`/VPN builder dump); virtual constants do not collide with LAN/phone addresses; `addAddress`/`addRoute` succeed | Yes |
| IPv6 toggle | `ipv6=true` dual-stack DNS works; with `ipv6=false` IPv4 DNS works, IPv6 app traffic still reaches the network (`allowFamily(AF_INET6)`), IPv6 DNS to a non-virtual server bypasses; record actual behavior | Yes |
| Client TCP/53 | force a truncated (>1472 B) UDP reply and observe client TCP/53 retry behavior to virtual DNS: no RST/ICMP, timeout as documented; record impact; verify upstream `TC=1` is passed through in M2 (internal TCP recovery is M3) | Yes |
| Protocol correctness | A/AAAA, NXDOMAIN, large answer (> 1232 and near/over 1472/1452 caps, TC pass-through in M2; TC→internal TCP in M3), DNSSEC-signed name with DO, IDN/punycode name, IPv6 bootstrap where network allows; fixtures first, public resolver only as manual smoke | Yes |
| Custom resolvers | add/edit/delete custom resolver; validation errors; DoT wrong-hostname rejected with visible error; DoH with bootstrap IP works; tokenized DoH URL stored encrypted and redacted in export | Yes |
| Network transition | Wi-Fi↔cellular switch while connected: no crash, engine recovers, `Reconnecting` only if network lost, queries resume; airplane mode on/off; captive portal Wi-Fi | Yes |
| Lifecycle | stop while Starting; repeated connect taps; swipe app from recents while VPN on; revoke VPN from system settings (UI converges + explains Revoked); another VPN starts (Revoked) | Yes |
| Boot/restore | reboot with autoStart + desired Connected starts the **same** resolver (not defaults); boot with desired Disconnected starts nothing; app killed → reconnect banner | Yes |
| Private DNS | system Private DNS Off / Automatic / strict hostname: test per mode on Wi-Fi and cellular; observe whether DNS reaches the engine (counters), whether Automatic attempts TCP/853 to virtual DNS and causes delay/failure/fallback, whether strict bypasses/fails; verify warning in Diagnostics, no crash; record results and update guidance/support claims | Yes |
| Always-on VPN | OS always-on + block connections guidance matches OS state; VPN down blocks traffic (OS behavior) and app says so | Yes |
| Resource/soak | 30 min browsing + repeated queries: battery not abnormal, memory stable, engine RSS ≤ 24 MB via diagnostics, cache ≤ 8 MiB | Yes |
| Diagnostics | stats show real-query RTT; logs show event codes only (no qnames by default); verbose mode warns and logs qnames locally only; export via SAF includes no secrets; ring caps at 1000 | Yes |
| Accessibility/RTL | TalkBack labels on icon buttons, large font, Persian RTL layout, dark/light theme | Yes |
| Upgrade | install new signed release over previous; data preserved; VPN stopped/reconciled cleanly | Yes at release |

Record each release's device results in the release checklist/notes. The in-app Diagnostics export is the primary evidence for bugs. No milestone is accepted for VPN data-path/lifecycle on host tests alone when a physical check is listed in `ROADMAP.md`.

---

## 8. Security test matrix (mapped to invariants)

| Invariant | Test(s) | Layer |
|---|---|---|
| SI-01 protect before connect | Recording protector order assertions for UDP/TCP/DoT/DoH; protector-fail test aborts with no connection | L1/L3 |
| SI-02 no plaintext fallback | TLS failure → SERVFAIL; fixture asserts zero UDP packets to encrypted resolver | L3 |
| SI-03 TLS hostname/SNI | wrong hostname, expired cert, untrusted CA, IP-literal SAN, TLS 1.1 rejected; assert SNI equals host | L3 + device wrong-host editor test |
| SI-04 response validation | wrong ID/question/source, malformed, unsolicited, trailing garbage, compression loop | L1/L2/L3 |
| SI-05 bounded resources | fuzz targets, oversized DNS/client packets, deep compression, huge JSON, queue/in-flight/cache caps, backpressure | L1/L2/L3 |
| SI-06 no qname logging by default | capture all `on_log` events during queries; assert event codes/messages contain no qname; verbose mode test that it can be enabled/disabled and resets | L3/L4 |
| SI-07 backup disabled | manifest + `dataExtractionRules`/`fullBackupContent` assertions; backup config check | L4/CI static + device check |
| SI-08 secrets encrypted | Keystore round-trip, tamper detection, file scan proves no plaintext token in app-private files/DataStore/logs/exports (redacted default) | L3/L4 + device check |
| SI-09 local resolver content only | immutable `presets.json` validated, custom `resolvers.json` schema-validated, no remote fetch/network code in resolver repository; dependency/source scan | L1/L4/CI + code review |
| SI-10 import validated | malformed/oversized/private-IP/duplicate/unknown-field imports rejected with clear errors; no partial application | L1/L4 + device import check |
| SI-11 non-exported service | manifest assertions + on-device package dump check | L4/CI + device |
| SI-12 Connected only after ready | state-machine tests; instrumentation/device fake engine that never becomes Ready; no optimistic Connected | L4 + device |
| SI-13 release signed correctly | `apksigner verify --print-certs` vs expected fingerprint; debug signing detection fails release job | L6 |
| SI-14 no telemetry | dependency allow-list scan (no analytics/crash SDKs), idle/connected network observation shows only resolver traffic, code grep gate in CI; crash hook local ring only | CI + device/L5 |
| SI-15 guarded FGS | static manifest assertion for `specialUse` + subtype; guarded-start code review; API 33 device start path passes; API 34+ paths code-reviewed only (not hardware-tested) | L4/CI + device |
| SI-16 dependency & release integrity | `Cargo.lock`, Gradle wrapper checksum, pinned action commits, no third-party Maven mirror, dependency license review, `SHA256SUMS`/`release-manifest.json` presence; optional `cargo-deny`/verification metadata | L6/CI |
| SI-17 virtual-DNS-only routing & TUN filtering | Builder recorder asserts only virtual DNS `/32`/`/128` routes, no resolver/curated/default routes/`allowBypass`, correct `allowFamily(AF_INET6)` when `ipv6=false`; packet tests enforce destination/protocol/port and drop non-DNS; A22 route/leak checks | L1/L3/L4 + device |

Additional security tests: import deep-nesting/oversized fields, DoH oversized response body, redirect rejection, non-200 rejection, 3xx, connection reset mid-TLS, DNS response with huge counts/records, IPv6 extension-header flood, 1000+ concurrent queries admission, log string truncation, notification privacy (no token/qname; `VISIBILITY_PRIVATE`), mutable `PendingIntent` detection (lint/static test), exported component audit.

---

## 9. Build and release verification (L6, CI-only)

- `scripts/verify-native-alignment.sh`: `llvm-readelf -l` asserts `LOAD` alignment `0x4000` for the arm64 `.so`.
- Release APK: `apksigner verify --verbose --print-certs` matches `AETHERDNS_CERT_SHA256`; `zipalign -c -P 16 -v 4`; `aapt2 dump badging` versionName/versionCode match tag and formula; APK contains only the approved arm64-v8a native libraries (`libaetherdns_core.so`, `libandroidx.graphics.path.so`, `libdatastore_shared_counter.so`); no debuggable flag; manifest matches allow-list (permissions/services/receivers); `allowBackup=false`; `usesCleartextTraffic=false`.
- `SHA256SUMS` validates each release asset; `release-manifest.json` contains expected fields; checksums published with the Release. No SBOM/AAB/Play artifact is required.
- Debug APK in CI: build + lint + unit tests; artifact uploaded; no emulator install/launch smoke (O-12).
- Dependency gates: lockfiles present; wrapper checksum; pinned action commit SHAs (script or actionlint/zizmor check); no third-party Maven mirror (grep/allow-list check); optional `cargo-deny`/`cargo-audit` and Gradle verification metadata if cheap; license check for bundled dependencies/assets and attribution for any reused reference text/data.
- R8/JNI: keep rules for `NativeBridge` and serializers verified by the on-device smoke (M2+) and release install; missing keep rule fails device checklist.

---

## 10. Test environment and fixture hygiene

- Fixture servers bind to loopback ephemeral ports (`127.0.0.1:0`, `[::1]:0`); tests skip IPv6 fixture cases only if the CI runner lacks IPv6 loopback (explicit check, not silent skip).
- All test certificates are generated at test time with `rcgen` from a test-only CA; no private keys committed; fixture trust roots never reachable from production config.
- Timeouts in tests use paused time where possible; real-time integration tests use generous CI-safe bounds and are marked to avoid flakiness; any flaky test is quarantined only with a note and a fix deadline (no permanent skip without an ADR note).
- Test names stable; failure messages include counters/event codes, never full packet dumps by default (hex dumps only for small fixtures).
- No test may perform real DNS lookups by default. Manual public smoke results are recorded separately and never gate CI.

---

## 11. Test gates per milestone

| Milestone | Required tests to exit |
|---|---|
| M0 | Owner approvals/confirmations recorded (v2.2); CI skeleton green: `cargo fmt/clippy/test` on empty crates, Gradle `assembleDebug` + `lintDebug` + `testDebugUnitTest` on Compose shell, static asset placeholder validation (`presets.json` only; assert no route asset), FFI smoke (`nativeCreate` → `nativeGetStats` returns `engineVersion` → `nativeDestroy`; bad config → `INVALID_CONFIG`), secrets-absent failure test, keystore backup restore + fingerprint verification, signer verification dry-run using the real release keystore on a `v0.0.x` prerelease (never debug-signed, never v1), 16 KB alignment check, shared TUN constant contract test |
| M1 | `:core` model/validation/state-machine/error-mapping/import-export unit tests; `:app` repository/secret-logic/stats-parser/native-wrapper tests; static asset schema tests (`presets.json`; no route asset); builder contract tests (routes/DNS/`allowFamily(AF_INET6)`/no `allowBypass`); English/Persian string parity; manifest/backup static checks; device install/navigation/CRUD/import-export/language/RTL smoke on A22; no VPN tests required |
| M2 | `proto`/`tun`/`config` unit + property tests (destination/virtual-DNS checks, 1472/1452 MTU boundaries, non-UDP/client TCP drop, `ipv6=false` drops IPv6, poll/eventfd reader); FFI handle/panic tests; L3 UDP integration (happy path, failover, timeout deadline, mismatch, backpressure, shutdown, protector order, no cache, client TCP/53 no response, upstream TC passed through with no internal TCP until M3); physical A22 consent → Connect → system DNS query → disconnect, route inspection (only virtual DNS routes), virtual-constant collision check, IPv6 `ipv6=false` `allowFamily` fall-through, leak check (system DNS captured; hardcoded resolver bypasses; non-DNS to resolver IP works), Private DNS Off baseline observation, stop-while-Starting, revoke, boot/restore no-default; optional fuzz smoke `dns_query`/`tun_packet` |
| M3 | DoT/DoH/TCP fixture suites; cache/coalescing/deadline/failover tests; TLS negative tests; wrong-host device test; DoH bootstrap/redirect/non-200/oversize; config strictness tests; physical A22 UDP/DoT/DoH resolution + cache hit + wrong-host rejection; manual public smoke recorded non-gating; optional fuzz `dns_response` |
| M4 | Lifecycle tests (revoke, network change, restore, boot, stop-while-starting, process death reconciliation); diagnostic ring privacy/redaction tests; Private DNS warning/guidance tests (unit/static); 16 KB alignment CI check; physical A22 network transition (Wi-Fi↔cellular/airplane/captive portal), Private DNS Off/Automatic/strict behavior recorded (Wi-Fi + cellular), IPv6-only/NAT64 if available, client TCP/53 timeout UX recorded, boot, revoke, diagnostics export, always-on guidance, delete-all-data; Android 14–16 code review/static checks documented (not hardware-tested) |
| M5 | Full JVM/UI unit suite; English/Persian + RTL/accessibility device check; release verification suite; signed upgrade over previous version preserving data; full physical checklist complete; SI-01..SI-17 matrix green or explicitly documented residual risk; dependency/license and release-integrity checks; 30–60 min soak; **v1.0.0** release dry run + production tag |

Postponed features (ADR-017) have no milestone gates. If one is approved later, it requires a new ADR and its own test plan.

---

## 12. Open testing questions

1. `[OPEN]` Kotlin JVM coverage tool (JaCoCo vs Kover) and whether reporting is soft (recommended) or hard; decide at M1.
2. `[OPEN]` Screenshot tests for Compose (Roborazzi/Paparazzi) — useful for RTL/theme regressions but add toolchain weight; not planned for v1, decide only if device RTL checks become unreliable.
3. `[OPEN]` `hickory-proto` codec behavior is verified through our wrappers; if its API lacks limits we need, the own-codec fallback test suite is defined in `proto` fixtures (T-3).
4. `[OPEN]` Whether to add a tiny optional local instrumentation smoke later; default is no CI instrumentation and physical checklist on the A22 (O-12).
5. `[ASSUMPTION]` Termux `cargo test` works for the pure crates (no Android-specific link dependencies) on the API 33 phone; verify when Rust is installed. CI remains the authority.
