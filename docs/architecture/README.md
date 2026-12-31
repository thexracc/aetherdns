# AetherDNS — Architecture & Engineering Blueprint (Personal-Use Revision)

**Status:** APPROVED architecture baseline v2.2 — owner sign-off recorded 2026-12-31; **M0 implementation in progress** in `/data/data/com.termux/files/home/aetherdns`.
**Version:** 2.2 · **Date:** 2026-12-31 · **Design location:** `/data/data/com.termux/files/home/aetherdns-design/` (outside the reference repository; the reference repo was not modified).
**Inputs:** `AetherDNS-Phase0-Audit-Report.md`, direct re-verification of the reference source `DnsChanger/dnschanger-mobile` @ `74d7aa1`, and `NETWORK_ROUTING_REVIEW.md` (historical routing review, preserved unchanged).
**v2.2 sign-off:** The owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (`OWNER_DECISIONS.md` §3); resolved `compileSdk`/`targetSdk 36` with no silent 35 fallback, finalized MIT (`Copyright (c) 2026 AetherDNS contributors`, no reference content reuse), clarified ADR-008 signing procedure, and pinned T-1 toolchains. M0 authorized. Technical baseline unchanged from v2.1.
**v2.1 revision:** Applied `NETWORK_ROUTING_REVIEW.md` corrections: virtual-DNS-only routing (Alternative A; no resolver/fallback/curated routes or `curated-routes.json`); explicit IPv6 `allowFamily(AF_INET6)` semantics; MTU 1500 caps 1472/1452 B (not 4096); upstream TCP fallback vs unsupported client TCP/53 timeout; Android Private DNS guidance/limitations; non-blocking TUN fd with poll/eventfd. No implementation/device tests performed.
**Scope:** one owner, one Samsung Galaxy A22 (Android 13/API 33, arm64-v8a), phone-only Termux development, GitHub Actions builds/releases.

> **Baseline approved; M0 implementation has started** in `/data/data/com.termux/files/home/aetherdns` per `ROADMAP.md`. The reference repository remains untouched and no reference source is copied.

Labels used throughout: `[VERIFIED]` (checked against source, audit, or registry on 2026-12-31) · `[DECISION]` (design decision, see `DECISIONS.md`) · `[RECOMMENDATION]` (subject to owner approval) · `[ASSUMPTION]` (needs validation) · `[OPEN]` (unresolved).

---

## 1. Document index and reading order

| # | Document | What it answers |
|---|---|---|
| 1 | `README.md` (this file) | Scope, summary, approval gate, implementation order, consistency review |
| 2 | `OWNER_DECISIONS.md` | Canonical O-1..O-13 owner decisions with recommendation, consequences, reversibility, milestone, approval flag |
| 3 | `ARCHITECTURE.md` | Vision, principles, components, domain model, flows, state, threading, storage, UI/navigation, budgets, explicit limitations |
| 4 | `NETWORKING.md` | DNS-only routing and guarantees, packet lifecycle, validation, transports, shaping, cache, fixed limits, failure matrix, IPv4/IPv6, leaks, observability, engine config schema |
| 5 | `SECURITY.md` | Threat model, SI-01..SI-17 invariants, TLS/bootstrap, leak posture, storage, local preset/import trust, permissions, FFI safety, logging, supply chain, residual risks |
| 6 | `ANDROID_INTEGRATION.md` | Application layer, VpnService lifecycle, notifications/FGS, Android 13–16 behavior (API 33 tested), platform vs Rust split, FFI/JNI bridge, threading, shutdown |
| 7 | `RUST_CORE.md` | 3-crate workspace, dependency evaluation with verified versions, engine internals, FFI contract/JSON, runtime lifecycle, panic/resource policy |
| 8 | `BUILD_AND_CI.md` | Phone-only workflow, repo layout, toolchain matrix, arm64 native target, Gradle config, GitHub Actions CI/release, signing without a PC |
| 9 | `TESTING.md` | Rust/Kotlin/integration fixture tests, optional fuzz smoke, physical A22 checklist, security matrix, milestone gates, build/release verification |
| 10 | `ROADMAP.md` | Milestones M0–M5 with objective, components, dependencies, deliverables, acceptance, tests, risks; postponed/non-scheduled list |
| 11 | `DECISIONS.md` | Decision classification, ADR-001..ADR-018, technical opens T-1..T-5, assumptions, amendment protocol, cross-reference map |
| 12 | `NETWORK_ROUTING_REVIEW.md` | Historical routing/platform review (v2.1 input; unchanged) |

Reading order: `OWNER_DECISIONS` → `DECISIONS` (§1 classification, §3 open items) → `ARCHITECTURE` → `NETWORKING` → `SECURITY` → `ANDROID_INTEGRATION` → `RUST_CORE` → `BUILD_AND_CI` → `TESTING` → `ROADMAP`.

---

## 2. Executive architecture summary

AetherDNS is an independent native Android DNS changer built for personal use by its owner:

