# AetherDNS — Architecture Decisions and Open Items (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Role:** Architecture decision records (ADRs), decision classification, technical open items, and amendment protocol. Owner decisions O-1..O-13 are maintained canonically in `OWNER_DECISIONS.md`; this file summarizes them and must agree with it. If another document conflicts with an ADR or owner decision, this file / `OWNER_DECISIONS.md` win and the conflict is fixed in all referencing documents.
**Inputs:** `AetherDNS-Phase0-Audit-Report.md`; reference repo `dnschanger-mobile` @ `74d7aa1` (read-only, not modified); registry checks on 2026-12-31; `NETWORK_ROUTING_REVIEW.md` (historical review record, unchanged).
**v2.2 sign-off:** The owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3). Documentation clarifications: O-7 compile/target 36 is fixed with no silent 35 fallback (ADR-007); O-6 MIT copyright line is `Copyright (c) 2026 AetherDNS contributors` with no reference content reuse; ADR-008 signing procedure now specifies PKCS12 single-password semantics, M0 backup/restore verification, protected `release` environment, canonical fingerprint normalization, and key/backup/CI ordering. T-1 toolchains are pinned for M0. The v2.1 technical baseline is unchanged.
**v2.1 revision:** ADR-018 records the routing correction from `NETWORK_ROUTING_REVIEW.md` and supersedes the resolver/curated-route part of ADR-001: routes are synthetic virtual DNS destinations only; resolver/fallback/curated routes and `curated-routes.json` are removed; IPv6 `allowFamily`, MTU-derived EDNS caps, client TCP/53 vs upstream TCP fallback, Private DNS, and TUN poll/flags are clarified. ADR-006/009/013/016 carry dated clarifications. No unrelated owner decision changed.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 0. Status legend and revision note

| Status | Meaning |
|---|---|
| **Accepted (baseline approved 2026-12-31)** | Follow unless superseded by a new ADR. |
| **Approved / confirmed** | Owner sign-off recorded in `OWNER_DECISIONS.md` §3 on 2026-12-31. |
| **Open** | Unresolved; listed in §3 with the milestone that needs it. |

**v2.0 personal-use revision (2026-12-31):** re-scoped from an international/commercial multi-user product to one owner, one Galaxy A22 (Android 13, arm64), phone-only Termux development, GitHub Actions builds, English + Persian, no telemetry/accounts/cloud, local owner-controlled resolvers, no public remote catalog, independent implementation. ADR-001..ADR-016 were revised in place; ADR-017 records explicit non-goals. Removed features are **not** reserved in enums/config/schema. An ADR changes only via a superseding ADR or a dated clarification in its change log; silent edits are prohibited.

ADR index:

| ADR | Topic | Status | Classification (§1) |
|---|---|---|---|
| 001 | DNS-only split-tunnel mode; no `STRICT` full-tunnel mode | Accepted; O-3 confirmed; routing portion superseded by ADR-018 | Essential |
| 002 | Rust data plane + Kotlin platform; 3-crate workspace | Accepted | Essential |
| 003 | C ABI + thin JNI shim; no UniFFI | Accepted | Essential |
| 004 | Per-engine Tokio runtime, TUN threads, bounded shutdown, validated restore | Accepted | Essential |
| 005 | In-memory cache + request coalescing; `lru` | Accepted | Essential |
| 006 | Local owner-controlled resolvers and static presets; no remote/signed catalog | Accepted; O-5 confirmed | Essential |
| 007 | `minSdk 33`, `compileSdk`/`targetSdk 36` | Accepted; O-7 confirmed; no SDK-35 fallback | Essential |
| 008 | Application ID `app.aetherdns` + new release keystore | Accepted; O-1 approved; signing procedure clarified in v2.2 | Essential |
| 009 | Dual-stack IPv4/IPv6 with `ipv6` toggle | Accepted | Essential |
| 010 | Protocols `PLAIN_UDP`, `DOT`, `DOH` (POST only); build order UDP → DoT → DoH | Accepted; O-4 confirmed | Essential |
| 011 | TLS: rustls + bundled roots + strict hostname verification, fail-closed | Accepted | Essential |
| 012 | Two Gradle modules (`:app`, `:core`) + manual `AppContainer` DI | Accepted | Essential |
| 013 | App-private storage, atomic JSON, Keystore-encrypted secrets, backup disabled | Accepted | Essential |
| 014 | Foreground service `specialUse` + `vpn` subtype, guarded notification | Accepted | Essential |
| 015 | Phone-first Termux + GitHub Actions build/release, arm64 only | Accepted | Essential |
| 016 | No client-side TCP/53 listener; internal TCP fallback for upstream `TC=1` | Accepted | No-listener: Postponed/limitation; internal fallback: Useful optional (included) |
| 017 | Personal-use scope and explicit non-goals | Accepted | See §1 |
| 018 | Virtual-DNS-only routes (Alternative A); explicit IPv6/MTU/TCP/Private DNS/TUN semantics | Accepted; O-3 confirmed | Essential |

---

## 1. Decision classification (Essential / Useful optional / Unnecessary / Postponed)

Every architectural decision and previously proposed feature is classified against the personal-use scope: one owner, one phone, minimal maintenance, no commercial distribution.

### 1.1 Essential (must exist in the working app)

| Item | Why essential | Where |
|---|---|---|
| DNS-only split-tunnel routing with honest leak limitations | Only routing model; avoids a userspace TCP/IP stack while giving useful DNS capture | ADR-001, `NETWORKING.md` §1 |
| Rust data plane + Kotlin platform split | Memory-safe, testable protocol/TLS/packet core; official Android APIs stay in Kotlin | ADR-002 |
| C ABI + thin JNI shim | Smallest safe boundary; host-testable core; no UniFFI/JNA toolchain risk | ADR-003 |
| Per-engine Tokio runtime, dedicated TUN reader/writer threads, deterministic stop ≤ 2 s, no callbacks after destroy | Correct VPN lifecycle and fd ownership | ADR-004 |
| `protect(fd)` before every `connect()` | Prevents upstream traffic looping into the TUN / leaking outside VPN | SI-01, `NETWORKING.md` §6 |
| Bundled-root TLS with strict hostname/SNI verification, TLS 1.2+, fail-closed encrypted profiles | Core security promise of DoT/DoH; fixes reference defects | ADR-011, `SECURITY.md` §3 |
| Bootstrap IP connect only (no system DNS resolution while VPN active) | Prevents bootstrap loops and leaks | `SECURITY.md` §3.2 |
| DNS parsing/validation, response matching, client shaping, EDNS 1232 | Correct, non-spoofable forwarding | `NETWORKING.md` §3–§4, §11 |
| Validation limits and bounded resources | No OOM/CPU DoS from untrusted packets/config/imports | `NETWORKING.md` §9, SI-05 |
| In-memory TTL cache + duplicate-query coalescing | Required reliability/latency/battery; bounded memory | ADR-005, `NETWORKING.md` §8 |
| Local owner-controlled resolvers + a few bundled presets | Replaces remote catalog dependency; works offline | ADR-006 |
| Safe app-private storage, atomic writes, encrypted secrets, backup disabled | Protects DoH path tokens and state; restores boot correctly | ADR-013, SI-07/SI-08 |
| Dual-stack IPv4/IPv6 with `ipv6` toggle | Works on IPv4-only, dual-stack, IPv6-only/NAT64 networks | ADR-009 |
| UDP → DoT → DoH order with `PLAIN_UDP`/`DOT`/`DOH` enum | Covers practical DNS transports with manageable scope | ADR-010 |
| `specialUse` + `vpn` FGS, guarded `startForeground`, privacy-preserving notification | Android 14+ compliance even though phone is API 33; no crash path | ADR-014 |
| Correct service lifecycle: consent, `onRevoke`, validated sticky/boot restore, network-change callback, no hardcoded defaults | Fixes reference lifecycle bugs; prevents silent proxy failure | ADR-004, `ANDROID_INTEGRATION.md` §2 |
| Phone-only Termux + GitHub Actions build/sign/release, arm64-v8a, verifiable signature, checksums, toolchain manifest | Only feasible build path; dependable APK delivery without a PC | ADR-015 |
| Automated Rust/Kotlin unit, property, fixture integration, and FFI tests in CI | Guards protocol/TLS/cache/lifecycle contracts without a PC | `TESTING.md` |
| English + Persian (RTL) localized UI | Owner requirement; no other languages | O-8 |
| No telemetry/analytics/ads/accounts/cloud; local diagnostics only | Fixed privacy requirement | SI-14, `SECURITY.md` §9 |

### 1.2 Useful optional (small, included because cheap; can be dropped if they cost more than they save)

