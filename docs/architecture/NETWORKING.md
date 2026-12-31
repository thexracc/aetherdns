# AetherDNS — DNS Networking Architecture (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `ARCHITECTURE.md` (domain model), `SECURITY.md` (trust), `DECISIONS.md` (ADR-005/009/010/016/017/018), `OWNER_DECISIONS.md` (O-3/O-4/O-5)
**Grounding:** Phase 0 audit §§2–4 and verified reference source (`DnsVpnService.kt:135-163, 184-257, 311-410`); Android `VpnService` platform behavior and AOSP Android 13 sources as documented in `NETWORK_ROUTING_REVIEW.md` (historical review record, kept unchanged).
**v2.2 sign-off:** Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3); `compileSdk`/`targetSdk 36` fixed with no 35 fallback; canonical MIT copyright line `Copyright (c) 2026 AetherDNS contributors`; ADR-008 signing procedure clarified. Technical baseline unchanged.
**v2.1 revision:** Routing corrected to Alternative A from `NETWORK_ROUTING_REVIEW.md`: only distinct synthetic virtual DNS addresses are routed; all resolver/fallback/curated routes are removed; IPv6 toggle, MTU/EDNS, client TCP/53, Private DNS, and TUN packet handling are made explicit. See `DECISIONS.md` ADR-018 and the change log.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Routing model and what is actually guaranteed

AetherDNS has **one** routing model: **DNS-only split-tunnel mode with virtual-DNS-only routes** (historically called `SYSTEM` in the v1.0 baseline; there is no `RoutingMode` enum or config field). Nothing in this design may be described with stronger guarantees than listed here.

### 1.1 Virtual-DNS-only split-tunnel mode

**Canonical TUN constants (shared by Kotlin and Rust, verified by contract tests; collision-tested on the A22 in M2):**

| Role | IPv4 | IPv6 (only when `ipv6=true`) |
|---|---|---|
| Local TUN address (`addAddress`) | `10.111.222.1/32` | `fd00::2/128` |
| Synthetic virtual DNS address (`addDnsServer` + the only route) | `10.111.222.3` (`/32`) | `fd00::3` (`/128`) |

The local TUN address and advertised virtual DNS address are **distinct** by design. Packages MUST use the same constants (`TUN_LOCAL_V4/V6`, `VIRTUAL_DNS_V4/V6`); they are not configurable user fields.

**TUN configuration**

- Addresses: local TUN `10.111.222.1/32`, optionally `fd00::2/128` (IPv6 enabled by the top-level `ipv6=true` default).
- Advertised DNS: **only** the synthetic virtual DNS addresses `10.111.222.3` (and `fd00::3` when `ipv6=true`). Real resolver/fallback/bootstrap addresses are **never** advertised as DNS servers.
- Routes: **only** the synthetic virtual DNS destinations: `10.111.222.3/32` and, when `ipv6=true`, `fd00::3/128`.
  - **No** routes for active resolver IPs, fallback resolver IPs, bootstrap IPs, `localResolver` addresses, or any curated list. There is no `curated-routes.json` asset in v2.1.
  - **No** default route (`0.0.0.0/0`, `::/0`).
  - `.allowBypass()` is **never** used.
- `ipv6=true` (default): dual-stack virtual DNS interception as above.
- `ipv6=false`: IPv4-only DNS interception; omit `fd00::2`, `fd00::3`, IPv6 DNS server, and IPv6 route, and call `Builder.allowFamily(AF_INET6)` so ordinary IPv6 application traffic (and IPv6 DNS to non-virtual servers) falls through to the underlying network instead of being blocked. IPv6 DNS is **not intercepted** in this mode. See §12.
- MTU 1500. No IP fragmentation or reassembly; unfragmented UDP DNS payload limits are 1472 bytes IPv4 / 1452 bytes IPv6 (§7/§11).

**Guaranteed**

- UDP/53 sent by apps to the Android system resolver (pointed at `10.111.222.3`/`fd00::3`) enters the TUN and is answered through the selected upstream while the VPN is connected and the engine is healthy, subject to the Private DNS, client TCP/53, and MTU/EDNS limitations in §7/§13/§15.
- Only traffic whose destination is one of the synthetic virtual DNS addresses enters the TUN. Ordinary application traffic to all other destinations is not routed into the TUN; it uses Android's normal split-tunnel fallback to the underlying network. For `ipv6=false`, `allowFamily(AF_INET6)` applies the same non-capture behavior to IPv6.
- AetherDNS's own upstream sockets are protected with `VpnService.protect(fd)` before `connect()`; they are independent of TUN routes and fail closed if protection fails (`PROTECT_FAILED`/SERVFAIL; no unprotected fallback).

**Not guaranteed**

- Apps with hardcoded DNS sent to public resolver IPs (for example `8.8.8.8`, `1.1.1.1`) bypass the engine unless the app happens to target the synthetic virtual DNS constant (which ordinary apps never do). No resolver IP routes and no curated list exist.
- App-embedded DoH/DoT/DoQ (browsers, some SDKs) bypass the engine.
- Android Private DNS (Automatic/Opportunistic or strict hostname) is controlled by the OS and cannot be changed by AetherDNS; it may override, bypass, or break the virtual DNS path (see §15). There is no promise of capturing OS Private DNS/DoT traffic.
- Client TCP/53 to the virtual DNS address is not served (see §13). A TCP/53 packet reaches the TUN because the route is destination-based, but is dropped as non-UDP; the client receives no failure response and times out.
- If the VPN is down/revoked/fatally failed, Android resumes underlying-network DNS unless the OS has **always-on VPN + "Block connections without VPN"** enabled. AetherDNS guides; it cannot enforce this.
- With `ipv6=false`, IPv6 DNS is not intercepted (IPv6 application traffic still falls through via `allowFamily(AF_INET6)`); IPv6-only/NAT64 networks require `ipv6=true` and A22 validation (`[OPEN]`).
- Any non-DNS traffic deliberately addressed to the synthetic virtual DNS address is captured and dropped without forwarding or error reply; the constant must not be used for real services (see §3/§10).

**UI copy** must say **"Intercepts DNS sent through Android's system resolver only"** (or equivalent), not "blocks all DNS leaks" and not "intercepts common resolvers". It must list what bypasses the app (see §16 and `ARCHITECTURE.md` §12).