- **Kotlin + Jetpack Compose** for the app, navigation, state, persistence, permissions, and all Android platform integration.
- **Android `VpnService`** (Kotlin-owned) for consent, the TUN interface, foreground service/notification, network callbacks, revocation, and process-restore semantics.
- **Rust data plane** in 3 crates: `aetherdns-core` (`#![forbid(unsafe_code)]`; internal modules `proto`, `tun`, `transport`, `resolver`, `config`), `aetherdns-ffi` (`libaetherdns_core.so`; C ABI + thin JNI shim; only unsafe code), and `aetherdns-testkit` (dev-only fixtures).
- **2 Gradle modules:** `:app` (Android app: UI, service, data, native bridge, single manual `AppContainer` DI) and `:core` (pure Kotlin/JVM library: domain model, validation, state machine, error mapping, import/export schema helpers). No Hilt/Dagger/KSP/Koin.
- **GitHub Actions as the only build/sign/release environment**, with the phone as editor, git client, optional Rust unit-test host, and physical test device.

**In scope for v1 (M0–M5):** DNS-only split-tunnel mode with **virtual-DNS-only routes** (ADR-018/Alternative A): local TUN addresses `10.111.222.1/32` + `fd00::2/128` when `ipv6=true`; advertised synthetic virtual DNS `10.111.222.3` + `fd00::3`; routes **only** `10.111.222.3/32` + optional `fd00::3/128`; no resolver/fallback/bootstrap/curated routes, no default route, never `allowBypass()`; upstream sockets protected with `protect(fd)` and fail closed. `ipv6=false` means IPv4-only DNS interception with `allowFamily(AF_INET6)` so ordinary IPv6 app traffic is not blocked (IPv6 DNS not intercepted; config requires an IPv4 resolver address). MTU 1500 with no IP fragmentation: client UDP DNS input/reply caps are 1472 B IPv4 / 1452 B IPv6 with minimal headers (less with options/extension headers); EDNS advertised sizes are clamped and replies truncate at RR boundary with `TC=1`. Client TCP/53 is unsupported (packets to virtual DNS dropped without RST/ICMP; client times out). Protocol scope is exactly **`PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST only)**, built UDP (M2) → DoT and DoH (M3). Encrypted resolvers fail closed with bundled `webpki-roots` roots, strict hostname/SNI verification, and bootstrap IPs only (never system-resolve resolver hostnames while the VPN is active). M3 adds a bounded in-memory TTL/negative cache (`lru`, 8192 entries / 8 MiB), request coalescing on an in-flight key, deterministic ordered fallback (single primary + ≤ 4 manual fallbacks; no profiles/auto-select/health probes/circuit breaker), and internal TCP fallback for upstream UDP `TC=1` (distinct from the absent client-side TCP/53 listener). Lifecycle includes guarded `specialUse` + `vpn` foreground service, `onRevoke`, validated sticky/boot restore, 30 s unrecovered network failure → visible Error + stop, and local-only diagnostics. Storage is app-private with `allowBackup=false`, atomic `resolvers.json`, preferences DataStore, immutable `presets.json` (only bundled resolver asset), and Keystore AES-256-GCM `secrets.bin` for DoH path/userinfo tokens. UI has 3 bottom destinations (Dashboard, Resolvers, Settings), pushed Diagnostics/Logs/About/ResolverDetail/ResolverEditor, and **English + Persian (fa/RTL)** only. No telemetry/analytics/ads/accounts/cloud/crash upload or remote resolver catalog. Android Private DNS is OS-controlled: Automatic may interfere via TCP/853 to virtual DNS, strict hostname mode is unsupported/not intercepted, and guidance is to use Off or a tested mode.

**Explicitly not built (ADR-017/018):** `STRICT`/full-tunnel mode, userspace TCP/IP forwarding, resolver/curated IP route capture, client TCP/53 listener, DoQ/DoH3/DoH GET, per-app VPN, remote/signed resolver catalog/Ed25519, profiles/auto-select/EWMA/probes/circuit breaker, SPKI pinning, telemetry, iOS/UniFFI, Play/Myket/CafeBazaar/AAB/SBOM/emulator/cloud test matrices, Russian, legacy reference-app import adapter, Quick Settings tile, biometric app lock/`FLAG_SECURE`, DNSSEC validation, blocklists, DNS cookies, stale-while-revalidate, 0-RTT, self-test probe. Removed features have no config/enum/schema placeholders. Each is classified in `DECISIONS.md` §1 with a revisit trigger in `ROADMAP.md`.

**What it explicitly does not claim:** DNS-only mode is **not** complete DNS leak protection. It “intercepts DNS sent through Android's system resolver only”, never “blocks all DNS leaks” and never “common resolvers”. Apps hardcoding public resolver IPs or using app-embedded DoH/DoT/DoQ bypass it (non-DNS traffic to those IPs is outside the VPN and unaffected); Android Private DNS may override/bypass/fail the system path; client TCP/53 is not served and truncation above 1472/1452 B can trigger it; `ipv6=false` does not intercept IPv6 DNS; AetherDNS never claims to protect IPv6 application traffic; DNS is forwarded, not DNSSEC-validated; VPN-down leak prevention requires the OS always-on VPN + “Block connections without VPN” setting; Android 14–16 runtime behavior is designed/static-checked but not hardware-tested (only API 33 A22 is available). These limits are in `ARCHITECTURE.md` §12 and `NETWORKING.md` §16 and must appear in UI/release notes. Exact A22 behavior (Private DNS modes, virtual constants/collisions, `allowFamily`, TCP/53 timeout UX, protected-socket handover) is `[UNVERIFIED]` until M2/M4 device tests.

**Why this shape (v2.0 simplification):** the Phase 0 audit verified the reference is a compact proof of concept with a working UDP-only DNS-only VPN shell but no tests, hand-rolled Kotlin packet code, defective DoH/DoT (`protect` after connect, DoT without hostname verification/SNI), unsigned remote catalog, plaintext WebView storage with cloud backup, dead boot/auto-reconnect/language features, an Android-14-unsafe FGS type, and a build with a milestone Gradle wrapper and third-party Maven mirror. AetherDNS preserves the useful product ideas (one-tap connect, local resolver list, notification action, honest DNS-only routing) and redesigns security, lifecycle, persistence, and build layers. The v2.0 revision re-scoped the v1.0 baseline from a commercial/international multi-user product to one owner on one phone: Rust 7 crates → 3, Gradle 6 modules → 2, config schema simplified (no profiles/limits/trust/SPKI/`dohMethod`), cache library fixed to `lru`, catalog reduced to local presets + owner custom config, English + Persian only, GitHub Releases only, and emulator/cloud/SBOM/store scope removed.

---

## 3. Verified facts behind the design (re-checked 2026-12-31)

| Area | Finding |
|---|---|
| Reference core | No Rust/C/JNI/tests; ~600 lines of Kotlin VPN/DNS logic (`DnsVpnService.kt`), React/Capacitor WebView UI |
| Reference routing | `10.0.0.2/32`, `fd00::2/128`, per-server `/32`/`/128` routes, real servers also advertised as DNS servers, `allowBypass()`, no default route |
| Reference data path | UDP/53 only (TCP ignored); DoT ignores `domain` (no SNI/hostname verification); DoH/DoT call `protect()` after connect; DoH resolves URL via system DNS |
| Reference lifecycle | `connectedDevice` FGS type, `startForeground` outside try/catch, no `onRevoke`, exported BootReceiver reading wrong prefs and starting with no config extras |
| Reference storage/trust | WebView `localStorage`, `allowBackup=true`, unvalidated import, unsigned remote `servers_DB.json` (29 all-UDP entries incl. invalid/private/stale) |
| Reference build | Gradle 9.0-milestone-1 wrapper, AGP 8.2.1, `maven.myket.ir` listed first, tracked `local.properties`, signing env-null bug, corrupted MIT text |
| Android platform routing (design evidence, not device-tested) | `VpnService.Builder.addRoute` filters by destination IP prefix only; longest prefix wins; routes apply to all protocols/ports; `protect(fd)` bypasses VPN; missing family without `allowFamily` blocks that family; TUN fd from `establish()` is non-blocking by default; AOSP applies per-network Private DNS to VPN networks (`NETWORK_ROUTING_REVIEW.md`) |
| Device/CI environment | Android 13 (API 33) arm64 phone, 5.6 GB RAM (~2 GB available), ~50 GB free; Termux has `git` but no `rustc`, `cargo`, `java`, `gradle`, `gh`, `adb`, `sdkmanager`, `keytool`, `apksigner`; GitHub Actions release path already proven by the reference |
| Verified registry versions (2026-12-31) | Gradle 9.9.4; Kotlin 2.5.0; rustls 0.23.49; tokio-rustls 0.26.6; rustls-pki-types 1.16.0; webpki-roots 1.0.12; tokio 1.55.1; hickory-proto 0.26.4; jni 0.22.5; lru 0.19.3; cargo-ndk 4.1.2; h2 0.4.21; socket2 0.6.7; etherparse 0.21.2; serde 1.0.230; serde_json 1.0.158; rand 0.10.5; thiserror 2.0.28; url 2.5.9; idna 1.1.0; ipnet 2.12.3; tracing 0.1.45; tracing-subscriber 0.3.24; tokio-util 0.7.20; futures 0.3.34; rcgen 0.14.12; proptest 1.12.0 (see `RUST_CORE.md` §3) |
| Not verified | Exact AGP, Compose BOM, AndroidX, build-tools, NDK patch, and Rust stable versions (Google Maven unreachable from this environment); pinned at M0 (T-1) |

---

## 4. Major risks

Top risks (full register in `ROADMAP.md` §"Cross-milestone risk register"):

1. **DNS-only coverage is bounded** — only DNS via Android's system resolver (virtual DNS addresses) is targeted; hardcoded public-resolver traffic and app-embedded DoH/DoT/DoQ bypass, and Private DNS strict mode is not intercepted. Mitigation: virtual-DNS-only routes (no blackholing of resolver IPs), honest “system resolver only” copy/onboarding/FAQ, explicit limitations; no STRICT promise.
2. **Android 14–16 behavior is untested on hardware** — only the API 33 A22 is available. Mitigation: `specialUse` + `vpn` subtype, guarded `startForeground`, broad target 36 manifest, restore banner/reconcile, static checks and code review; explicit residual risk.
3. **A22/One UI VPN, battery, autostart, Private DNS, IPv6 `allowFamily`, and virtual/local address collision quirks** — mitigation: physical checklist (M2/M4), local diagnostics, Off/Automatic/strict behavior recording, route/constant verification, always-on guidance, no reliance on sticky restart; constants changeable only with contract/doc update if collision observed.
3b. **MTU/EDNS truncation and client TCP/53** — MTU 1500 caps replies at 1472/1452 B; truncation sets `TC=1`, but client TCP/53 to virtual DNS is dropped (timeout). Mitigation: upstream UDP `TC=1` recovered via protected internal TCP; documented limitation, measured frequency on A22; no client TCP listener in v1.
3c. **Non-blocking TUN reader/eventfd** — mitigation: poll-based reader/writer, borrowed-fd ownership tests, fault injection, deterministic 2 s stop.
4. **DoH bootstrap loops or protect ordering** (the reference's defects) — mitigation: protect-before-connect by construction plus recording-protector tests; bootstrap IPs only; no system resolution path in the engine.
5. **Rust/NDK/16 KB/crypto-provider build issues** — mitigation: M0 arm64 build spike, explicit linker flags and CI alignment assertion, isolated `ring` vs `aws-lc-rs` choice (T-2).
6. **JNI callback safety/attach bugs** — mitigation: tiny FFI surface (7 functions, 3 callbacks), panic containment, handle generation counters, host tests.
7. **Signing key loss / app identity** — mitigation: decide O-1 before M0, new PKCS12 keystore generated on phone, backup ×2, backup restore drill, CI fingerprint gate; document no in-place upgrade from the reference app.
8. **Blocking of DoT/DoH on some networks** — mitigation: owner-configured resolver list and explicit UDP fallback policy (plaintext status shown); no circumvention promises.
9. **Phone-only debugging limits** — mitigation: in-app diagnostic ring/export, CI artifacts with unstripped symbols, optional wireless adb.
10. **Scope creep** — mitigation: explicit non-goals/postponed table (ADR-017), M0–M5 roadmap, new ADR required to add scope.
11. **Supply chain** — mitigation: SHA-pinned actions, committed lockfiles, Gradle wrapper checksum, no third-party Maven mirrors, release manifest + checksums, license check; optional `cargo-deny`/verification metadata if cheap.
12. **Preset staleness/inaccuracy** — small owner-reviewed preset list, edit repo + release; factual names; no unlicensed logos.

---

## 5. Owner decisions (approved/confirmed 2026-12-31)

Canonical details, consequences, reversibility, and milestone mapping are in **`OWNER_DECISIONS.md`**. Summary (must agree with that file and `DECISIONS.md` §3.1):

**Previously blocking approvals — now APPROVED 2026-12-31:**

| ID | Decision | Recommendation | Why M0 needs it |
|---|---|---|---|
| O-1 | Application identity + signing key | New `app.aetherdns` + new PKCS12 RSA-4096 keystore alias `aetherdns-release`, validity 10000 days, generated on phone, backed up twice; debug suffix `.debug`; do not reuse `com.dnschanger.app`/`CN=dns` | Irreversible after first release; M0 generates keystore/secrets/records fingerprint |
| O-2 | Distribution + repository visibility | GitHub Releases only with signed `arm64-v8a` APK + `SHA256SUMS` + `release-manifest.json`; no Play/Myket/CafeBazaar/AAB/Play App Signing; private/public repo visibility owner choice | M0 creates repo, CI secrets, and release pipeline; visibility/licensing effects |
| O-6 | License | Canonical MIT, `Copyright (c) 2026 AetherDNS contributors`; no reference content reused; never copy corrupted reference LICENSE | **APPROVED** |
| O-13 | Upstream relationship, naming, attribution | Independent repo `aetherdns`, no code fork, AetherDNS name; reference only product/audit input; manual re-entry of resolvers | M0 creates repo/name/license/README |

**Previously pending confirmations — now CONFIRMED 2026-12-31:**

| ID | Decision | Recommendation | Confirm by |
|---|---|---|---|
| O-3 | Leak-protection scope | **Revised v2.1:** DNS-only split tunnel with **virtual-DNS-only routes** (`10.111.222.3/32`, optional `fd00::3/128`; distinct local TUN `10.111.222.1/32`, `fd00::2/128`); no resolver/fallback/curated routes, no STRICT/full-tunnel; `ipv6=false` calls `allowFamily(AF_INET6)`; copy says “intercepts DNS sent through Android's system resolver only”; MTU 1500 → 1472/1452 B caps; client TCP/53 timeout limitation; Android Private DNS limits | **Confirm revised v2.1 text before M0** |
| O-4 | Protocol scope | `PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST); UDP M2, DoT+DoH M3; no DoQ/DoH3/GET; encrypted fail closed; internal TCP fallback included (upstream TC only) | M0 baseline / M2–M3 |
| O-5 | Resolver catalog | **Revised v2.1:** local owner-controlled immutable `presets.json` + custom `resolvers.json` (≤ 64); no remote/signed catalog/Ed25519; **no curated route asset** (`curated-routes.json` removed) | M1 content (re-confirm before M0/M1) |
| O-7 | Minimum API | `minSdk 33`, `compileSdk 36`, `targetSdk 36`; **no silent 35 fallback** | **CONFIRMED** |
| O-8 | Languages | English + Persian (fa/RTL) only; in-app switch; no Russian | M1 strings |