| Item | Recommendation | Notes |
|---|---|---|
| Curated well-known resolver route list | **Removed in v2.1** (ADR-018) | Routing all protocols/ports to resolver IPs blackholes non-DNS traffic; virtual-DNS-only routes replace it. |
| Ordered fallback resolvers (up to 4) | Include | Simple failover on timeout/connect/TLS/RCODE errors; deterministic manual order, no auto-scoring. |
| Internal TCP fallback for upstream UDP `TC=1` | Include | Small TCP client to same resolver; avoids failing large answers; protected socket. |
| Diagnostics ring buffer + SAF export + stats screen | Include simple version | Ring 1000 events, event codes only, no qnames by default; export preview/redaction. |
| `localResolver` flag for RFC1918/ULA resolvers | Include | Allows owner's home/LAN resolver with explicit warning; off/blocked by default in imports. |
| Own-format config export/import via SAF | Include lightweight | Backup/move resolvers/settings; validated; secrets redacted by default. No legacy reference-app adapter. |
| Per-app/menu language switch, dark/light/dynamic theme | Include | Standard Settings; English/Persian only. |
| Verbose qname logging toggle | Include if trivial; off by default, resets on restart, warning | Local ring only; never uploaded. |
| `ipv6` toggle | Include | When disabled, omit IPv6 TUN address/DNS/route and IPv6 upstream attempts, and call `Builder.allowFamily(AF_INET6)` so IPv6 app traffic is not blocked; IPv6 DNS is not intercepted in this mode. |
| Optional `cargo-deny`/Gradle verification metadata | Useful optional supply-chain checks | Lockfiles, wrapper checksum, pinned versions, and release manifest are required; extra gates can be added in CI if cheap. |

### 1.3 Unnecessary (remove — does not serve one owner on one phone)

| Removed item | Why unnecessary |
|---|---|
| `STRICT` full-tunnel mode | Requires a userspace TCP/IP stack, huge battery/performance/testing burden; owner controls phone/network and accepts bounded DNS-only scope. Not promised; postpone only if a real need appears. |
| `DOQ`, `DoH/3`, DoH GET | Extra QUIC/HTTP-3 dependencies and tests; UDP/DoT/DoH cover current need. |
| Client-side TCP/53 listener | Needs TCP state machine in TUN; rare failure mode; upstream TC handled internally. |
| Remote/signed resolver catalog, Ed25519 keys, catalog crate/CLI, catalog update UI | Explicitly no public catalog; local owner-controlled config + static presets make trust infrastructure unnecessary. |
| Profiles, auto-select, EWMA health scoring, background probes, circuit breaker | One owner needs one active resolver + optional ordered fallbacks; deterministic failover is enough. |
| SPKI certificate pinning UI/config | Advanced/user-hostile maintenance; strict hostname + bundled roots suffice. Postpone if a concrete threat requires it. |
| Telemetry, analytics, crash upload, ads, accounts, cloud sync | Fixed constraints; local diagnostics only. |
| iOS support, Swift/UniFFI, cross-platform core abstractions | Android-only personal app. |
| Google Play/Myket/CafeBazaar distribution, AAB, store metadata, Play `specialUse` justification, Play App Signing | GitHub Releases only. |
| SBOM publishing, scheduled workflows, emulator matrix, cloud/physical test budgets, dependency-review gate, Russian localization | Unneeded overhead for one owner; release manifest + checksums + signature verification are kept. |
| Legacy import adapter from the reference app's localStorage export | Owner can re-enter a few resolvers; cross-app storage was never directly readable. |
| Quick Settings tile, biometric app lock, `FLAG_SECURE`, per-app VPN, blocklists, DNSSEC validation, query analytics, stale-while-revalidate, DNS cookies, 0-RTT | Not needed for a working personal DNS changer; each would require its own ADR if ever requested. |
| Six Gradle modules, seven Rust crates, catalog crate, per-domain crate split | Build/code overhead without a team; collapsed to 2 Gradle modules and 3 Rust crates. |

### 1.4 Postponed until demonstrated need (not scheduled, no placeholders in schema/enums)

| Item | Revisit trigger |
|---|---|
| `STRICT` full-tunnel forwarding + client TCP/53 | Owner encounters a concrete leak/coverage failure that DNS-only cannot solve and accepts the complexity/battery cost; requires a new ADR and userspace stack evaluation. |
| `DOQ` / `DoH/3` / DoH GET | A resolver the owner needs is only reachable with that transport, or blocking of UDP/53/853/TCP 443 makes it necessary. |
| SPKI pins | A concrete resolver/MITM threat not addressed by hostname verification + bundled roots. |
| Per-app VPN | Owner needs to exclude/include specific apps; not needed currently. |
| Remote signed catalog | Never for personal use unless the app is shared with other people (a new product decision). |
| Pinned/health-probing auto-selection | Observable failover/latency problem that ordered fallbacks do not solve. |

---

## 2. Architecture Decision Records

### ADR-001 — DNS-only split-tunnel mode; no `STRICT` mode

**Status:** Accepted; O-3 confirmed 2026-12-31. **Revised in v2.0; routing portion superseded by ADR-018 (v2.1).**

**Context.** The reference uses virtual DNS addresses `10.0.0.2`/`fd00::2`, `/32`/`/128` routes for servers, `allowBypass()`, and UDP/53-only capture; apps using other hardcoded resolvers or app-embedded encrypted DNS bypass it. Full capture needs default routes plus a userspace TCP/UDP forwarding stack (project-scale, battery/performance risk). The owner wants a personal DNS changer, not a commercial VPN.

**Alternatives.** (A) virtual DNS only (adopted in v2.1 via ADR-018); (B) virtual DNS + active resolver + small curated well-known resolver routes (**v2.0 choice; rejected in v2.1** because destination-prefix routes capture all protocols/ports to resolver IPs and blackhole HTTPS/QUIC); (C) full-tunnel default routes + userspace forwarding (`STRICT`, removed); (D) full tunnel + TLS interception (rejected permanently — breaks TLS trust).

**Decision (superseded routing detail preserved for history).** v2.0 shipped option B, called **DNS-only mode** (no `RoutingMode` enum, no `STRICT` placeholder). TUN: addresses `10.0.0.2/32`, optionally `fd00::2/128`; advertised DNS servers virtual; routes = virtual + active/fallback resolver IPs + static curated list (cap 64, no private/loopback); MTU 1500; no default route; never `allowBypass()`. v2.1 (ADR-018) removes resolver/fallback/curated routes and `curated-routes.json`; only distinct synthetic virtual DNS addresses are routed (`10.111.222.3/32`, optional `fd00::3/128`), local TUN addresses are `10.111.222.1/32`/`fd00::2/128`, upstream sockets rely on `protect(fd)`. UI/docs must say “intercepts DNS sent through Android's system resolver only”, never “blocks all DNS leaks” or “common resolvers”. VPN-down protection is only OS always-on VPN + “Block connections without VPN”; app guides, never claims enforcement. `STRICT` is recorded as a non-goal/postponed in ADR-017.

**Consequences.** Low complexity/battery; no userspace stack; honest bounded coverage. Hardcoded public resolvers, app-embedded DoH/DoT/DoQ, Android Private DNS strict mode, IPv6 DNS when `ipv6=false`, and client TCP/53 remain limitations. Adding full-tunnel/resolver-route capture later is a new project/ADR.

### ADR-002 — Rust data plane + Kotlin platform; three-crate workspace

**Status:** Accepted; revised in v2.0 (crate consolidation). **Related:** `ARCHITECTURE.md` §3, `RUST_CORE.md` §2–§4.

**Context.** The reference's ~600 lines of Kotlin packet/DNS code have no tests and TLS/`protect` defects. Kotlin/Android remains mandatory for `VpnService`, TUN fd ownership, notifications, permissions, UI, and persistence. A solo phone-only developer benefits from fewer crates/build units.

**Alternatives.** All Kotlin (rejected: hand-rolled wire/IP parsing, harder fuzzing); all Rust including Android lifecycle (rejected: fights Android APIs); Rust core + Kotlin platform (chosen). One giant crate vs multiple crates: one core library with internal modules avoids cross-crate churn; a separate FFI crate isolates all `unsafe`; a dev-only testkit keeps test trust roots/out of release.

**Decision.** Workspace with **three crates**:
1. `aetherdns-core` — pure library, `#![forbid(unsafe_code)]`, internal modules `proto`, `tun`, `transport`, `resolver`, `config`; owns packet validation/build, DNS parse/validate/shape, UDP/TCP/DoT/DoH transports, protect-before-connect socket factory, cache/coalescing/failover/limits/stats.
2. `aetherdns-ffi` — `cdylib` + `rlib` producing `libaetherdns_core.so`; only crate allowed `unsafe`; C ABI + JNI shim, handle table, panic containment, callback bridge.
3. `aetherdns-testkit` — dev/test-only fixtures (UDP/TCP/DoT/DoH fixture servers, recording `ProtectedSocketFactory`, fake TUN/PacketIo, rcgen certs); never a normal dependency.