**Platform basis `[VERIFIED PLATFORM]`:** Android `VpnService.Builder.addRoute` routes by destination IP prefix only (no port/protocol filtering; longest prefix wins); `VpnService.protect(int)` sends a socket's traffic directly over the underlying network outside the VPN; if no address/route/DNS server of an address family is added and `allowFamily` is not called, Android blocks all outgoing traffic of that family; `Builder.establish()` returns a non-blocking TUN fd by default unless `setBlocking(true)` is called. Exact A22/One UI behavior remains `[UNVERIFIED]` until M2/M4 device tests.

### 1.2 Why there is no full-tunnel / `STRICT` mode and no resolver-IP routes

- Default routes `0.0.0.0/0` and `::/0` would put every packet into the TUN; non-DNS traffic then needs a userspace TCP/UDP forwarding stack (tun2socks-class), which is a separate project-sized capability with large battery/performance/testing cost for one owner.
- Routing a resolver IP (for example `1.1.1.1/32`) would capture **all** protocols and ports to that IP, not only UDP/53. Without a general forwarding stack, HTTPS/QUIC/DoT and other legitimate non-DNS traffic to that IP would be blackholed. Android cannot route by port, so hardcoded-resolver capture is deliberately not attempted in v1.
- Even with forwarding, app-embedded DoH/DoT/DoQ cannot be transparently intercepted without TLS interception (which would break TLS trust), so no mode can promise "zero DNS leaks".
- The decision is recorded as a non-goal in ADR-017 and ADR-018; a full-tunnel mode or resolver-IP route capture is **not scheduled** and has no config/enum placeholder. Revisiting requires a new ADR and roadmap re-baseline (`OWNER_DECISIONS.md` O-3).

### 1.3 Guarantee summary

| Property | Virtual-DNS-only split tunnel |
|---|---|
| Default routes | No |
| Routes | Only synthetic virtual DNS `/32`/`/128` |
| Resolver/fallback/curated IP routes | **None** (removed in v2.1) |
| Non-DNS traffic to ordinary destinations (including public resolver IPs) | Outside VPN; not captured or disrupted |
| Traffic to synthetic virtual DNS addresses | Captured; UDP/53 answered, other protocols/ports dropped (documented constant) |
| System resolver captured | Yes while VPN healthy and engine running; subject to Private DNS, TCP/53, MTU limits |
| Arbitrary hardcoded UDP/53 captured | **No** (bypasses) |
| Client TCP/53 | No (no reliable failure response; timeout) |
| App-embedded DoH/DoT/DoQ | No (also Android Private DNS not controlled) |
| `ipv6=false` | IPv4-only DNS interception; `allowFamily(AF_INET6)` keeps IPv6 app traffic unblocked; IPv6 DNS not intercepted |
| VPN-down leak prevention | OS always-on + block only |
| Complexity | Low; no userspace TCP/IP stack |

---

## 2. Packet lifecycle (end to end)

| # | Step | Owner (module) | Notes |
|---|---|---|---|
| 1 | Kernel routes a packet to a synthetic virtual DNS address into the TUN | Android | Destination matches the virtual DNS `/32`/`/128` route only |
| 2 | Poll-based read of one IP packet from the non-blocking TUN fd | `aetherdns-core::tun` reader thread | 64 KiB buffer; poll fd + eventfd; one packet per read; handle `EAGAIN` |
| 3 | IP validation (version, length, protocol, destination) | `aetherdns-core::tun` | Drop malformed; destination must equal the configured virtual DNS address for an enabled family; counters |
| 4 | UDP validation (ports, length, dport 53) | `aetherdns-core::tun` | Virtual-DNS UDP/53 only; non-UDP/non-53 to the virtual DNS is dropped (no forwarding) |
| 5 | DNS header/question parse + policy checks | `aetherdns-core::proto` | QR, opcode, QDCOUNT, name limits, EDNS |
| 6 | Cache lookup | `aetherdns-core::resolver` | Key includes name/type/class/DO/CD (from M3) |
| 7 | Upstream selection + protocol | `aetherdns-core::resolver` | Primary, then ordered fallbacks; protocol from resolver config |
| 8 | Protect fd, connect/send, await response | `aetherdns-core::transport` | `protect(fd)` strictly before `connect()` |
| 9 | Response validation | `aetherdns-core::proto` + transport | ID, question, source, flags, size |
| 10 | Cache store + TTL processing | `aetherdns-core::resolver` | Positive/negative TTL rules (from M3) |
| 11 | Client shaping (ID rewrite, truncation, MTU) | `aetherdns-core::proto` + `tun` | Preserve original 5-tuple; set TC if needed |
| 12 | Build IP/UDP headers, checksums, write to TUN | `aetherdns-core::tun` writer | Serialized writes |

Every step increments a counter and has a defined failure behavior (§10). No step may panic on input. M2 implements steps 1–12 without cache/coalescing; M3 adds cache (step 6/10), coalescing, and the full reliability rules. In M2 the TUN accepts only packets addressed to the configured synthetic virtual DNS constants; ordinary application traffic must never reach this path because no other routes are installed.

---

## 3. Packet validation

### 3.1 IPv4

- Version = 4; IHL ≥ 5; header length ≤ captured length.
- Total length ≥ IHL + 8 and ≤ captured length. Extra trailing bytes are ignored only if the total length is consistent; otherwise drop.
- Protocol must be UDP (17). Non-UDP packets to the virtual DNS destination (for example TCP/53, TCP/853, ICMP) are dropped without forwarding or error reply and increment `drop_non_udp`; internal upstream TCP fallback (§6.2) is outbound only and never enters through the TUN.
- **Destination check:** destination address must equal the canonical synthetic virtual DNS IPv4 address (`10.111.222.3`). Any other destination is dropped with `drop_unexpected_destination` as defense in depth; ordinary traffic should never match a route.
- **Fragments:** if `MF=1` or `fragment offset != 0`, drop and increment `drop_ip_fragment`. DNS clients do not need IP fragmentation under the supported EDNS sizing; reassembly is out of scope. (IPv4 fragments are rare for DNS; if a client insists, it fails fast rather than causing unbounded reassembly state.)
- Source/destination addresses are copied verbatim for the reply 5-tuple.
- Incoming header checksum is not re-validated (TUN packets originate from the local kernel and are checksum-valid in practice); output checksum is always computed.
- Options: accepted by IHL arithmetic for parsing within the MTU; replies never include options. Actual maximum UDP payload for a received packet is `MTU - actual_IPv4_header_len - 8`.

### 3.2 IPv6