**Fixed/technical (no separate owner approval needed):** O-9 no telemetry/analytics/ads/accounts/cloud/crash upload (local diagnostics only); O-10 C ABI + thin JNI shim, 3 callbacks, no UniFFI; O-11 Android-only, no iOS; O-12 A22 API 33 only for physical testing, CI runs Rust/JVM unit tests and builds the APK, no emulator/cloud matrix. O-10/O-12 can be overridden in design but are not approval-blocking.

**Technical `[OPEN]` items (T-1..T-5 in `DECISIONS.md` §3.2), resolved during implementation:**
- T-1: **RESOLVED 2026-12-31** — Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, AndroidX pins, build-tools 36.0.0, NDK 28.2.13676358, Rust stable 1.101.0, cargo-ndk 4.1.2 (see `BUILD_AND_CI.md` §3). If SDK 36 is unavailable, stop and report; no 35 fallback.
- T-2: rustls crypto provider `ring` vs `aws-lc-rs` — M0/M3 spike, `ring` preferred if arm64 + 16 KB alignment pass; dependency-only switch.
- T-3: `hickory-proto` wrapper vs minimal own codec — M2/M3 spike with property tests; wrapper default.
- T-4: exact initial presets (`presets.json` only; no route list in v2.1) — M1 owner-reviewed static list.
- T-5: internal TCP fallback timeout details — M3 defaults per docs, revisit only if fixtures show issues.