Kotlin owns Compose UI, ViewModels, repositories/DataStore, persistence, VpnService/Builder/TUN fd, FGS/notification, permissions, boot, network callbacks, `protect(fd)`, and all user-facing policy. Rust calls Android only through three callbacks (`protect_socket`, `on_state`, `on_log`). No per-query JNI; config crosses once at start and stats are polled at 1 Hz while a screen is visible. No catalog/signature crate; Rust validates the config JSON it receives.

**Consequences.** Fewer `Cargo.toml`s, faster/simpler navigation, one unsafe boundary, no codegen. Core modules prove testable on host/Termux. Manual crate discipline (`proto` pure, no cross-module cycles) replaces compiler-enforced boundaries; enforced by tests/lint conventions.

### ADR-003 — FFI: C ABI + thin JNI shim, not UniFFI

**Status:** Accepted. **Related:** `ANDROID_INTEGRATION.md` §5, `RUST_CORE.md` §4.6/§6.

**Alternatives.** Direct JNI in core (couples core to JVM; harder host tests); C ABI + thin JNI shim (chosen); UniFFI 0.33 (codegen/JNA/cross-platform overhead with no iOS target; dropped); protobuf/gRPC/local socket IPC (overkill for in-process DNS path). C ABI is kept for host tests and to isolate JNI, not for iOS.

**Decision.** `aetherdns-ffi` exposes C ABI `aether_engine_new/start/stop/destroy/stats_json/last_error/on_network_changed` and `aether_free_string`; a thin JNI shim wraps them one-to-one for exactly seven Kotlin functions: `nativeCreate`, `nativeStart`, `nativeStop`, `nativeDestroy`, `nativeGetStats`, `nativeGetLastError`, `nativeOnNetworkChanged`. Callbacks: `protect_socket`, `on_state`, `on_log` only. Config = UTF-8 JSON (`schema: 1`) ≤ 64 KiB strict; stats = JSON ≤ 16 KiB with `engineVersion`; no `nativeVersion`, no `nativeUpdateConfig`. Result codes 0..9 and engine states 0..5 as in `ANDROID_INTEGRATION.md` §5.6. Revisit UniFFI only if the boundary grows well beyond this surface or a new target justifies it.

**Consequences.** Small unsafe surface, no JNA, easy host FFI tests and 16 KB packaging. Manual JNI marshalling and header/schema maintenance; JSON boundary validated by tests/schema.

### ADR-004 — Engine runtime, threading, shutdown, and service restore

**Status:** Accepted. **Related:** `ARCHITECTURE.md` §6–§7, `ANDROID_INTEGRATION.md` §2/§5.5/§5.8, `RUST_CORE.md` §5.

**Alternatives.** Global runtime (rejected: lifetime leaks across sessions); per-engine multi-thread runtime with 2 workers + dedicated blocking TUN reader/writer OS threads (chosen); all-blocking threads (rejected: async TLS/HTTP/QUIC and concurrency); `START_NOT_STICKY` only vs `START_STICKY` with strict validation/restore (chosen: sticky + validation + reconcile banner; never hardcoded defaults).

**Decision.** One Tokio runtime per engine handle created on `start`, with 2 worker threads (`enable_all`), a dedicated TUN reader thread and TUN writer thread, bounded channels, and `shutdown_timeout(2 s)`. `stop` is idempotent: cancel token + wake reader → cancel in-flight → close pools → join reader/writer → runtime shutdown → return; borrowed TUN fd is never closed by Rust. No callbacks after destroy; handle table uses generation counters. `protect_socket` is synchronous on the socket-creating thread; `on_state`/`on_log` are non-blocking. Service commands `ACTION_START/STOP/RESTART/RESTORE` serialize through a single actor; `START_STICKY` only for start/restore; null intent → validated restore; persisted `desired == Connected` + valid snapshot + (for boot) `autoStartOnBoot` required; invalid/missing config → stop + visible error; `onRevoke` tears down and clears desired; foreground `reconcile()` offers Restore if desired connected but service absent.

**Consequences.** Clean per-session state, deterministic shutdown/fault tests, no orphan proxy. Slight per-connect startup cost; sticky/boot delivery may be declined by Android — always-on VPN and foreground reconcile are documented reliable paths; 2 workers are ample for one phone.

### ADR-005 — In-memory DNS cache and coalescing; `lru`

**Status:** Accepted; `lru` chosen (no open library decision) in v2.0. **Related:** `NETWORKING.md` §8, `RUST_CORE.md` §3/§4.

**Alternatives.** No cache (rejected: battery/latency/TLS churn); in-memory TTL cache + coalescing (chosen); persistent disk cache (rejected: stale data/privacy/migrations); full RFC 2308/8198 resolver cache with prefetch/stale (overkill); delegate to upstream (no benefit). `lru` 0.19.3 under a small `Mutex` vs `moka` 0.12.16: one owner/phone does not need async sharded throughput; `lru` is simpler and predictable.

**Decision.** Per-engine in-memory cache, cleared on stop/network change; key `(lowercase qname, qtype, qclass, DO, CD)`; positive TTL = min TTL in answer, cap 24 h, TTL 0 not cached; negative caching only NXDOMAIN/NODATA with SOA (SOA MINIMUM + TTL, cap 1 h), never without SOA; never cache `TC=1`, SERVFAIL, REFUSED, FORMERR, NOTIMP, malformed/oversized/unmatched responses; capacity 8192 entries or 8 MiB; LRU via `lru` 0.19.3; stale serving off; TTL decremented on serve; duplicate in-flight keys coalesce on leader result, followers get same response/error, no re-election in v1.

**Consequences.** Large latency/battery win, bounded ≤ 8 MiB, no data at rest. Cache is resolver-agnostic (answers from a previous active resolver persist until TTL/stop/network change; UI shows active resolver). Negative-caching edge cases need RFC 2308 fixtures.

### ADR-006 — Local owner-controlled resolvers and static presets; no remote/signed catalog

**Status:** Accepted; O-5 confirmed 2026-12-31. **Revised in v2.0.** **Related:** `SECURITY.md` §6, `NETWORKING.md` §5, `ROADMAP.md` M1.

**Context.** The reference fetches an unsigned third-party `servers_DB.json` containing invalid/private/stale all-UDP entries. A public signed catalog with Ed25519 keys and update UI is unnecessary for one owner and adds key custody/attack surface.

**Alternatives.** Live reference catalog (rejected: untrusted, poor data); owner-curated static presets + local custom resolvers (chosen); owner-hosted signed remote catalog (unnecessary, removed); empty catalog requiring manual entry for everything (worse first-run).

**Decision.** No remote catalog, no signature verification, no Ed25519 crate, no catalog fetch/update code. The app ships a small immutable `presets.json` asset validated in CI/repo tests (reviewed UDP/DoT/DoH presets), and stores owner-created/edited custom resolvers locally in `resolvers.json`. Owner can change presets by editing the repo and releasing. **v2.1 clarification (ADR-018):** the `curated-routes.json` asset is removed; `presets.json` is the only bundled resolver asset and resolver addresses are never TUN routes. Built-in presets cannot be edited in-app; owner can duplicate to custom if needed. No dependency on `Dnschanger`'s remote DB. Provider names are factual labels; no logos unless licensed. No legacy import adapter from the reference app (manual re-entry).

**Consequences.** Removes remote-content attack path and key management; offline first run. Preset freshness depends on app edits/releases; owner maintains the small list. Custom resolvers + secrets are owner-controlled locally.

### ADR-007 — Minimum Android API: 33 (Android 13), compile/target 36

**Status:** Accepted; O-7 confirmed 2026-12-31. **Revised in v2.2.** **Related:** `ARCHITECTURE.md` §10, `BUILD_AND_CI.md` §3, `ANDROID_INTEGRATION.md` §3.