- Only accepted when `ipv6=true` and the destination equals the canonical synthetic virtual DNS IPv6 address (`fd00::3`). With `ipv6=false` there is no IPv6 route/DNS server; any IPv6 packet arriving unexpectedly is dropped with `drop_unexpected_destination`/`drop_ip_family_disabled`.
- Version = 6; payload length consistent with captured length.
- Walk the extension-header chain with a hard limit (≤ 8 headers): Hop-by-Hop (0), Routing (43), Fragment (44), Destination Options (60). AH (51) is rejected; ESP (50) is rejected.
- Any Fragment header → drop (`drop_ip_fragment`); no reassembly.
- UDP next header (17); non-UDP is dropped with `drop_non_udp`; source/destination copied verbatim; traffic class/flow label preserved in replies (no security meaning).
- Output UDP checksum is mandatory and always computed.
- If the packet is not IPv4/IPv6 or is truncated, drop with a counter.
- Actual maximum UDP payload is `MTU - actual_IPv6_header_chain_len - 8` (1472/1452 only for minimal headers, see §3.3/§11).

### 3.3 UDP

- UDP length ≥ 8 and ≤ IP payload length; payload = DNS message.
- Destination port must be 53 (enforced in code in addition to destination-address validation; only virtual-DNS UDP/53 is served).
- Source port 0 is invalid for a reply target; drop.
- Incoming UDP checksum: if non-zero and invalid, drop; if zero (IPv4), accept (legal). IPv6 zero checksum is invalid and dropped.
- **Unframed UDP payload limit (MTU 1500, no fragmentation):** client UDP DNS payload must fit in one unfragmented TUN packet: at most **1472 bytes** IPv4 (20-byte IPv4 header + 8-byte UDP header, no options) and **1452 bytes** IPv6 (40-byte fixed header + 8-byte UDP header, no extension headers). With IP options/extension headers the available payload is smaller according to the actual header lengths. Larger or fragmented client packets are dropped (`drop_oversize_udp` or `drop_ip_fragment`). A 4096-byte client UDP payload cannot be delivered over a 1500-byte TUN.

---

## 4. DNS request processing

### 4.1 Parse and policy

- Header must be ≥ 12 bytes; `QR=0` (query) only; opcode `0` (QUERY) only (NOTIFY/UPDATE rejected with `NOTIMP` if header is valid).
- `QDCOUNT == 1`; other counts rejected (`FORMERR`). `ANCOUNT/NSCOUNT/ARCOUNT` on a query are ignored except for OPT.
- Question name: labels ≤ 63 bytes, total ≤ 255, compression pointers allowed only backward and loop-checked (≤ 64 pointers); reject malformed with `FORMERR` if the header/question boundary is safe, else drop.
- `TC` on a query is ignored; `RD` is set to 1 upstream regardless (AetherDNS is a forwarder); `CD` is preserved; `AD` is cleared upstream and not trusted.
- Additional records: only a single OPT is accepted. TSIG/TKEY/SIG(0) are rejected (`NOTIMP`) rather than forwarded (out of scope; avoids key material handling). Unknown additional records are stripped.
- EDNS: version must be 0; if version > 0, return `BADVERS` with an OPT. Client UDP payload size is clamped to `[512, family_max]` where `family_max` is 1472 for IPv4 and 1452 for IPv6 (the only values that can be written unfragmented at MTU 1500; see §7/§11). Advertised sizes above the family maximum (including 4096) are accepted in the request but effective cap is `family_max`. DO bit is preserved. ECS options from the client are stripped (privacy); AetherDNS does not send ECS.
- Names are lowercased for cache keys, but the original question case is preserved in the upstream query and response (0x20 encoding is not relied upon, but preserving case avoids breaking picky servers).

### 4.2 Upstream query construction

- New random 16-bit ID from a CSPRNG per upstream request (`rand` `OsRng`/`getrandom`).
- Question copied verbatim (name, type, class).
- Flags: `RD=1`, `CD` preserved, `AD=0`, `TC=0`, `AA=0`, `RA=0`, `Z=0`.
- EDNS: one OPT, UDP payload size **1232** (DNS Flag Day 2020), version 0, DO preserved; no ECS, no cookies (postponed, ADR-017).
- No additional sections; no TSIG.
- The upstream query is built from validated fields only — never by patching the client's raw buffer — to prevent smuggling.

### 4.3 Response acceptance

A response is accepted only if **all** hold:

1. It arrived on the protected socket connected to the intended upstream (kernel source filtering), or the TLS/HTTP2 stream is the intended one.
2. `QR=1`; opcode matches; `ID` matches the per-upstream ID.
3. Question count = 1 and question name/type/class match the outstanding query (case-insensitive name).
4. Message parses within limits; no compression loops; no trailing garbage beyond the message length.
5. `TC` handling per §7.2/§6.2.
6. RCODE is one of the accepted set (NOERROR, FORMERR, SERVFAIL, NXDOMAIN, NOTIMP, REFUSED); others are passed but not cached.

Unsolicited, mismatched, or malformed responses are dropped and counted; they never reach the client and never enter the cache.

---

## 5. Resolver selection

- The engine config has one `primary` resolver and 0..4 `fallbacks`, tried in deterministic configured order.
- Selection happens **before** a query starts, never mid-query. There is no auto-selection, EWMA scoring, background health probing, or circuit breaker.
- On transport failure for an attempt (connect/TLS/timeout), the next resolver in order is tried within the per-query deadline (§9/§10). Failover order is logged as an event code (no query names).
- Encrypted resolvers fail closed: a DoT/DoH failure never silently downgrades that resolver to plaintext. If the owner explicitly configured a UDP fallback, its plaintext nature is shown in the UI.
- Resolver/fallback/bootstrap addresses are **not** TUN routes in v2.1; they are used only by protected upstream sockets. Changing the active resolver/fallbacks still restarts the service/engine because engine config is immutable after start (no `nativeUpdateConfig`); changing `ipv6` also changes the TUN routes/DNS servers and necessarily rebuilds the TUN.
- A successful query records latency samples per resolver for Diagnostics (p50 of the last 10 samples). There are no background probe queries; idle/resumed network is exercised by real client queries.

---

## 6. Upstream transports

### 6.1 Plain UDP (`PLAIN_UDP`)