**Approval record:** all blocking approvals and confirmations were recorded by the owner on 2026-12-31 in `OWNER_DECISIONS.md` §3; ADR-001..ADR-018 accepted as the approved baseline; M0 authorized and in progress. Any future scope-expanding override (STRICT/DoQ/resolver-route capture) requires a new ADR and roadmap re-baseline.

---

## 6. Recommended implementation order

Baseline approved; follow `ROADMAP.md` starting with M0:

| Milestone | Outcome (each ends with an installable CI artifact and the required tests) |
|---|---|
| **M0** | Blocking owner approvals + **revised v2.1 O-3/O-5 confirmations** recorded; independent repo `aetherdns`; CI/release skeleton; pinned toolchains (T-1); release keystore generated/backed up/secrets configured/fingerprint recorded; frozen config/stats/FFI/error contracts + shared TUN constants; signed `v0.0.x` dry-run prerelease using real release key; FFI smoke on A22; static asset placeholder (`presets.json` only) validated |
| **M1** | Native Compose app shell + data layer (`:app`, `:core`): local presets + custom resolvers (no profiles), import/export with redaction, settings, onboarding, English + Persian RTL, 3 bottom destinations, `presets.json` only (no route asset); builder contract tests; **no VPN yet** |
| **M2** | Rust workspace + 3 crates + UDP engine, poll-based TUN codec, C ABI/JNI; `VpnService` lifecycle, FGS/notification, consent, connect/disconnect, diagnostics stats; **virtual-DNS-only routes** (`10.111.222.3/32`, optional `fd00::3/128`; `allowFamily(AF_INET6)` when `ipv6=false`; no resolver/curated routes), 1472/1452 caps, no cache/coalescing; **first real VPN build; physical A22 gate** (routes/collision/IPv6/Private DNS baseline) |
| **M3** | DoT + DoH fail-closed transports (strict hostname/SNI, bundled roots, bootstrap IPs, `protect` before connect), cache/coalescing (`lru`, TTL/negative rules), full shaping/truncation at 1472/1452 caps, internal TCP fallback for upstream `TC=1` (client TCP/53 still dropped/timeout), deterministic failover, real-query latency; **wrong-host rejection proven on A22** |
| **M4** | Lifecycle/recovery hardening: network callbacks/reconnect/30 s failure policy, `onRevoke`, validated restore/boot/process-death banner, Private DNS/always-on guidance, diagnostic ring/redacted SAF export, advanced settings, Android 13–16 design compliance (API 33 tested; 14–16 static/code review) |
| **M5** | Practical UI completion, accessibility/RTL, docs/FAQ/limitations, tests/soak, release engineering (R8 keep rules, checksums/manifest, backup drill), full A22 checklist, **v1.0.0 signed arm64 APK on GitHub Releases** |