**Alternatives.** `minSdk 26` (old baseline: extra legacy branches for devices the owner does not own); `minSdk 29/31` (still carries compatibility branches); **`minSdk 33`** (matches owner's Galaxy A22 Android 13; chosen); higher (no benefit). `compileSdk`/`targetSdk 36`: current SDK line, forward-compatible; exact AGP/SDK versions pinned at M0 (T-1).

**Decision (v2.2 clarified).** `minSdk 33`, `compileSdk 36`, `targetSdk 36`. There is **no silent 35 fallback**: if SDK 36 tooling cannot be obtained in M0, M0 stops and reports the blocker for an explicit owner decision. All code paths are API 33+; no pre-33 branch. Manifest still declares `specialUse` FGS + subtype for Android 14+ forward compatibility; APIs gated only where needed (e.g., `FOREGROUND_SERVICE_SPECIAL_USE` is API 34+ permission but manifest declaration is harmless on 33; guarded `ServiceCompat.startForeground`).

**Consequences.** Simpler code and fewer branches; app cannot install on Android 12 or older. Only API 33 hardware is tested; Android 14–16 behavior is untested on device (residual risk if the phone upgrades/is replaced). Reversible before release; lowering minSdk later would require re-adding legacy branches/tests.

### ADR-008 — Application ID and signing strategy

**Status:** **Accepted; O-1 approved 2026-12-31; signing procedure clarified in v2.2.** **Related:** `OWNER_DECISIONS.md` O-1/O-2, `BUILD_AND_CI.md` §9, `SECURITY.md` §10.

**Context.** Reference app ID `com.dnschanger.app` is signed with a key not in the repo (`CN=dns`). Reusing its ID requires the original keystore and impersonates/continues another app's identity. AetherDNS is independent. Changing ID/key after release breaks upgrades.

**Decision.** Recommend new application ID/namespace **`app.aetherdns`** and a fresh release keystore: PKCS12, RSA 4096, validity 10000 days, alias `aetherdns-release`, generated on the phone (`keytool` via optional `openjdk-17` in Termux), backed up in two secure places, stored only as GitHub encrypted secrets (`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) plus non-secret `AETHERDNS_CERT_SHA256` variable. Release builds fail if any secret is missing/empty; never debug-sign a release; CI verifies signer cert SHA-256 and publishes checksums + release manifest. Debug builds use `applicationIdSuffix ".debug"` and coexist with release. No in-place upgrade from `com.dnschanger.app`; no legacy migration adapter (owner manually re-enters resolvers).

**v2.2 signing procedure clarifications (normative, see `BUILD_AND_CI.md` §9):**
- **PKCS12 password semantics:** one password protects both the keystore and the key. `KEYSTORE_PASSWORD` and `KEY_PASSWORD` carry the same value; the release job fails if either is empty or if they differ. Gradle fails closed when any signing env var (`AETHERDNS_KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) is missing/empty; no debug-sign fallback.
- **Backup at M0:** immediately after phone-side generation, make two secure off-device backups (e.g., password manager + encrypted offline copy) of the `.p12` and its password; **verify a restore by listing the certificate and checking its SHA-256 at M0**, before relying on GitHub secrets.
- **Fingerprint canonicalization:** canonical `AETHERDNS_CERT_SHA256` is the SHA-256 of the DER signer certificate as **64 lowercase hex characters** (no colons/spaces). CI strips colons/whitespace and lowercases `apksigner --print-certs` and `keytool -list -v` output before comparison; any mismatch fails the release before publish.
- **GitHub protection:** use a protected `release` environment (required reviewer = owner; deployment tag/branch policy restricted to `main` and `v*` tags). Signing secrets/variable are exposed only to the release signing job; workflows use least-privilege permissions and care never to echo secrets/base64 into logs or artifacts.
- **Ordering:** generate key on phone → two backups → restore/fingerprint verification → record fingerprint in docs → set GitHub secrets/variable → enable protected `release` environment → signed `v0.0.x` prerelease dry run with the real key → only then eligible for later release milestones.

**Consequences.** Independent identity/clean key custody; reference users (the owner) must install fresh. Key loss blocks updates on installed devices; backup is mandatory. If owner overrides O-1 (only before first release), this ADR must be superseded. Store/Play signing is out of scope (O-2 GitHub Releases only).

### ADR-009 — IPv4/IPv6 dual-stack with toggle

**Status:** Accepted; clarified in v2.1 (ADR-018). **Related:** `NETWORKING.md` §3/§12, `ARCHITECTURE.md` §4, `TESTING.md` §3.

**Alternatives.** IPv4-only (breaks IPv6-only/NAT64 networks); dual-stack TUN + `ipv6` toggle + happy-eyeballs upstream (chosen); full IPv6 extension-header/fragment reassembly (unnecessary attack surface; reject fragments); IPv6-only first (breaks IPv4-only). Reference TUN was dual-stack but IPv6 codec incomplete.

**Decision (v2.1 clarified).** Default dual-stack: local TUN `10.111.222.1/32` + `fd00::2/128`, virtual DNS `10.111.222.3` + `fd00::3`, route only those virtual DNS destinations; top-level config `ipv6=true` by default. When `ipv6=false`: omit IPv6 local TUN address, IPv6 virtual DNS server, IPv6 route, and IPv6 upstream attempts; call `Builder.allowFamily(AF_INET6)` so ordinary IPv6 app traffic is not blocked (IPv6 DNS is not intercepted); every resolver must retain ≥1 IPv4 address or config is rejected. Codec accepts only UDP/53 addressed to the enabled virtual DNS constant(s), parses IPv4 (no options in replies) and IPv6 with bounded extension-header walk (Hop-by-Hop, Routing, Destination Options; ≤ 8), rejects fragments/AH/ESP, drops malformed/oversized/non-UDP/non-53 with counters, never emits fragmented replies or > MTU 1500 (client DNS payload caps 1472 v4 / 1452 v6 with minimal headers). Upstream connection transports use configured addresses with happy-eyeballs (250 ms stagger); no system resolution. TCP/TLS/UDP replies preserve original 5-tuple; AAAA queries answered over available family. AetherDNS never claims to protect or forward generic IPv6 application traffic.

**Consequences.** Works on dual-stack and IPv6-only networks (A22/NAT64 behavior `[UNVERIFIED]` until M2/M4 tests); per-setting escape hatch for broken IPv6 without blocking IPv6 app traffic; bounded parser surface. Larger test matrix; fragmented IPv6 clients fail (rare at EDNS 1232 DNS; documented); IPv6-only physical test should be recorded if owner has such a network, otherwise residual.

### ADR-010 — Protocol scope: UDP, DoT, DoH (POST), built in that order

**Status:** Accepted; O-4 confirmed. **Revised in v2.0.** **Related:** `NETWORKING.md` §6/§13/§14, `RUST_CORE.md` §3, `ROADMAP.md` M2–M3.

**Alternatives.** UDP only (rejected: no encrypted DNS); UDP + DoT + DoH POST (chosen); add DoQ/DoH3 (removed: QUIC dependencies/tests/uneven support, no demonstrated need); DoH GET (removed: extra encoding/cache surface; POST sufficient); DNSSEC validation (forwarding DO/AD only; validation is a resolver feature, not required for changing resolver; deferred).

**Decision.** Final protocol enum is exactly **`PLAIN_UDP`, `DOT`, `DOH`** (no `DOQ` placeholder). Delivery order: M2 `PLAIN_UDP`, M3 `DOT` and `DOH`:
- `PLAIN_UDP`: connected UDP/53 sockets, protected before connect, random 16-bit ID, EDNS 1232, internal TCP fallback on `TC=1`.
- `DOT`: RFC 7858 over protected TCP/853 with rustls, TLS 1.2+, SNI + strict hostname verification, pipelining ≤ 32, no plaintext fallback.
- `DOH`: RFC 8484 HTTP/2 POST only to `https://host<dohPath>` via bootstrap IP, `content-type`/`accept: application/dns-message`, no redirects, non-200 is an error, response ≤ 65535 B, ALPN `h2`, no plaintext fallback.

Encrypted resolvers are fail-closed: any TLS/handshake/HTTP error is terminal for that attempt; fallbacks are tried only as configured (if the owner includes a UDP fallback in settings, UI shows it is plaintext). DO bit/CD forwarded; no ECS from client; AD not trusted; DNSSEC not validated (UI recommends validating resolvers if needed). DoQ/DoH3/DoH GET deferred in ADR-017 with no schema placeholders.

**Consequences.** Small high-quality protocol set fixing reference defects; no QUIC build/deps. HTTP/1.1-only DoH servers are unsupported (documented); DNSSEC not validated (honest copy); DoQ users wait indefinitely unless demonstrated need.

### ADR-011 — TLS stack and trust roots

**Status:** Accepted; SPKI pins deferred in v2.0. **Related:** `SECURITY.md` §3, `RUST_CORE.md` §3/§4, `BUILD_AND_CI.md` §4.

**Context.** Reference DoT sends no SNI/verifies nothing; DoH/DoT protect after connect; system trust includes user CAs (MITM). TLS must authenticate configured resolver hostname, resist downgrade, cross-compile cleanly to Android without OpenSSL, and be testable on host.

**Alternatives.** rustls 0.23.49 + `webpki-roots` 1.0.12 bundled Mozilla roots + strict verification + optional SPKI pins (chosen, pins removed); `rustls-platform-verifier` (adds Android context/JNI, trusts user CAs; unnecessary for personal use); native TLS/OpenSSL (NDK build pain, C code; rejected); hardcoded leaf cert pins (rotation breaks DNS; rejected).

**Decision.** rustls 0.23.49 + `tokio-rustls` 0.26.6 + `rustls-pki-types` 1.16.0 + `webpki-roots` 1.0.12 bundled roots. TLS 1.2 minimum (TLS 1.3 preferred), no renegotiation/compression/0-RTT. SNI = configured host; strict SAN verification against host (IP-literal host: no SNI, verify IP SAN); never disable verification; no user-installed CA support; no SPKI pins in v1 (deferred, ADR-017). ALPN `h2` for DoH, none for DoT. Connect only to configured `addresses` (bootstrap IPs); never system-resolve resolver host while VPN active; failure is `UPSTREAM_TLS` with no plaintext fallback. Crypto provider: start with `ring`; if Android cross-compile/16 KB fails, switch to `aws-lc-rs` (T-2; dependency-only change).

**Consequences.** Strong deterministic authentication; memory-safe pure-Rust build; fixes reference defects; enterprise TLS-inspection networks cannot use encrypted profiles inside AetherDNS (documented; UDP still works); roots update with app releases; no OCSP/CRL/CT checks (accepted residual); no pinning UI to misconfigure.

### ADR-012 — Module graph and manual DI: two Gradle modules

**Status:** Accepted; revised in v2.0 (6 → 2 modules). **Related:** `ARCHITECTURE.md` §3.1, `ANDROID_INTEGRATION.md` §1.1, `BUILD_AND_CI.md` §2/§5.

**Context.** One developer on a phone needs fast CI, minimal build config, and one enforced testable boundary. Six modules (`:app`, `:core:model/data/ui/vpn/native`) and heavy DI (Hilt/KSP) add build overhead/codegen risk for a small app.

**Alternatives.** Single Android module (simplest but no enforced pure-JVM boundary); **two modules: `:app` (Android application: UI, service, data, native bridge, DI) + `:core` (pure Kotlin/JVM library: domain model, validation, state machine, error mapping, import/export schema)** — chosen; Hilt/Dagger/KSP (version lockstep/codegen; rejected); Koin/service locator (hidden deps; rejected); many feature modules (overhead; rejected).

**Decision.** Two Gradle modules:
- `:core` — `kotlin("jvm")`, no Android imports; contains `Resolver`, `DnsProtocol` (`PLAIN_UDP`, `DOT`, `DOH`), `VpnState`, `AetherError`/`AetherErrorCode`, validation rules, `VpnStateMachine`, pure state/error-mapping/import-export schema helpers; tests run on JVM.
- `:app` — Android app: `AetherApp`, single `AppContainer` manual DI, Compose UI/theme/navigation, ViewModels, DataStore/JSON/SecretStore repositories, `AetherVpnService`, `VpnController`, `NativeBridge`/`NativeEngine` external declarations and wrapper, BootReceiver/diagnostics. Packages: `app.aetherdns.data`, `.vpn`, `.native`, `.ui`, `.di`.

Manual constructor injection in `AppContainer`; ViewModels via explicit factories; no Koin/Hilt/KSP. Add a module only with a demonstrated build/ownership need and an ADR.

**Consequences.** Fast pure-JVM tests, less build config/codegen, clear pure-domain boundary; `AppContainer` grows but is one file. Android-dependent repositories tested via manual device checks or optional instrumentation; boundaries inside `:app` rely on package conventions + review, not compiler enforcement.

### ADR-013 — Local storage and backup posture

**Status:** Accepted; profiles file removed in v2.0. **Related:** `ARCHITECTURE.md` §8, `ANDROID_INTEGRATION.md` §1.4, `SECURITY.md` §5.

**Context.** Reference stores config in WebView localStorage in plaintext with `allowBackup=true`, has no native config, and boot restore is broken. Owner needs small, robust, app-private, backup-excluded storage with encrypted secrets and validated import/export.

**Alternatives.** Room (SQLite) + DataStore (overkill for ≤ 64 custom resolvers/settings; KSP/schema migrations; rejected); Preferences DataStore for settings + atomic versioned JSON for custom resolvers + SharedPreferences for desired service state + Keystore AES-256-GCM secrets + SAF export/import + backup excluded (chosen); SharedPreferences JSON only (no atomic doc semantics); encrypt everything (loses debuggability, Keystore lock-screen invalidation risk).

**Decision.** `allowBackup="false"` plus `dataExtractionRules` (API 31+) and `fullBackupContent` excluding all domains. Stores:
- Settings (theme, language, `ipv6`, active resolver id, fallback ids, autoStartOnBoot, verboseLogging) in Preferences DataStore with validation + key migrations.
- Custom resolvers in `resolvers.json` (`schema_version: 1`, atomic temp→fsync→rename→dir fsync best-effort; caps ≤ 64 custom; reject unknown fields/future schema/invalid documents without partial application; preserve previous file on failure).
- Bundled presets immutable asset `presets.json`; **no** `curated-routes.json` asset in v2.1 (ADR-018).
- Desired VPN state (`desired`, `activeResolverId`, `configHash`, `updatedAt`) in private `service_state` SharedPreferences validated on restore.
- Secrets (DoH path/query tokens/userinfo) in `secrets.bin` encrypted with Android Keystore AES-256-GCM, random nonce per file/entry, AAD = schema/version + entry key; no plaintext secret in DataStore/JSON/logs/exports by default; decrypted only at service start into in-memory config `dohPath`; decryption failure marks secret needing re-entry, never crashes.
- Export/import via SAF `OpenDocument`/`CreateDocument` (`application/json`), schema-validated, secrets redacted unless explicit "include secrets" warning toggle. No legacy reference-app format adapter.
- "Delete all data" clears DataStore, JSON stores, Keystore alias, logs, desired state, verifies.

**Consequences.** Fixes reference privacy/boot defects; small/testable; secrets protected; no cloud backup (export is explicit path). Hand-written migrations; Keystore invalidation requires re-entering secret; no profiles file means simpler persistence.

### ADR-014 — Foreground service type and notification

**Status:** Accepted; revised v2.0 (minSdk 33). **Related:** `ANDROID_INTEGRATION.md` §2.1/§2.5, `SECURITY.md` §7, `TESTING.md` §8.

**Context.** Android 14+ requires a declared FGS type + permission; reference used `connectedDevice` and unguarded `startForeground` outside try/catch. AetherDNS is a VPN; `systemExempted` is unavailable to ordinary apps. `specialUse` + subtype `vpn` is the documented VPN path; `POST_NOTIFICATIONS` is runtime on API 33+.

**Decision.** `AetherVpnService` non-exported, `android:permission="android.permission.BIND_VPN_SERVICE"`, `foregroundServiceType="specialUse"` with `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="vpn"/>`, intent filter `android.net.VpnService`. Permissions exactly: `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` (plus service guard `BIND_VPN_SERVICE`); no `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE`. `startForeground` uses `ServiceCompat.startForeground` with `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` where applicable, inside `try/catch (Throwable)` mapping failures to visible Error + best-effort notification, within 5 s. Low-importance ongoing channel, monochrome vector small icon, actions Disconnect + Open app with immutable explicit `PendingIntent`s, `VISIBILITY_PRIVATE` (resolver name hidden on lock screen by default), no secrets/qnames/IPs beyond resolver name; denial of notifications leaves FGS running and shows in-app warning. `BootReceiver` non-exported, only `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`, validates persisted config.

**Consequences.** Compliant with Android 14–16 FGS rules; no radio permissions; guarded crash path; privacy-preserving notification. `specialUse` would need Play justification only if Play distribution chosen (it is not, O-2). Notification denial reduces visibility; system VPN indicator still exists.

### ADR-015 — Phone-first build, CI, ABI, and release model

**Status:** Accepted; simplified v2.0. **Related:** `BUILD_AND_CI.md`, `TESTING.md` §8, `SECURITY.md` §10.

**Context.** No PC/laptop; phone has no JDK/Gradle/SDK/NDK/Rust and ~2 GB free RAM; phone cannot run AGP/NDK. Reference proved phone→GitHub Actions→signed APK works but used a milestone Gradle wrapper, third-party mirror, no tests, unpinned actions, empty-env signing bug. Only one device: arm64. Emulator/cloud test infrastructure is unnecessary personal overhead.

**Alternatives.** Build on phone (infeasible; rejected); phone = editor/git/optional Rust tests + physical test device; GitHub Actions = all Android/native builds/signing/releases (chosen); local PC/self-hosted runner (unavailable/poor fit; rejected). Release ABI: arm64-v8a only (chosen) vs also x86_64 (only for emulators; dropped).

**Decision.** GitHub Actions on `ubuntu-24.04`; JDK 17, Gradle 9.9.4 wrapper + checksum, Kotlin 2.5.0, AGP/Compose/AndroidX/SDK/NDK/Rust pins at M0 (T-1); release/debug APK contain **arm64-v8a only** (`aarch64-linux-android`); host `x86_64-unknown-linux-gnu` for `cargo test`; optional Termux Rust for local pure-crate tests; no NDK/Gradle/SDK on phone. CI: Rust fmt/clippy/test (locked), arm64 native build with explicit 16 KB alignment + verification, Gradle lint/unit tests/debug APK, artifact upload. Release (`release.yml`): tag `v*` or manual dispatch, protected `release` environment, full-SHA-pinned actions, fail-fast secret check, signed arm64 release APK via keystore secrets, `apksigner verify --print-certs` vs `AETHERDNS_CERT_SHA256`, `zipalign -c -P 16`, `aapt2 dump badging` version checks, manifest/ABI assertions, publish APK + `SHA256SUMS` + `release-manifest.json`. Versioning: semver tags; `versionCode = major*10000 + minor*100 + patch`. No AAB/Play, SBOM, emulator jobs, scheduled workflow, or cloud test pipeline. Pinned toolchains/lockfiles/wrapper checksum + manifest give source-to-artifact traceability; bit-identical Android rebuilds are not claimed (signing/packaging timestamps).

**Consequences.** No desktop; simple dependable pipeline; signing keys only in GitHub secrets; phone can run optional Rust unit tests. Iteration on Kotlin/native needs a push + CI run; private repo Actions minutes may be limited; no UI instrumentation gate in CI — owner verifies on the A22 with a physical checklist.

### ADR-016 — No client-side TCP/53 listener; internal TCP fallback only

**Status:** Accepted; revised v2.0; clarified v2.1 (ADR-018). **Related:** `NETWORKING.md` §7/§13, `ROADMAP.md` M2–M5, `TESTING.md` §5.

**Context.** DNS clients retry over TCP/53 when a response has `TC=1` or for large answers. Serving TCP/53 from the TUN requires a userspace TCP implementation (SYN/ACK state, retransmission, windowing, teardown) bound to the virtual DNS address. Most clients do not need it if the engine resolves upstream truncation internally and returns answers within client EDNS size. The reference ignored all TCP.

**Alternatives.** Silently ignore TCP (reference; bad UX); do not implement a client TCP listener; resolve upstream `TC=1` over internal TCP to the same UDP resolver (protected); shape/truncate to client and document that a client retrying TCP/53 times out (chosen); minimal RST-only responder (still needs TCP state; rejected); full client TCP/53 stack (postponed, ADR-017).

**Decision (v2.1 clarified).** No userspace TCP listener in the TUN engine. For `PLAIN_UDP` upstreams, an upstream `TC=1` UDP response is retried internally over TCP/53 to the same resolver (length-prefixed framing, one query per connection, protected socket, pool 1, same deadline); DoT/DoH carry full responses over their own transports. Client responses are shaped to `min(client advertised size (512 without EDNS), family_max)` where `family_max` is **1472 bytes IPv4 / 1452 bytes IPv6** at MTU 1500 (not 4096; less with IP options/extension headers), truncated at an RR boundary with `TC=1` if necessary, never IP-fragmented and never > MTU 1500. Because routes are destination-based, client TCP/53 (and TCP/853/ICMP/other protocols) addressed to `10.111.222.3`/`fd00::3` reaches the TUN, is dropped without forwarding/RST/ICMP, and the client times out; documented in Help/Diagnostics and counted (`drop_non_udp`, with a `client_tcp_unsupported` counter/help signal). Revisit only with demonstrated failures (ADR-017).

**Consequences.** No TCP stack in v1; covers most lookups; upstream truncation handled correctly. Truncation at the 1472/1452 caps (and smaller client EDNS buffers) makes client TCP/53 retries more likely than the impossible old 4096 assumption; those retries time out. Documented; measure real-world frequency on the A22 in M2/M3. Adding client TCP/53 later requires a userspace stack/new ADR.

### ADR-017 — Personal-use scope and explicit non-goals

**Status:** Accepted (design baseline; owner scope constraints). **Related:** `OWNER_DECISIONS.md`, `ROADMAP.md` §"Not scheduled".

**Decision.** For this personal-use project the following are deliberately **not built** and not reserved in schemas/enums: `STRICT` full-tunnel mode / userspace forwarding; client TCP/53 listener; DoQ/DoH3/DoH GET; per-app VPN; remote or signed resolver catalog/Ed25519/base64 catalog crypto; profiles/auto-select/background health probes/circuit breaker (single active resolver + ≤ 4 ordered fallbacks only); SPKI pinning; telemetry/analytics/crash upload/ads/accounts/cloud sync; iOS/UniFFI; Play/Myket distribution/AAB/SBOM/cloud or emulator test matrices; Russian localization; legacy reference-app import adapter; Quick Settings tile; biometric app lock/`FLAG_SECURE`; DNSSEC validation, blocklists, DNS cookies, stale-while-revalidate, 0-RTT.

Each removed item is classified in §1.3/§1.4. Adding any requires a new ADR, an explicit owner decision if product-visible, and a roadmap re-baseline. This prevents scope creep from eroding the small reliable personal app.

### ADR-018 — Virtual-DNS-only routing (Alternative A) and explicit platform semantics

**Status:** Accepted (v2.1 baseline); O-3/O-5 confirmed 2026-12-31. **Supersedes:** routing portion (advertised addresses/options) of ADR-001; clarifies ADR-006/009/013/016. **Related:** `NETWORK_ROUTING_REVIEW.md` (historical record), `NETWORKING.md` §1/§3/§7/§12/§13/§15/§16, `ANDROID_INTEGRATION.md` §2.3/§2.4/§2.6.1, `SECURITY.md` SI-17.

**Context.** Android `VpnService.Builder.addRoute` filters by destination IP prefix only; routes apply to all protocols/ports and longest-prefix wins. The v2.0 resolver/fallback/curated routes therefore captured HTTPS/QUIC/DoT/non-DNS traffic to those public resolver IPs and blackholed it, while resolver routes were unnecessary because upstream sockets already use `VpnService.protect(fd)`. Separately, omitting IPv6 without `allowFamily(AF_INET6)` blocks all IPv6 traffic; MTU 1500 without fragmentation contradicts 4096-byte UDP DNS claims (unfragmented limits are 1472 B IPv4 / 1452 B IPv6); client TCP/53 unsupported behavior needs explicit timeout semantics; AOSP applies Private DNS to VPN networks; and the TUN fd returned by `establish()` is non-blocking despite v2.0 reader wording.

**Alternatives.** (A) route only distinct synthetic virtual DNS addresses; upstream sockets protected; encrypted transport fail-closed (chosen); (B) v2.0 resolver + curated routes (rejected: blackholes non-DNS traffic, false coverage claims); (C) full-tunnel + userspace forwarding (removed, ADR-017); (D) TLS interception (rejected permanently).

**Decision.**
1. **Addresses/routes:** local TUN addresses `10.111.222.1/32` and (when `ipv6=true`) `fd00::2/128` are distinct from advertised synthetic virtual DNS addresses `10.111.222.3` and (when `ipv6=true`) `fd00::3`. Add **only** virtual DNS `/32`/`/128` routes; no resolver/fallback/bootstrap/`localResolver`/curated routes; no default route; never `allowBypass()`. Remove the `curated-routes.json` asset. Upstream sockets are protected before connect and fail closed (`PROTECT_FAILED`/SERVFAIL). No general forwarding; non-UDP/non-53/non-virtual packets reaching the TUN are dropped without error reply. Device-specific collision/behavior validation on the A22 is `[OPEN]` (M2/M4).
2. **Guarantee/copy:** only DNS sent through Android's system resolver is targeted; apps hardcoding public resolver IPs, app-embedded DoH/DoT/DoQ, and Private DNS strict mode bypass/fail; never claim “common resolvers” or “all leaks blocked”.
3. **IPv6:** dual-stack default; `ipv6=false` = IPv4-only DNS interception, omit IPv6 TUN address/DNS/route and IPv6 upstream attempts, call `allowFamily(AF_INET6)` so ordinary IPv6 app traffic is not blocked; IPv6 DNS is not intercepted; reject config where a resolver lacks an IPv4 address. AetherDNS never claims to protect/forward generic IPv6 app traffic.
4. **MTU/EDNS:** keep MTU 1500, no IP fragmentation/reassembly; client UDP DNS input/reply caps 1472 B IPv4 / 1452 B IPv6 with minimal headers (less with options/extension headers); advertised EDNS > cap is clamped; replies truncate at RR boundary with `TC=1`, never exceed cap/MTU; reject/drop larger/fragmented client inputs. Upstream EDNS stays 1232 with 4096-byte receive buffer; upstream TCP/DoT/DoH messages up to 65535 with length prefix.
5. **TCP semantics:** upstream UDP `TC=1` retry over protected TCP/53 (included, M3) is distinct from client-side TCP/53 (not implemented in v1). Client TCP/53 to virtual DNS reaches the TUN by destination route and is dropped without RST/ICMP; client times out. “Fail-fast” alternative would require a TCP responder/new ADR; not chosen.
6. **Private DNS:** document Android per-network Private DNS interaction; Automatic/Opportunistic may attempt TCP/853 to virtual DNS (dropped) with platform-dependent fallback/failure; strict hostname mode is unsupported and not intercepted; guidance to use Off or a tested mode; best-effort advisory warning only; no setting modification; no promise to bypass DoT/DoH.
7. **TUN reader:** `establish()` yields a non-blocking fd; Rust uses poll/eventfd (never blocking read; no busy-loop). FFI shape is unchanged.

**Consequences.** Honest, non-disruptive capture of system-resolver DNS only; non-DNS traffic to public resolver IPs is unaffected; smaller coverage surface than v2.0 claimed. Truncation at 1472/1452 makes client TCP/53 retries more likely; Private DNS and A22-specific behavior remain unverified until device tests. O-3 and O-5 require owner re-confirmation of revised text before M0.

---

## 3. Open items

### 3.1 Owner decisions O-1..O-13

Canonical details, consequences, reversibility, and approval flags are in **`OWNER_DECISIONS.md`**. Summary (must match that file):

| ID | Decision | Recommendation | Approval |
|---|---|---|---|
| O-1 | Application identity/key | `app.aetherdns` + new release keystore | **APPROVED** 2026-12-31 |
| O-2 | Distribution/repo visibility | Public GitHub repo `aetherdns`; GitHub Releases only | **APPROVED** 2026-12-31 |
| O-3 | Leak-protection scope | Virtual-DNS-only split tunnel; no resolver/curated routes; no `STRICT`; system-resolver copy only | **CONFIRMED** 2026-12-31 |
| O-4 | Protocol scope | UDP + DoT + DoH (POST), built in that order; no DNSSEC validation | **CONFIRMED** 2026-12-31 |
| O-5 | Resolver catalog | Local presets + custom; no curated route asset; no remote/signed catalog | **CONFIRMED** 2026-12-31 |
| O-6 | License | Canonical MIT; `Copyright (c) 2026 AetherDNS contributors`; no reference content reuse | **APPROVED** 2026-12-31 |
| O-7 | Minimum API | minSdk 33, compile/target 36; no 35 fallback | **CONFIRMED** 2026-12-31 |
| O-8 | Languages | English + Persian (RTL) only | **CONFIRMED** 2026-12-31 |
| O-9 | Telemetry/crash/ads/accounts | None; local diagnostics only | **RECORDED** (fixed constraint) |
| O-10 | FFI | C ABI + thin JNI shim; frozen at M0 | **ACCEPTED** 2026-12-31 |
| O-11 | iOS | None; Android-only | **RECORDED** (fixed constraint) |
| O-12 | Test devices | Owner A22 API 33 only; unit tests in CI; no emulator/cloud | **ACCEPTED** 2026-12-31 (residual risk) |
| O-13 | Upstream/naming/attribution | Independent public `aetherdns`, no code fork, clean-room, AetherDNS name | **APPROVED** 2026-12-31 |

### 3.2 Technical open items

| # | Question | Default / resolution | Needed by |
|---|---|---|---|
| T-1 | Exact AGP, Compose BOM, AndroidX, build-tools, NDK patch, Rust stable, cargo-ndk invocation details | **Resolved 2026-12-31 (M0):** Gradle 9.9.4 (wrapper checksum recorded), AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, AndroidX core-ktx 1.18.0 / activity-compose 1.13.1 / lifecycle-runtime-compose 2.10.0 / datastore-preferences 1.3.0 / navigation-compose 2.9.8, JDK 17, compileSdk/targetSdk 36 / minSdk 33, build-tools 36.0.0, NDK 28.2.13676358, Rust stable 1.101.0 (2026-12-22), cargo-ndk 4.1.2. Exact versions in `android/gradle/libs.versions.toml`, `android/gradle/wrapper/gradle-wrapper.properties`, `rust/rust-toolchain.toml`, `rust/Cargo.lock`, and CI release manifest. No SDK-35 fallback. | M0 (pinned; CI validates installation) |
| T-2 | rustls crypto provider: `ring` vs `aws-lc-rs` | `ring` if cargo-ndk arm64 build + 16 KB alignment pass; else `aws-lc-rs`; record choice in change log | M0/M3 |
| T-3 | DNS codec: `hickory-proto` wrapper vs minimal own codec | Wrapper with our validation/limits; own codec only if M2 spike finds blocking gaps; cache uses `lru` 0.19.3 | M2/M3 |
| T-4 | Initial preset resolver entries (`presets.json` only; no route list in v2.1) | Small reviewed static preset list in repo (well-known UDP/DoT/DoH); owner can edit + release | M1 |
| T-5 | Internal TCP fallback behavior details (idle/connect timeout) | Included in M3; protect-before-connect, one query per connection; revisit only if fixtures show issues | M3 |

### 3.3 Explicit assumptions (not verified)

- `[ASSUMPTION]` `hickory-proto` + `h2` + `rustls`/`ring` + `cargo-ndk` cross-compile for `aarch64-linux-android` and produce 16 KB-aligned `.so`; validated by M0/M2/M3 CI spikes.
- `[ASSUMPTION]` Connected UDP sockets + random IDs/ports + strict question matching are sufficient against off-path spoofing for the personal threat model (DNS cookies deferred).
- `[ASSUMPTION]` Android 13 on the Galaxy A22 supports `VpnService.protect(int)`, `registerDefaultNetworkCallback`, `VpnService.prepare` consent, `ServiceCompat.startForeground` with manifest `specialUse` declaration, and `POST_NOTIFICATIONS`; validated on device in M2/M4. (Protect is public since API 14; FGS type enforcement is Android 14+, not 13.)
- `[ASSUMPTION]` Private DNS mode readability via `Settings.Global` is available/best-effort on the A22; if restricted, app only documents behavior.
- `[ASSUMPTION]` The reference audit findings at `74d7aa1` remain accurate; key defects were re-read from source on 2026-12-31.
- `[ASSUMPTION]` The owner accepts DNS-only bounded coverage (system-resolver DNS only; virtual-DNS-only routes) and manual APK installation via GitHub without store updates.
- `[OPEN]` A22/One UI behavior of Private DNS Off/Automatic/strict with the virtual DNS address; `allowFamily(AF_INET6)` fall-through; virtual DNS/local TUN constant collision (`10.111.222.1/.3`, `fd00::2/::3`); protected-socket handover; IPv6-only/NAT64; client TCP/53 timeout UX. Verified only by M2/M4 physical device tests; no device tests have been run yet.

---

## 4. Verified facts used by the decisions (2026-12-31)

| Fact | Evidence |
|---|---|
| Reference has no Rust/C/JNI/tests; Android DNS/VPN logic ~600 lines Kotlin; React/Capacitor WebView UI | Audit §1.2/§4.5; re-read repo |
| Reference routes: virtual DNS + per-server `/32`/`/128`, `allowBypass()`, no default route | `DnsVpnService.kt:135-163` (re-read) |
| Reference packet loop is UDP/53 only (TCP ignored) | `DnsVpnService.kt:206-207` (re-read) |
| Android `VpnService.Builder.addRoute` filters by destination IP prefix only; longest prefix wins; routes are protocol/port-agnostic; `protect(fd)` bypasses the VPN; missing family config without `allowFamily` blocks that family; `establish()` TUN fd is non-blocking by default; AOSP applies per-network Private DNS to VPN networks | Platform/AOSP Android 13 evidence recorded in `NETWORK_ROUTING_REVIEW.md` (historical review); exact A22/One UI behavior not device-tested |
| Reference DoT ignores `domain` (no SNI/hostname verification); DoH/DoT `protect()` after connect; DoH resolves URL via system DNS | `DnsVpnService.kt:26-62, 311-410` (re-read) |
| Reference BootReceiver uses wrong `CapacitorStorage` pref, starts with no config extras, exported with `QUICKBOOT_POWERON` | `BootReceiver.kt`, `AndroidManifest.xml` (re-read) |
| Reference manifest: `connectedDevice` FGS, `allowBackup=true`, `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE`; unguarded `startForeground` | `AndroidManifest.xml`, `DnsVpnService.kt` (re-read) |
| Reference build: Gradle 9.0-milestone-1 wrapper, `maven.myket.ir` first, tracked `local.properties`, env-null signing check | `gradle-wrapper.properties`, `android/build.gradle`, `android/app/build.gradle` (re-read) |
| Reference LICENSE has corrupted MIT text; remote catalog unsigned with 29 all-UDP entries incl. invalid/private/stale | Audit §4.4/§3.7; `LICENSE` (re-read) |
| Device/Termux (design-time check): Galaxy A22 Android 13 API 33 arm64, 5.6 GB RAM (~2 GB free), ~50 GB free; `git` present; no `rustc/cargo/java/gradle/gh/adb/sdkmanager/keytool/apksigner` | `uname`, `getprop`, `free`, `df`, `command -v` |
| Registry versions (2026-12-31): rustls 0.23.49, `rustls` companion crates as listed in `RUST_CORE.md`, `webpki-roots` 1.0.12, tokio 1.55.1, hickory-proto 0.26.4, jni 0.22.5, `lru` 0.19.3, cargo-ndk 4.1.2, Gradle 9.9.4, Kotlin 2.5.0 | crates.io API / services.gradle.org / Maven Central queried 2026-12-31; exact pins at M0 |
| M0 SDK-36 dependency compatibility (2026-12-31): AndroidX releases newer than Compose BOM 2026.06.01, core-ktx 1.18.0, lifecycle 2.10.0, navigation-compose 2.9.8 require compileSdk 37; with O-7 fixed at compileSdk/targetSdk 36, M0 uses the newest stable API-36-compatible pins (Compose BOM 2026.06.01, core-ktx 1.18.0, activity-compose 1.13.1, lifecycle 2.10.0, navigation 2.9.8, datastore 1.3.0) | AAR metadata inspected via CI on 2026-12-31 (`minCompileSdk` 34-36); CI `checkDebugAarMetadata` validates the resolved graph | M0 |
| M0 toolchain pins (2026-12-31): Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, AndroidX core-ktx 1.18.0 / activity-compose 1.13.1 / lifecycle-runtime-compose 2.10.0 / datastore-preferences 1.3.0 / navigation-compose 2.9.8, Rust stable 1.101.0, cargo-ndk 4.1.2 | services.gradle.org checksum, Maven Central, Google Maven mirror metadata queried 2026-12-31; build-tools 36.0.0 / NDK 28.2.13676358 / SDK platform 36 are pinned for CI installation and validated by the M0 CI run |

---

## 5. Change log and amendment protocol

- **2026-12-31 (v1.0)** — Initial commercial/general-purpose baseline: ADR-001..016, O-1..O-13, T-1..T-15.
- **2026-12-31 (v2.0, personal-use revision)** — Re-scoped for one owner/one Android 13 phone:
  - Removed `STRICT` mode, DoQ/DoH3/DoH GET, client TCP/53 listener, remote/signed catalog + Ed25519, profiles/auto-select/health probes/circuit breaker, SPKI pins from v1, telemetry, iOS/UniFFI, Play/Myket/AAB/SBOM, emulator/cloud test budgets, Russian, legacy import adapter, Quick Settings/biometric/DNSSEC/blocklists/cookies/stale features.
  - Rust workspace 7 crates → 3 (`aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit`); Gradle modules 6 → 2 (`:app`, `:core`); Android ABI only `arm64-v8a`; resolver config simplified (no profiles/limits/trust/pins/dohMethod; `addresses`, `primary`, `fallbacks`, top-level `ipv6`); limits fixed constants; cache library fixed to `lru`; no background probes.
  - ADR-001..016 revised; ADR-017 added (non-goals); O-1..O-13 revised in `OWNER_DECISIONS.md`; T-1..T-15 reduced to T-1..T-5.
  - Roadmap restructured to M0–M5 around: bootstrap/contracts → app shell/resolvers → UDP VPN → DoT + DoH + cache/coalescing → lifecycle/recovery → practical UI/tests/release. No implementation started; no reference repo changes.
- **2026-12-31 (v2.1, routing-review revision)** — Applied `NETWORK_ROUTING_REVIEW.md` (preserved unchanged as historical record):
  - Added **ADR-018** (Alternative A virtual-DNS-only routing; supersedes resolver/curated-route portion of ADR-001) and clarified ADR-006/009/013/016.
  - Removed `curated-routes.json` and all resolver/fallback/curated route capture; routes now only synthetic virtual DNS `10.111.222.3/32` and optional `fd00::3/128`, with distinct local TUN addresses `10.111.222.1/32` and `fd00::2/128`.
  - Made explicit: `ipv6=false` + `allowFamily(AF_INET6)` and IPv4-address config requirement; MTU 1500 caps 1472/1452 B client UDP DNS (clamp EDNS, truncate RR-boundary `TC=1`); upstream TCP fallback vs unsupported client TCP/53 (dropped, timeout); Android Private DNS guidance/limitations; non-blocking TUN fd with poll/eventfd.
  - Updated O-3/O-5 revised text in `OWNER_DECISIONS.md` (pending owner re-confirmation), SI-17 and residual risks in `SECURITY.md`, and all affected design docs with `[VERIFIED PLATFORM]` vs `[UNVERIFIED]` device distinctions. No implementation, repo, keystore, APK, or dependency changes.
- **2026-12-31 (v2.2, owner sign-off and M0 documentation resolution)** — Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8; O-9/O-11 recorded as fixed; O-10/O-12 accepted (see `OWNER_DECISIONS.md` §3). Resolved O-7/ADR-007/T-1 by fixing `compileSdk`/`targetSdk 36` with no 35 fallback; finalized O-6 as canonical MIT with `Copyright (c) 2026 AetherDNS contributors` and no reference content reuse; clarified ADR-008 signing procedure (PKCS12 single password, M0 backup/restore verification, protected `release` environment, canonical 64-char lowercase hex fingerprint, ordering); pinned T-1 toolchains. Approved v2.1 technical baseline preserved unchanged.
- Amendments: change an ADR only by adding a superseding ADR (mark old `Superseded by ADR-0xx`) or a dated clarification that does not change the decision. Update `OWNER_DECISIONS.md`, all referencing docs, `README.md` consistency review, and this change log in the same change. Resolve technical opens by appending date, chosen option, evidence (CI run/benchmark), and ADR reference. Owner approvals are recorded in `OWNER_DECISIONS.md` §5 and reflected in ADR status.

---

## 6. Cross-document reference map

| ADR | Primary document(s) | Other references |
|---|---|---|
| 001 | `NETWORKING.md` §1/§16 | `ARCHITECTURE.md` §1.2/§12, `SECURITY.md` §4.2, `ROADMAP.md` M2 |
| 002 | `ARCHITECTURE.md` §3.3/§7 | `RUST_CORE.md` §1–§4, `ANDROID_INTEGRATION.md` §4 |
| 003 | `ANDROID_INTEGRATION.md` §5 | `RUST_CORE.md` §4.6/§6, `BUILD_AND_CI.md` §2/§4, `TESTING.md` §3.4 |
| 004 | `RUST_CORE.md` §5 | `ARCHITECTURE.md` §6/§7, `ANDROID_INTEGRATION.md` §2/§5.5/§5.8 |
| 005 | `NETWORKING.md` §8 | `RUST_CORE.md` §3/§4.5, `TESTING.md` §3.5 |
| 006 | `SECURITY.md` §6 | `ROADMAP.md` M1, `NETWORKING.md` §5, `ARCHITECTURE.md` §4/§8 |
| 007 | `ARCHITECTURE.md` §10 | `BUILD_AND_CI.md` §3, `ANDROID_INTEGRATION.md` §3 |
| 008 | `OWNER_DECISIONS.md` O-1/O-2, `BUILD_AND_CI.md` §9 | `SECURITY.md` §10, `ROADMAP.md` M0/M5 |
| 009 | `NETWORKING.md` §12 | `ARCHITECTURE.md` §4, `TESTING.md` §3.2 |
| 010 | `NETWORKING.md` §6/§14 | `RUST_CORE.md` §3/§4.4, `ROADMAP.md` M2–M3 |
| 011 | `SECURITY.md` §3 | `RUST_CORE.md` §3/§4.4, `BUILD_AND_CI.md` §4 |
| 012 | `ARCHITECTURE.md` §3.1 | `ANDROID_INTEGRATION.md` §1.1, `BUILD_AND_CI.md` §2/§5 |
| 013 | `ARCHITECTURE.md` §8 | `ANDROID_INTEGRATION.md` §1.4, `SECURITY.md` §5 |
| 014 | `ANDROID_INTEGRATION.md` §2.1/§2.5 | `SECURITY.md` §7, `TESTING.md` §8 |
| 015 | `BUILD_AND_CI.md` | `TESTING.md` §8, `SECURITY.md` §10 |
| 016 | `NETWORKING.md` §13 | `ROADMAP.md` M3, `TESTING.md` §5 |
| 017 | `OWNER_DECISIONS.md`, `ROADMAP.md` §"Not scheduled" | All docs' scope/limitations sections |
| 018 | `NETWORKING.md` §1/§3/§7/§12/§13/§15/§16 | `ANDROID_INTEGRATION.md` §2.3/§2.4/§2.6.1, `SECURITY.md` SI-17/§4.2/§12, `ARCHITECTURE.md` §1/§7/§10/§12, `RUST_CORE.md` §4.1/§4.2/§5, `TESTING.md` §3/§8, `ROADMAP.md` M0–M5, `OWNER_DECISIONS.md` O-3/O-5 |

`ANDROID_INTEGRATION.md` §2.2 cites ADR-004 for sticky/restore behavior; that policy is part of ADR-004 (runtime + service restore semantics) with detailed platform behavior in `ANDROID_INTEGRATION.md` §2.8.