- One **connected** `UDP socket` per upstream per pool slot (pool 2). Connected sockets make the kernel filter responses by source and simplify spoofing defense.
- `protect(fd)` before `connect()`; random ephemeral source port chosen by the OS; per-socket in-flight map keyed by upstream ID.
- Send once, wait 2.5 s (per-attempt timeout); on timeout/ICMP error, try the next resolver (no blind retransmit to the same server; retransmission is the client's job).
- Receive buffer 4096 bytes. Datagrams longer than 4096 are truncated by the kernel; upstream EDNS 1232 avoids this in practice. Upstream responses are shaped to the client/family MTU limit (§7.2) before any TUN write.
- Socket is recycled after 60 s idle or on network change; never shared across network changes.

### 6.2 TCP (internal fallback)

- Used internally when a `PLAIN_UDP` response has `TC=1` (or for a resolver explicitly configured for TCP, currently not exposed in the UI/enum; internal only).
- 2-byte length prefix framing (RFC 1035 §4.2.2); one query per connection (pool 1); connect timeout 3 s, query timeout 2.5 s, idle close 30 s; same 6 s total deadline.
- `protect(fd)` before `connect()`.
- If the fallback fails/times out, the truncated UDP response is passed to the client (no hang beyond deadline).

### 6.3 DNS over TLS (`DOT`)

- TCP/853, 2-byte length framing, pipelining allowed (max 32 in-flight per connection; responses matched by ID + question).
- rustls 0.23, TLS 1.2 minimum (TLS 1.3 preferred), **SNI = configured host**, **hostname verification against the configured host**, chain to bundled roots (`SECURITY.md` §3). No ALPN requirement (DoT ALPN is not standardized; do not send one by default).
- Connect only to configured `addresses` (bootstrap IPs); never system-resolve the hostname while the VPN is active.
- Connection pool: 1 connection per resolver, reconnects with jittered exponential backoff (0.5 s, 1 s, 2 s, 4 s, capped 30 s). Session resumption enabled; 0-RTT disabled.
- Idle timeout 30 s; half-closed connections are discarded; a failed write closes the connection and fails in-flight queries with `UPSTREAM_TLS`.
- Certificate/handshake failure is terminal for that attempt/resolver (no plaintext fallback, `SI-02`/`SI-03`).

### 6.4 DNS over HTTPS (`DOH`)

- HTTPS/443 (or configured port), HTTP/2 only (ALPN `h2`); POST `application/dns-message` to the configured path; `Accept: application/dns-message`.
- rustls with the same trust/hostname rules as DoT. SNI/Host = configured host; connect to a configured **bootstrap IP** (`addresses`), not the system resolver.
- No redirects: a 3xx response is an error (`UPSTREAM_TLS`/`UPSTREAM_UNAVAILABLE`), preventing downgrade/SSRF chains. Non-200 is an error. Response body limited to 65535 bytes.
- One HTTP/2 connection per origin, multiplexed; idle timeout 60 s; reconnect with jittered backoff.
- GET is not implemented (POST only, ADR-010/017).
- If a DoH host has multiple configured addresses, try them with happy-eyeballs (§12.4) but always protect before connect.
- HTTP/1.1-only DoH servers are unsupported (documented limitation).

### 6.5 DNS over QUIC (`DOQ`) — not included

DoQ, DoH/3, and DoH GET are removed from scope (ADR-010/017), with no `DOQ` enum value, config placeholder, or QUIC dependency. Revisit only if a resolver the owner needs is unreachable otherwise; requires a new ADR (`DECISIONS.md` §1.4).

### 6.6 Transport interfaces

Transports implement a minimal async query interface and a network-change hook (no health probes):

```rust
trait UpstreamTransport: Send + Sync {
    fn protocol(&self) -> DnsProtocol;
    async fn query(&self, msg: &[u8], deadline: Instant) -> Result<Vec<u8>, TransportError>;
    fn on_network_change(&self);
}
```

`ProtectedSocketFactory` is injected at construction and is the **only** way transports create sockets:

```rust
trait ProtectedSocketFactory: Send + Sync {
    fn protect(&self, fd: RawFd) -> bool;      // synchronous, before connect
    fn udp_socket(&self, domain: Domain) -> Result<UdpSocket, TransportError>;
    fn tcp_socket(&self, domain: Domain) -> Result<TcpSocket, TransportError>;
}
```

Kotlin implements `protect(fd)` via `VpnService.protect(int)`. If `protect` returns false, socket creation fails; no fallback to an unprotected socket is permitted (`SI-01`).

---

## 7. Response shaping

### 7.1 ID and flags

- Rewrite ID to the client's original ID.
- Preserve RCODE, AA, TC, RD, RA, AD as received; clear unused Z bits.
- Keep the question section unchanged; the response question must match the client's case.

### 7.2 Size and truncation

- **Family payload caps (MTU 1500, no IP fragmentation):** `family_max = 1472` bytes of UDP payload for IPv4 replies (20 IP + 8 UDP) and `1452` bytes for IPv6 replies (40 + 8). Responses are built without IP options or IPv6 extension headers.
- Client effective limit = `min(client EDNS advertised payload or 512, family_max)`. Requests advertising 4096 are capped at 1472/1452 for the response; a client that did not send OPT is limited to 512.
- If the response wire length ≤ limit, send as-is.
- If larger, truncate at an RR boundary (never mid-RR) and set `TC=1`; preserve the question and as many complete RRs as fit. If even the header+question does not fit, send a minimal TC response. The OPT record (if the client sent OPT) counts toward the limit and may be omitted only if it cannot fit; record the decision in fixtures. Never exceed `family_max` or the client limit.
- The engine never sends an IP-fragmented response. A truncated response tells a capable client to retry over TCP — which is not served on the client side (§13); the mitigation is resolving upstream UDP truncation internally (§6.2) before replying.
- Upstream `TC=1` from UDP is resolved internally via TCP to the same resolver when possible; if that fails, the TC response is passed to the client and counted (`truncated_client`). Upstream TCP/DoT/DoH can deliver large responses, but client shaping still caps the TUN reply at the family/client limit and may truncate with `TC=1`.

### 7.3 EDNS in responses

- If the client sent OPT, include one OPT with the client's UDP size (clamped) and DO as appropriate; strip ECS and unknown options from upstream (privacy and predictability).
- If the client did not send OPT, the response has no OPT and is limited to 512 bytes.

---

## 8. Cache design

- **Scope:** in-memory, per engine instance, cleared on stop and network change. Not persisted (avoids stale data and privacy at rest).
- **Key:** `(lowercase qname, qtype, qclass, DO, CD)`; ECS is never used.
- **Value:** full wire response without the ID, plus `inserted_at`, `expires_at`, `min_ttl`, `rcode`, `size`.
- **TTL:** expiry = now + min TTL across answer/authority records (for NOERROR), with a floor of 0 and a cap of 24 h. TTLs are decremented when served. TTL 0 responses are not cached.
- **Negative caching:** NXDOMAIN and NODATA cached using the SOA `MINIMUM` and SOA TTL (RFC 2308), capped at 1 h; without SOA, not cached.
- **Never cached:** `TC=1`, `SERVFAIL`, `REFUSED`, `FORMERR`, `NOTIMP`, truncated/oversized, responses without a matching question, and any response that failed validation.
- **Capacity:** 8192 entries or 8 MiB, whichever first; LRU eviction using **`lru` 0.19.3** (fixed; ADR-005). Oversized cache values are rejected.
- **Concurrency:** a small sharded `Mutex` (4 shards) around the LRU; short critical sections, never held across `.await`. A miss for the same key joins an in-flight query (coalescing) rather than duplicating upstream traffic. If the leader fails, followers receive the leader's error; no automatic re-election (the client retries).
- **Resolver-agnostic:** entries are keyed by DNS question/flags only; answers cached while one resolver was active may be served after the active resolver changes until TTL/stop/network change. The UI shows the active resolver.
- **Stale serving:** disabled; not scheduled (ADR-017).

---

## 9. Concurrency, backpressure, and resource limits

All limits are **fixed constants in code** (not config fields). A breach is handled per the last column; nothing grows unbounded.

| Limit | Value | Behavior on breach |
|---|---|---|
| TUN MTU | 1500 B | fixed; never emit fragmented or > MTU packets |
| TUN read buffer | 65,535 B | one packet per read; poll non-blocking fd + eventfd |
| Max client UDP DNS payload (unfragmented, minimal headers) | 1472 B IPv4 / 1452 B IPv6 | drop `drop_oversize_udp`; actual max reduced by IP options/extension headers |
| Max client reply UDP DNS payload | 1472 B IPv4 / 1452 B IPv6 (also ≤ client EDNS/512) | truncate with `TC=1`; never exceed MTU |
| TUN→engine queue | 2048 packets | drop new packet + `drop_backpressure` |
| Engine→TUN writer queue | 2048 packets | drop response (client retries) + counter |
| Global in-flight upstream queries | 1024 | synthesize SERVFAIL + `resource_exhausted` |
| In-flight per upstream | 256 | queue locally; deadline still applies |
| UDP pool per upstream | 2 sockets | reuse/LRU |
| DoT in-flight per connection | 32 | pipeline or queue |
| DoH streams per connection | 100 (HTTP/2 default-adjusted) | queue |
| Cache entries / bytes | 8192 / 8 MiB | LRU evict |
| Upstream UDP receive buffer | 4096 B | longer datagrams truncated by kernel; EDNS 1232 avoids in practice |
| Upstream TCP/DoT/DoH DNS message | 65535 B | reject + counter |
| Upstream EDNS advertised size | 1232 B | fixed |
| Query deadline (total) | 6 s | SERVFAIL to client |
| Per-attempt timeout | 2.5 s | next resolver |
| Max question name | 255 B | FORMERR |
| Max compression pointers | 64 / no forward pointers | FORMERR |
| Max extension headers | 8 | drop |

No per-query OS thread is created. Queries are async tasks on a per-engine Tokio runtime (2 worker threads); blocking TUN I/O has its own reader/writer threads. Cancellation: when the client's deadline expires, the task is cancelled and the upstream ID is released; late responses are dropped.

---

## 10. Failure behavior matrix

| Condition | Detection | Behavior to client | Cache | Metric |
|---|---|---|---|---|
| Malformed IP/UDP | length/version/checksum checks | drop | — | `drop_ip_malformed` |
| Unexpected destination/family | dest != enabled virtual DNS constant | drop | — | `drop_unexpected_destination` / `drop_ip_family_disabled` |
| IP fragment | MF/offset or v6 fragment header | drop | — | `drop_ip_fragment` |
| Non-UDP to virtual DNS (including client TCP/53 or TCP/853) | protocol != 17 | drop; no forwarding, no TCP RST/ICMP failure response; client times out | — | `drop_non_udp` |
| Non-53 UDP to virtual DNS | dport != 53 | drop | — | `drop_non_dns` |
| DNS header < 12 B | parse | drop | — | `drop_dns_short` |
| QR=1 from client | parse | drop | — | `drop_dns_response` |
| Opcode != QUERY | parse | NOTIMP (if safe) | — | `drop_opcode` |
| QDCOUNT != 1 | parse | FORMERR | — | `drop_qdcount` |
| Malformed question/name | parse | FORMERR | — | `drop_dns_malformed` |
| EDNS version > 0 | parse | BADVERS + OPT | — | `drop_edns_version` |
| TSIG/TKEY/SIG(0) | parse | NOTIMP | — | `drop_tsig` |
| Client UDP message > family MTU-derived max (1472 v4 / 1452 v6 minimal headers) | parse | drop | — | `drop_oversize_udp` |
| No active resolver | policy | SERVFAIL (RA=1) | — | `no_upstream` |
| Protect failed | callback | SERVFAIL | — | `protect_failed` |
| Upstream connect/TLS error | transport | try next; final SERVFAIL | — | `upstream_connect_error` / `upstream_tls_error` |
| Upstream timeout | deadline | try next; final SERVFAIL | — | `upstream_timeout` |
| Upstream SERVFAIL/REFUSED | response | try next; final that RCODE or SERVFAIL | no | `upstream_rcode` |
| Upstream FORMERR | response | try next | no | `upstream_formerr` |
| NXDOMAIN/NODATA | response | return; cache negative (if SOA) | yes | `resolved_negative` |
| Response ID/question mismatch | validation | drop response; continue waiting until deadline | — | `upstream_mismatch` |
| Response malformed | validation | drop response; continue | — | `upstream_malformed` |
| TC from UDP upstream | validation | retry over internal TCP; else pass TC | no | `truncated_upstream` |
| Response > client/family limit (min(EDNS/512, 1472 v4 / 1452 v6)) | shaping | truncate at RR boundary + TC=1; never > MTU | no | `truncated_client` |
| Client retries truncated response over TCP/53 to virtual DNS | packet arrives on TUN as TCP | drop (`drop_non_udp`), no RST/ICMP; client test/measure in M2/M3 | — | `client_tcp_unsupported` (counter/help) |
| Queue/in-flight limit | admission | SERVFAIL | — | `resource_exhausted` |
| Client deadline | timer | task cancelled; no reply (client times out) | — | `client_deadline` |
| Network change | Android callback | flush pools, retry on new network epoch | flushed | `network_changed` |
| Engine fatal | internal | signal Fatal → Kotlin stops VPN (visible failure) | cleared | `engine_fatal` |

Rules:

- Never synthesize a NOERROR/NXDOMAIN when the real answer is unknown; only SERVFAIL.
- Cache is resolver-agnostic keyed exactly by the question/flags (§8); the UI shows which resolver is active.
- Fail closed: a DoT/DoH resolver failure must not silently use plaintext. If `protect(fd)` fails, no unprotected fallback is attempted.
- Non-DNS packets addressed to the synthetic virtual DNS constants are dropped without forwarding or error reply; ordinary traffic to real resolver IPs never enters the TUN because no resolver/curated routes exist.

---

## 11. DNS message limits

| Field | Limit | Enforcement |
|---|---|---|
| Client UDP DNS payload (input, one unfragmented TUN packet) | ≤ 1472 B IPv4 / ≤ 1452 B IPv6 with minimal headers (less with options/extension headers); 512 typical without EDNS | drop `drop_oversize_udp`; no 4096-byte client UDP path exists at MTU 1500 |
| Client UDP DNS payload (reply) | ≤ min(client EDNS or 512, 1472 IPv4 / 1452 IPv6) | truncate at RR boundary + `TC=1`; never fragmented |
| Upstream UDP advertised size | 1232 | fixed |
| Upstream UDP receive buffer | 4096 | larger datagram truncated/rejected per validation |
| TCP/DoT/DoH DNS message (upstream or internal TCP fallback) | 65535 | length prefix; reject larger |
| Client UDP EDNS advertised value accepted | 512..65535 clamped to 512..family_max (1472/1452) | response shape clamps; does not imply 4096 support |
| Name length | 255 octets | reject |
| Label length | 63 octets | reject |
| Compression pointers | backward only, max 64 | reject |
| QDCOUNT | 1 | FORMERR |
| OPT records | 1 | FORMERR/drop |
| Answers/authority/additional (response) | bounded by message size and parse limits | reject pathological counts |
| Cache value | 65535 B | reject larger |

Parsing uses a single pass with explicit bounds; no recursion on attacker-controlled depth.

---

## 12. IPv4 and IPv6

### 12.1 TUN configurations and `ipv6` semantics

**Dual-stack (`ipv6=true`, default):**

- Local TUN addresses: `10.111.222.1/32` and `fd00::2/128`.
- Advertised DNS servers: virtual `10.111.222.3` and `fd00::3`.
- Routes: only `10.111.222.3/32` and `fd00::3/128`.
- Engine accepts IPv4 and IPv6 UDP/53 packets addressed to the respective virtual DNS constants; replies use the same address family.
- Non-DNS IPv6 traffic to every other destination falls outside the VPN through Android's split-tunnel routing; AetherDNS provides no traffic protection/forwarding and makes no claim that IPv6 application traffic is protected by DNS interception.

**IPv4-only DNS interception (`ipv6=false`):**

- Local TUN address: `10.111.222.1/32` only. Advertised DNS server: `10.111.222.3` only. Route: `10.111.222.3/32` only.
- **MUST call `Builder.allowFamily(AF_INET6)`** so IPv6 traffic of the device/apps is not blocked by Android's unreachable-family default; ordinary IPv6 application traffic and IPv6 DNS sent to non-virtual IPv6 servers fall through to the underlying network outside the VPN. AetherDNS does not intercept IPv6 DNS in this mode.
- Engine still answers `AAAA` queries received over the IPv4 virtual DNS path (the answer records may contain IPv6 addresses; the upstream connection can be IPv4). IPv6 **upstream** addresses are skipped/fail fast while `ipv6=false`; every configured resolver must retain at least one IPv4 address (config otherwise rejected, §18).
- No claim is made that IPv6 DNS is protected when `ipv6=false`; UI/Help must state that IPv6 DNS bypasses the VPN in this mode.

**When IPv6 is unavailable on the underlying network:**

- With `ipv6=true`, the v6 virtual DNS configuration still exists, but IPv6 upstream attempts fail fast and happy-eyeballs/fallback selects IPv4 upstream addresses; AAAA records can still be returned. No v6 DNS packet occurs if the network/apps do not use IPv6.
- On IPv6-only/NAT64 networks keep `ipv6=true`; exact A22/NAT64 behavior is `[OPEN]`/`[UNVERIFIED]` until M2/M4 tests (do not claim tested).
- With `ipv6=false` on an IPv6-only/NAT64 network, IPv6 traffic (including DNS) bypasses the VPN because of `allowFamily(AF_INET6)`; this mode is not a leak-prevention mode.

### 12.2 Client replies

- IPv4: copy src/dst and ports; swap; compute IPv4 header checksum; UDP checksum is computed (not zero); DF set; no fragmentation; total packet ≤ 1500 bytes (DNS payload ≤ 1472 with minimal headers).
- IPv6: copy addresses; preserve traffic class/flow label; compute UDP checksum with pseudo-header; payload length exact; no extension headers in replies; total packet ≤ 1500 bytes (DNS payload ≤ 1452).

### 12.3 Upstream families

- A resolver's `addresses` may contain v4 and v6 IPs. For connection-oriented transports, try addresses with happy eyeballs; for UDP, use the first usable configured address and fall back to another address/resolver on failure.
- If the network has no IPv6, v6 attempts fail fast and fall back per the same policy.
- Effective DNS interception/upstream family support is distinct from application traffic: the VPN never claims to protect or forward generic IPv6 traffic.

### 12.4 Happy eyeballs

- For DoT/DoH, connect attempts to configured bootstrap IPs (v4/v6) are staggered (250 ms) and the first successful TLS handshake wins; losing attempts are cancelled.
- DoH/DoT use the same configured host/SNI for all bootstrap IPs; certificate verification is against the host, not the IP (except IP-literal host configs, where the IP SAN is verified and no SNI is sent).

---

## 13. TCP DNS: upstream fallback vs client-side TCP/53

### 13.1 Upstream TCP fallback (included in M3)

- For a `PLAIN_UDP` resolver, if the UDP response has `TC=1`, the engine retries the same query over protected TCP/53 to that resolver (2-byte length prefix, one query per connection, pool 1, same total deadline). This is outbound-only and never arrives via the TUN.
- DoT/DoH carry their own full responses over TCP; they are not "client TCP/53".
- If the internal fallback fails or times out, the truncated UDP response is passed (or SERVFAIL if no answer) within the deadline; no client-side TCP listener is implied.

### 13.2 Client-side TCP/53 (NOT included in v1)

- The engine **does not implement a userspace TCP listener** and there is no client TCP/53 support (ADR-016/017). The virtual DNS address is routed by IP prefix, so a client TCP SYN/segment to `10.111.222.3:53` (or `fd00::3:53`) reaches the TUN; the TUN drops non-UDP packets (`drop_non_udp`) without forwarding, SYN-ACK, RST, or ICMP error. **The client receives no reliable failure response; it times out** (typically after OS TCP retry timeout). The same applies to TCP/853 DoT from Android Private DNS if it targets the virtual DNS address.
- Why it matters: any response that must be truncated with `TC=1` (because it exceeds the client/family MTU-derived limit) or a client that needs TCP for large answers will retry TCP/53 and time out. Capping at 1472/1452 makes truncation more frequent than the old impossible 4096 assumption.
- Mitigation: upstream UDP truncation is resolved internally via TCP to the same resolver (§6.2), and clients with EDNS/512..family_max receive full answers when they fit; clients still requiring TCP/53 remain unsupported.
- Residual failure must be documented in Diagnostics/Help and measured on the A22 in M2/M3 (real TXT/DNSSEC/SVCB responses, clients with 512-byte EDNS). Revisit only if the owner observes a concrete failure; adding a client TCP/53 listener requires a new ADR and a userspace TCP stack (ADR-017).
- Private DNS opportunistic/strict DoT to port 853 is also TCP and unsupported by the TUN; see §15.

---

## 14. EDNS, DNSSEC, and authenticity

### 14.1 EDNS

- Exactly one OPT upstream, payload 1232, version 0, DO preserved.
- Client ECS stripped; upstream ECS stripped before replying.
- Extended RCODEs handled (BADVERS returned for EDNS version > 0).
- Padding options are not generated; upstream padding is stripped.

### 14.2 DNSSEC

- AetherDNS is a **forwarding**, not validating, resolver: it preserves DO and passes RRSIG/NSEC/NSEC3 records; it does not set AD itself; it passes AD from a validating upstream.
- Cache keys include DO so validated and non-validated answers are not mixed.
- A user wanting validation should choose a validating resolver (e.g. Cloudflare/Quad9); stated in UI copy.
- CD is preserved; CD=1 bypasses upstream validation (as expected).
- DNSSEC validation is not scheduled (ADR-017).

### 14.3 Spoofing and poisoning defenses

- Connected UDP sockets + random 16-bit IDs from `OsRng` + random source ports + question matching + strict response validation.
- Cache only responses that match an outstanding query; never cache unsolicited data.
- DNS cookies (RFC 7873) are postponed (no demonstrated need, adds server-compat complexity).
- 0x20 encoding is not required because connected sockets and IDs already provide strong filtering; preserving case avoids breaking servers.

---

## 15. Latency, network changes, and platform settings

- **Latency:** measured from real queries only (no background probes): p50 of the last 10 samples per resolver, displayed in Diagnostics.
- **Network callbacks:** `registerDefaultNetworkCallback` provides `onAvailable`, `onLost`, `onCapabilitiesChanged`. On change:
  1. mark all pools stale; close idle sockets after in-flight completes;
  2. re-create sockets against configured IP addresses (never the system resolver);
  3. call `nativeOnNetworkChanged` (engine epoch bump); if the default network is lost, UI enters `Reconnecting`;
  4. if the engine cannot recover within **30 s**, transition to `Error` and stop the VPN rather than leave a silently leaking TUN (DNS-only mode cannot guarantee leak prevention anyway; stopping makes failure visible).
- **Private DNS interaction (`[VERIFIED PLATFORM]` for the platform mechanism, exact A22/One UI outcome `[UNVERIFIED]`):**
  - Android applies per-network Private DNS configuration to VPN networks carrying the INTERNET capability; AOSP Android 13 `DnsManager` sends the network's DNS servers plus Private DNS `tlsName`/`tlsServers` to `netd`. `VpnService` has no API to read, disable, or set Private DNS; AetherDNS never modifies system settings.
  - **Automatic/Opportunistic mode:** the platform may attempt opportunistic DoT (TCP/853) to the network-advertised DNS servers, which are our synthetic virtual DNS addresses. Those TCP/853 packets reach the TUN (destination route) and are dropped as non-UDP; depending on platform fallback behavior the system may fall back to plaintext UDP/53 (captured) or fail/delay during validation. Exact A22 behavior must be measured.
  - **Strict hostname mode:** the platform requires validated DoT to the user-configured Private DNS server and does not fall back to plaintext. That traffic is not the virtual DNS path; depending on routing/reachability it may fail to resolve/validate or bypass AetherDNS's selected upstream over the underlying network; AetherDNS does not intercept it. Do not claim system DNS is captured through AetherDNS's upstream in strict mode without A22 evidence.
  - **User guidance:** for AetherDNS to handle system DNS, set Android Private DNS to **Off** (or use a tested Automatic behavior); strict Private DNS is treated as unsupported/incompatible with the system-DNS guarantee unless M2/M4 A22 tests establish a specific supported mode. A best-effort `Settings.Global` read may be restricted on OEM builds; the warning is advisory, not a security control.
  - **Never promised:** interception of Android Private DNS/DoT or app-embedded DoT/DoH clients; the VPN advertises only plain DNS servers and offers no DoT/DoH server endpoint.
- **Always-on VPN:** UI links to system VPN settings and explains that only OS always-on + "Block connections without VPN" prevents traffic when the VPN is down; the app never claims to enforce it.

---

## 16. Leak analysis (precise)

| Scenario | Virtual-DNS-only split tunnel |
|---|---|
| App uses system resolver (`getaddrinfo`) with Private DNS Off and engine healthy | Captured via virtual DNS address |
| App hardcodes `8.8.8.8`/`1.1.1.1` or any public resolver IP | **Bypasses** (no resolver IP routes; ordinary traffic outside VPN) |
| App sends HTTPS/QUIC/DoT to `1.1.1.1`/`8.8.8.8` | Outside VPN, unaffected (not captured, not blackholed) |
| App deliberately connects (non-DNS) to synthetic virtual DNS constant | Captured and dropped (unexpected destination; timeout); reserved constant |
| Browser/embedded DoH to 443 | **Bypasses** (indistinguishable from HTTPS) |
| App DoT to 853 | **Bypasses** |
| App DoQ to 853/UDP | **Bypasses** |
| Android Private DNS Automatic/Opportunistic | Platform-dependent; may opportunistic-DoT to virtual DNS (TCP/853 dropped), fallback/fail/delay or bypass; measure on A22 |
| Android Private DNS strict hostname | **Unsupported/incompatible** for AetherDNS system-DNS guarantee; may bypass or fail; not intercepted |
| `ipv6=false` and app/system uses IPv6 DNS to a non-virtual server | **Bypasses** (non-DNS IPv6 traffic also falls through via `allowFamily(AF_INET6)`) |
| VPN connected, engine healthy, no Private DNS interference | No system-resolver leak (UDP path; subject to TCP/53/MTU limitations) |
| Client retries truncated answer via TCP/53 to virtual DNS | Dropped; no RST/ICMP; client times out (documented limitation) |
| VPN stopped/revoked/fatal | Underlying-network DNS resumes |
| VPN up, engine fatal | App stops VPN (visible), no silent proxy failure |
| OS always-on + block enabled | No traffic without VPN (OS-enforced) |

**Conclusion:** AetherDNS is a DNS changer with bounded capture of the system resolver only, not a leak-proof firewall. No mode can guarantee absence of hardcoded/encrypted-DNS bypass without TLS interception, and Private DNS remains an OS-controlled interaction. The app must present these limits honestly; no "zero leaks" or "common resolvers" claim is permitted.

---

## 17. Observability

- Counters: packets read/written/dropped by reason, queries, cache hits/misses, coalesced, upstream attempts, timeouts, RCODE histogram, TLS failures, protect failures, queue depths, pool sizes.
- Histograms: end-to-end latency, upstream latency, cache serve latency. Exposed as a stats JSON snapshot (≤ 16 KiB) polled at 1 Hz only while a screen is visible.
- Events: connect/disconnect, resolver switch, network change, revocation, engine fatal, config rejected. No query names, no client IPs beyond TUN constants.
- Verbose qname logging (explicit toggle, off by default, warns, resets on restart): qnames to the local in-memory ring only; never persisted or uploaded.

---

## 18. Engine configuration schema (v1)

```json
{
  "schema": 1,
  "ipv6": true,
  "primary": {
    "id": "cloudflare-doh",
    "protocol": "DOH",
    "host": "cloudflare-dns.com",
    "port": 443,
    "dohPath": "/dns-query",
    "addresses": ["1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"]
  },
  "fallbacks": []
}
```

- `schema` must be `1`; `ipv6` defaults to `true` if omitted. The schema is unchanged in v2.1; `ipv6=false` now has explicit `allowFamily(AF_INET6)` Kotlin semantics and engine validation requiring at least one IPv4 address per resolver.
- `primary` is required; `fallbacks` is optional (default `[]`, 0..4 entries).
- Resolver fields: `id` (required), `protocol` (`PLAIN_UDP`/`DOT`/`DOH`, required), `host` (required for `DOT`/`DOH`; absent for `PLAIN_UDP`), `port` (optional; defaults 53/853/443), `dohPath` (`DOH` only, starts `/`, no fragment, ≤ 2048; may carry a secret token in memory only), `addresses` (1..8 IPs: upstream IPs for `PLAIN_UDP`; bootstrap/connect IPs for `DOT`/`DOH`; if `host` is an IP literal the address may default to it), `localResolver` (optional bool, default `false`; permits RFC1918/ULA addresses for **protected upstream connections only** with a UI warning; never creates routes or DNS server entries).
- **`ipv6=false` validation:** every configured resolver (primary and fallbacks) must have at least one IPv4 address in `addresses`; IPv6 addresses are ignored/fail fast while disabled. Config with only IPv6 addresses is rejected (`INVALID_CONFIG`) when `ipv6=false`.
- No `profile`, `routingMode`, `autoSelect`, `limits`, `trust`, `pins`, `dohMethod`, `ipv4`/`ipv6` address lists, `tags`, `curatedRoutes`, or `spkiPins` fields exist. Unknown fields are rejected (fail closed) so a typo cannot silently change behavior.
- Limits are fixed constants (`NETWORKING.md` §9). Exact serde representation is in `RUST_CORE.md` §6.1. TUN constants (`10.111.222.1`, `10.111.222.3`, `fd00::2`, `fd00::3`) are fixed compile-time constants, not config fields.

---

## 19. Open networking questions

1. **`[OPEN]`** `hickory-proto` wrapper vs a minimal own DNS codec for the accepted subset — validate with an M2 spike and property tests (T-3).
2. **`[OPEN]`** DoH HTTP/2 compatibility: if a resolver the owner needs is HTTP/1.1-only, evaluate a minimal HTTP/1.1 POST client rather than pulling a general HTTP stack (M3).
3. **`[OPEN]`** Initial bundled `presets.json` entries — owner-reviewed static preset list only (M1, T-4). There is no curated route list asset in v2.1.
4. **`[OPEN]`** Exact internal TCP fallback timeout details (connect/idle) — defaults above, revisit only if fixtures show issues (M3, T-5).
5. **`[OPEN]`** Private DNS interaction varies by OEM/Android version; Automatic/strict behavior is unverified on the A22 and the warning is best-effort. M2/M4 must measure Off/Automatic/strict, record whether resolution reaches the engine or bypasses/fails, and update guidance before claiming support.
6. **`[OPEN]`** Virtual DNS constant safety on the A22: verify `10.111.222.1`/`10.111.222.3` and `fd00::2`/`fd00::3` do not collide with LAN/phone addresses or fail `addAddress`; confirm DNS packets reach the TUN via counters; adjust constants (and all docs/contracts) only if testing shows a conflict.
7. **`[OPEN]`** IPv6 toggle behavior on the A22: verify `ipv6=false` with `allowFamily(AF_INET6)` keeps ordinary IPv6 traffic working while IPv6 DNS bypasses; verify dual-stack and IPv6-only/NAT64 behavior where available.
8. **`[OPEN]`** Client TCP/53 retry frequency and failure rate with real 512-byte-EDNS TXT/DNSSEC/SVCB responses under the 1472/1452 cap; record whether the documented timeout limitation is acceptable.
9. **`[ASSUMPTION]`** Connected UDP sockets plus random IDs/source ports/question validation are sufficient against off-path spoofing for the personal threat model; DNS cookies are deferred.
10. **`[ASSUMPTION]`** Android 13 on the Galaxy A22 supports `VpnService.protect`, `allowFamily`, `registerDefaultNetworkCallback`, `VpnService.prepare`, and `POST_NOTIFICATIONS`; validated on device in M2/M4.