Order rationale: contracts/pipeline first (M0) so Kotlin and Rust share one schema; app/data layer (M1) before VPN UI needs persistence; UDP-only engine (M2) proves packet/lifecycle boundary with the smallest protocol surface; encryption + cache (M3) on a working packet path; lifecycle/recovery hardening (M4) under real network conditions; UI/tests/release (M5) last. Removed/postponed items never block M0–M5.

---

## 7. Architecture consistency review (v2.1)

Cross-document audit performed on 2026-12-31 after applying `NETWORK_ROUTING_REVIEW.md` corrections. Canonical values are defined once and referenced everywhere. The v2.0 review below is retained; v2.1 supersedes its routing/IPv6/MTU/asset entries.

| Canonical item | Value used consistently | Defined in | Checked in |
|---|---|---|---|
| Application ID / namespace | `app.aetherdns` (debug suffix `.debug`) | `OWNER_DECISIONS.md` O-1, ADR-008 (`DECISIONS.md`) | `ANDROID_INTEGRATION`, `BUILD_AND_CI` §5/§9, `SECURITY` §5.1 |
| `minSdk` / `compileSdk` / `targetSdk` | 33 / 36 / 36 | ADR-007, `ARCHITECTURE` §10 | `BUILD_AND_CI` §3/§5, `ANDROID_INTEGRATION` §3, `TESTING` §7 |
| Protocols | `PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST only); no `DOQ`/DoH3/GET | ADR-010, `ARCHITECTURE` §4, O-4 | `NETWORKING` §6, `RUST_CORE` §3/§6, `ROADMAP` M2/M3 |
| Routing modes | Virtual-DNS-only split tunnel; routes only `10.111.222.3/32` + optional `fd00::3/128`; local TUN `10.111.222.1/32`, `fd00::2/128`; no resolver/fallback/curated/default routes, no `allowBypass`; `allowFamily(AF_INET6)` when `ipv6=false`; no `STRICT`/RoutingMode field | ADR-001/017/**018**, O-3 | `NETWORKING` §1/§16, `ANDROID_INTEGRATION` §2.3/§2.4, `SECURITY` SI-17, `ROADMAP` M2 |
| FGS type | `specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE="vpn"` | ADR-014, `ANDROID_INTEGRATION` §2.1 | `SECURITY` §7, `BUILD_AND_CI` manifest notes, `TESTING` §8 |
| Gradle modules | `:app`, `:core` (no Hilt/KSP/Koin) | ADR-012, `ARCHITECTURE` §3.1 | `BUILD_AND_CI` §2/§5, `ANDROID_INTEGRATION` §1.1, `TESTING` §6 |
| Rust crates | `aetherdns-core` (modules `proto`, `tun`, `transport`, `resolver`, `config`), `aetherdns-ffi`, `aetherdns-testkit` | ADR-002, `ARCHITECTURE` §3.2, `RUST_CORE` §2 | `ANDROID_INTEGRATION` §4/§5, `TESTING`, `ROADMAP`, `BUILD_AND_CI` §2 |
| FFI surface | 7 JNI functions (`nativeCreate/Start/Stop/Destroy/GetStats/GetLastError/OnNetworkChanged`), 3 callbacks (`protect_socket`, `on_state`, `on_log`), C ABI `aether_engine_*` + `aether_free_string` | ADR-003, `ANDROID_INTEGRATION` §5.3 | `RUST_CORE` §4.6/§6, `TESTING` §3.5, `ROADMAP` M0 |
| Native library | `libaetherdns_core.so`, loaded as `aetherdns_core`, packaged only in `arm64-v8a` | `RUST_CORE` §4.6, `ANDROID_INTEGRATION` §5.3 | `BUILD_AND_CI` §4, `TESTING` §9 |
| FFI result codes | 0 OK, 1 INVALID_CONFIG, 2 ALREADY_RUNNING, 3 NOT_RUNNING, 4 TUN_IO, 5 RUNTIME, 6 PANIC, 7 PROTECT_FAILED, 8 RESOURCE_EXHAUSTED, 9 UNSUPPORTED | `ANDROID_INTEGRATION` §5.6 | `RUST_CORE` §6.3, `TESTING` §3.5 |
| Engine states | 0 Created, 1 Starting, 2 Ready, 3 Degraded, 4 Stopped, 5 Fatal | `ARCHITECTURE` §6.2 | `ANDROID_INTEGRATION` §5.3, `RUST_CORE` §4.6/§6.3 |
| UI error codes | `PERMISSION_DENIED, CONFIG_INVALID, ENGINE_START_FAILED, TUN_ESTABLISH_FAILED, PROTECT_FAILED, UPSTREAM_UNAVAILABLE, UPSTREAM_TLS, RESOURCE_EXHAUSTED, INTERNAL` | `ARCHITECTURE` §4 | `ANDROID_INTEGRATION` §5.6, `TESTING` §6.1 |
| Config schema | `schema: 1`, camelCase, unknown fields rejected; top-level `schema`, `ipv6`, `primary`, `fallbacks[]` (0..4); resolver `id`, `protocol`, `host?`, `port?`, `dohPath?`, `addresses[]`, `localResolver?`; `ipv6=false` requires ≥1 IPv4 address per resolver; `localResolver` never creates routes | `NETWORKING` §18, `RUST_CORE` §6.1 | `ARCHITECTURE` §4, `ANDROID_INTEGRATION` §1.4/§5.4, `TESTING` §3.3 |
| Limits | fixed constants: MTU 1500; client UDP DNS input/reply caps 1472 B IPv4 / 1452 B IPv6 (minimal headers; less with options/extensions; EDNS clamped); upstream EDNS 1232 (4096 receive buffer); upstream TCP/DoT/DoH message 65535; 1024 global / 256 per-upstream in-flight; 2048 queues; 8192 entries / 8 MiB cache; 6 s total deadline; 2.5 s attempt; 24 h TTL cap; 1 h negative cap | `NETWORKING` §9/§11, `RUST_CORE` §6.1 | `TESTING` §3.4, `ROADMAP` M2/M3 |
| IPv6 toggle | `ipv6=true` dual-stack virtual DNS; `ipv6=false` IPv4-only DNS interception + `allowFamily(AF_INET6)`; IPv6 DNS not intercepted; no claim of IPv6 app-traffic protection | ADR-009/018, `NETWORKING` §12 | `ANDROID_INTEGRATION` §2.11, `SECURITY` §4.2/§12, `TESTING` §7, `ROADMAP` M2/M4 |
| TCP semantics | Upstream UDP `TC=1` → protected internal TCP/53 fallback (M3); client TCP/53 to virtual DNS dropped (no RST/ICMP) and times out | ADR-016/018, `NETWORKING` §13 | `RUST_CORE` §4.2–4.3, `SECURITY` §4.2, `TESTING` §3.2/§5/§7 |
| Private DNS | OS-controlled; Automatic may DoT to virtual DNS (TCP dropped; fallback/failure platform-dependent); strict unsupported/not intercepted; best-effort warning + Off/tested-mode guidance | `NETWORKING` §15, `ANDROID_INTEGRATION` §2.6.1 | `SECURITY` §4.2/§12, `TESTING` §7/M4, `ROADMAP` M4/M5 |
| TLS | rustls 0.23.49 + tokio-rustls 0.26.6 + rustls-pki-types 1.16.0 + webpki-roots 1.0.12; TLS 1.2+; strict hostname/SNI; bootstrap IPs only; no user CAs; no SPKI pins; provider T-2 | ADR-011, `SECURITY` §3 | `RUST_CORE` §3/§4.3, `NETWORKING` §6.3/§6.4, `TESTING` §8 |
| Cache | in-memory, per-engine, key includes DO/CD, TTL 0 not cached, negative only SOA, excludes TC/SERVFAIL/REFUSED/FORMERR/NOTIMP, LRU 8192/8 MiB via `lru` 0.19.3, coalescing; M3 | ADR-005, `NETWORKING` §8 | `RUST_CORE` §4.4, `TESTING` §3.4, `ROADMAP` M3 |
| Storage | Preferences DataStore settings; atomic `resolvers.json` (schema_version 1); immutable asset `presets.json` only (no route asset); private `service_state` SharedPreferences; `secrets.bin` Keystore AES-256-GCM; backup disabled; SAF export/import redacted | ADR-013/018, `ARCHITECTURE` §8 | `ANDROID_INTEGRATION` §1.4, `SECURITY` §5/§6, `BUILD_AND_CI` §5 |
| UI / navigation | 3 bottom destinations Dashboard/Resolvers/Settings; pushed Diagnostics/Logs/About/ResolverDetail/ResolverEditor; no Profiles | `ARCHITECTURE` §9, `ANDROID_INTEGRATION` §1.2 | `TESTING` §6, `ROADMAP` M1/M5 |
| Languages | English + Persian (`fa`, RTL) only | O-8 | `ARCHITECTURE` §9, `ANDROID_INTEGRATION` §1.2, `TESTING` §6.1/§7, `ROADMAP` M1/M5 |
| Milestones | **M0–M5** only (bootstrap → app shell/resolvers → UDP VPN → DoT+DoH+cache/coalescing+TCP fallback → lifecycle/recovery/diagnostics → UI/tests/release v1.0.0); no M6/M7 | `ROADMAP.md` | All docs; postponed list in `ROADMAP.md` |
| ADR references | ADR-001..018 all exist; ADR-017 records non-goals; ADR-018 records routing correction; `OWNER_DECISIONS.md` canonical for O-1..O-13 | `DECISIONS.md` | Reference map `DECISIONS.md` §6 |
| Invariants | SI-01..SI-17 (SI-09 local resolver content, SI-14 no telemetry, SI-16 dependency/release integrity, SI-17 virtual-DNS-only routing/TUN filtering) | `SECURITY.md` §2 | `TESTING.md` §8, `ROADMAP.md` acceptance, `RUST_CORE`/`ANDROID_INTEGRATION` |
| Versions cited | Rust crates, Gradle 9.9.4, Kotlin 2.5.0, cargo-ndk 4.1.2 match live registry checks on 2026-12-31; AGP/Compose/AndroidX/build-tools/NDK/Rust stable explicitly `[OPEN]` T-1 | `RUST_CORE` §3, `BUILD_AND_CI` §3 | Cross-checked against registry query output |
| Verified reference defects | Routing/`allowBypass`, UDP-only, DoH/DoT late protect, DoT unused domain, BootReceiver prefs/no extras, manifest FGS/receiver/permissions, Gradle milestone wrapper, myket mirror, corrupted LICENSE | Phase 0 audit | Re-read from reference source on 2026-12-31 (`DECISIONS.md` §4) |

**Issues found/resolved during consistency review (v2.0):**

1. **Milestone numbering drift.** Earlier drafts mixed M0–M7 with M0–M5 and placed cache at M5 while ADR-010 split DoH into M4. Resolved: single scheme **M0–M5** everywhere; protocols M2 UDP, M3 DoT+DoH; cache/coalescing/internal TCP fallback M3; lifecycle M4; UI/tests/release M5; no M6/M7 (postponed items are a table in `ROADMAP.md`, not milestones).
2. **Config example vs Rust structs vs removed fields.** Simplified to `schema`, `ipv6`, `primary`, `fallbacks[]` with resolver `id`, `protocol`, `host?`, `port?`, `dohPath?`, `addresses[]`, `localResolver?`; no `limits`, `trust`, `spkiPins`, `routingMode`, `autoSelect`, `dohMethod`, profiles; `RUST_CORE` serde defaults make the `NETWORKING` example valid; unknown fields rejected.
3. **DoH token storage.** Resolved: encrypted in `SecretStore`; decrypted only at service start into in-memory config `dohPath`; never persisted/logged/exported by Rust or Kotlin defaults; redacted from diagnostics/export.
4. **M2 scope drift.** M2 has no cache/coalescing/DoT/DoH/TCP fallback; those start in M3 with tests; M2 acceptance doesn't depend on them.
5. **Release dry-run wording vs SI-13.** M0 dry run must use the real release keystore on a `v0.0.x` prerelease (never debug-signed, never v1).
6. **Signing fingerprint reference.** Release certificate SHA-256 is `a2a4547e41fa9be786d3a8cd759e5be9a7ebfc845ec6dfc7d45321ff150a8d0d` (recorded in `BUILD_AND_CI.md` §9 and `SECURITY.md`), with a CI gate comparing normalized keystore/APK signer fingerprints to `AETHERDNS_CERT_SHA256`; signing credentials live only in the protected `release` environment.
7. **Toolchain versions.** M0 pins recorded in `BUILD_AND_CI.md` §3 from registry metadata on 2026-12-31; CI validates actual installation of SDK 36, build-tools 36.0.0, NDK 28.2.13676358, and Rust 1.101.0.
8. **ADR-004 covers runtime lifecycle + service restore**; `DECISIONS.md` §6 maps it. No conflict.
9. **Naming consistency.** Protocol enum value is `PLAIN_UDP`, prose says “plain UDP”.
10. **Free-string symbol and engine version.** C ABI symbol is `aether_free_string` (not `aetherdns_free_string`); stats JSON includes `engineVersion`; no `nativeVersion` function exists; M0 smoke uses `nativeCreate` → `nativeGetStats` → `nativeDestroy` within the 7-function contract.
11. **Personal-scope reconciliation.** Removed STRICT/DoQ/DoH3/GET, client TCP/53 listener, remote/signed catalog/Ed25519/catalog crate, profiles/auto-select/health probes/circuit breaker, SPKI pins, telemetry, iOS/UniFFI, Play/Myket/AAB/SBOM/emulator/cloud test matrices, Russian, legacy import adapter, Quick Settings/biometric/DNSSEC/blocklists/cookies/stale/0-RTT; collapsed 7→3 Rust crates and 6→2 Gradle modules; localized assets/storage/UI consistently (`presets.json`, `resolvers.json`, 3 bottom destinations; the v2.0 `curated-routes.json` asset was subsequently removed in v2.1/ADR-018); updated SI-09/SI-14/SI-15/SI-16 and `TESTING.md` accordingly; `OWNER_DECISIONS.md` is canonical for O-1..O-13.
12. **`ANDROID_INTEGRATION` sticky/restore and `SECURITY` FGS wording** aligned with ADR-004/ADR-014 and API 33-only hardware testing.

**v2.1 issues found/resolved by the routing review (2026-12-31):**

13. **Resolver/curated routes blackholed non-DNS traffic.** Resolved via Alternative A/ADR-018: routes only synthetic virtual DNS (`10.111.222.3/32`, optional `fd00::3/128`); removed `curated-routes.json`, active/fallback resolver routes, and `localResolver` route capture; upstream sockets remain `protect(fd)` fail-closed.
14. **Same address for local TUN and virtual DNS (`10.0.0.2`/`fd00::2`) + collision risk.** Resolved to distinct constants: local `10.111.222.1/32`, `fd00::2/128`; virtual DNS `10.111.222.3`, `fd00::3`; A22 collision/route verification is an M2/M4 device open.
15. **`ipv6=false` could block all IPv6 traffic.** Resolved: call `allowFamily(AF_INET6)`, omit IPv6 DNS/route; IPv6 DNS not intercepted; config requires ≥1 IPv4 address per resolver; no IPv6 app-traffic protection claim.
16. **MTU 1500/no-fragment vs 4096 EDNS contradiction.** Resolved: client UDP DNS caps 1472/1452 B (minimal headers; less with options/extensions); EDNS clamped; RR-boundary truncation `TC=1`; >cap/fragments rejected; upstream EDNS 1232 unchanged.
17. **Client TCP/53 vs upstream TCP fallback ambiguity.** Resolved: upstream `TC=1` internal TCP fallback included (M3); client TCP/53 to virtual DNS reaches TUN, dropped as non-UDP without RST/ICMP, client times out; documented/counted/measured.
18. **Private DNS only a warning.** Resolved: documented AOSP per-network behavior, Automatic vs strict outcomes, A22 verification plan, user guidance (Off or tested mode), advisory-only warning, no DoT/DoH interception promise.
19. **TUN reader blocking-mode contradiction.** Resolved: `establish()` fd non-blocking; Rust reader polls fd + eventfd, handles `EAGAIN`; writer polls writable on `EAGAIN`; no `setBlocking(true)`; FFI contract unchanged in shape.
20. **O-3/O-5 and copy/asset scope.** Resolved: revised O-3/O-5 text in `OWNER_DECISIONS.md`/`DECISIONS.md`/`README`; removed curated asset from ROADMAP/BUILD/TESTING; owner re-confirmation required before M0. `NETWORK_ROUTING_REVIEW.md` preserved unchanged.

**Residual items intentionally not “resolved” here:** technical opens T-2..T-5, the M0 fingerprint, all `[ASSUMPTION]` in `DECISIONS.md` §3.3, and A22-specific `[OPEN]`/`[UNVERIFIED]` behavior (Private DNS modes, virtual-constant collision, `allowFamily` IPv6 fall-through, IPv6-only/NAT64, protected-socket handover, client TCP/53 timeout UX). No physical-device tests have been run; these are carried by the roadmap and must be validated or explicitly accepted before the milestone/release that depends on them.

---

## 8. Approval gate (satisfied 2026-12-31)

1. Owner approved O-1, O-2, O-6, O-13 and confirmed O-3, O-4, O-5, O-7, O-8 in `OWNER_DECISIONS.md`.
2. ADR-001..ADR-018 accepted as the personal-use design baseline.
3. M0 authorized and started in `/data/data/com.termux/files/home/aetherdns`.

The reference repository remains untouched. No reference source, assets, or license text are copied.
