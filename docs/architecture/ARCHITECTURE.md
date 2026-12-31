# AetherDNS — System Architecture (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Scope:** One owner, Samsung Galaxy A22 (Android 13 / API 33, arm64), phone-only Termux development, GitHub Actions builds. Independent Android app, not a fork.
**Depends on:** `OWNER_DECISIONS.md` (O-1..O-13), `DECISIONS.md` (ADRs including ADR-018), `NETWORKING.md`, `SECURITY.md`, `ANDROID_INTEGRATION.md`, `RUST_CORE.md`, `BUILD_AND_CI.md`, `TESTING.md`, `ROADMAP.md`.
**Grounding:** Phase 0 audit and verified reference source @ `74d7aa1` (read-only); Android platform verification and routing corrections recorded in `NETWORK_ROUTING_REVIEW.md` (historical review record). M0 implementation has started in `/data/data/com.termux/files/home/aetherdns`.
**v2.2 sign-off:** Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3); `compileSdk`/`targetSdk 36` fixed with no 35 fallback; canonical MIT copyright line `Copyright (c) 2026 AetherDNS contributors`; ADR-008 signing procedure clarified. Technical baseline unchanged.
**v2.1 revision:** Applied the routing review: virtual-DNS-only routes (no resolver/fallback/curated routes), explicit IPv6 `allowFamily` semantics, MTU-derived EDNS limits (1472/1452), client TCP/53 vs upstream TCP fallback distinction, Private DNS limitations, and TUN packet/blocking-mode clarity.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Vision and principles

### 1.1 Purpose

AetherDNS is a **personal Android DNS changer** that routes the phone's DNS through a resolver the owner chooses — plain UDP, DNS-over-TLS, or DNS-over-HTTPS — with correct VPN lifecycle, secure TLS, safe local config, caching, and dependable signed APK releases built entirely from GitHub Actions. It exists to replace a reference proof-of-concept whose encrypted transports, lifecycle, storage, catalog, and build were defective.

### 1.2 Principles

1. **One owner, one phone.** Every feature must earn its maintenance cost for a single Galaxy A22 on Android 13. No commercial/multi-user/international scope.
2. **Honest security.** The DNS-only VPN routes only synthetic virtual DNS addresses and aims to capture DNS sent through Android's system resolver; it does **not** capture hardcoded public resolver queries or app-embedded DoH/DoT/DoQ, and it is **not** leak-proof. No UI or release claim may say "blocks all DNS leaks" or "captures common resolvers".
3. **Correctness over feature count.** `protect(fd)` before connect, strict TLS hostname verification, response validation, bounded resources, deterministic stop, and validated restore are non-negotiable.
4. **Phone-only workflow.** Termux edits git; GitHub Actions builds/tests/signs/releases; the owner installs CI APKs and runs a physical checklist on the A22.
5. **Local-first privacy.** No telemetry, analytics, ads, accounts, cloud sync, or remote catalog. Config and diagnostics stay on-device unless the owner explicitly exports.
6. **Small, inspectable codebase.** Two Gradle modules, three Rust crates, standard Android/Rust libraries, manual dependency injection, no code generation frameworks.
7. **Simplification is explicit.** Removed features are recorded in `DECISIONS.md` §1 and ADR-017, not silently kept as dead code or empty placeholders.

### 1.3 Non-goals (v1 and not scheduled)

- Full-tunnel `STRICT` mode, userspace TCP/IP forwarding, resolver/curated IP route capture; client TCP/53 listener.
- DoQ, DoH/3, DoH GET.
- Remote/signed resolver catalog, Ed25519 keys, runtime catalog updates.
- Per-app VPN, profiles, auto-select/health probes, SPKI pins, DNSSEC validation, blocklists, query analytics, stale serving, DNS cookies.
- iOS/cross-platform clients, UniFFI.
- Google Play/Myket distribution, AAB, telemetry/crash reporting, accounts/cloud sync, extra languages (only English + Persian).
- WebView/Capacitor UI, reference source code, or reference remote database.

---

## 2. System context

```
Owner (Galaxy A22, Android 13)
   │ UI / consent / settings
   ▼
AetherDNS app (:app Compose UI + ViewModels + repositories + VpnService)
   │ VpnService.Builder / TUN fd / protect(fd) callback
   ▼
AetherDNS service (foreground, specialUse+vpn subtype, notification)
   │ JNI: 7 native functions + 3 callbacks (JSON config/stats)
   ▼
libaetherdns_core.so (aetherdns-core + aetherdns-ffi)
   │ protected sockets (UDP/TCP/TLS/HTTP2)
   ▼
Chosen resolver(s): PLAIN_UDP / DOT / DOH
   ▲
GitHub Actions: builds, tests, signs APK; GitHub Releases/CI artifacts → owner installs on phone
```

Android's `VpnService` owns the TUN interface. AetherDNS runs the VPN in the **same process** as the UI (no `android:process`), sharing state through `VpnController`; process death is handled by persisted state and restore/reconcile, not cross-process RPC.

---

## 3. Component architecture

### 3.1 Android modules (Gradle) — `[DECISION]` ADR-012

```
:app  (Android application)
 ├─ app.aetherdns.AetherApp / AppContainer (manual DI)
 ├─ app.aetherdns.ui        Compose theme, navigation, screens, ViewModels
 ├─ app.aetherdns.data      DataStore settings, resolvers.json, SecretStore, presets asset, import/export, diagnostics repository
 ├─ app.aetherdns.vpn       AetherVpnService, VpnController, VpnStateMachine (uses :core), notification, BootReceiver, network callbacks
 └─ app.aetherdns.native    NativeBridge external declarations + NativeEngine wrapper (only FFI callers)

:core (pure Kotlin JVM library; no Android imports)
 └─ model/validation: Resolver, DnsProtocol (PLAIN_UDP/DOT/DOH), VpnState, AetherError/AetherErrorCode,
    validation rules, import/export schema helpers, ErrorMapper mappings
```

Rules: `:core` has no Android imports and is tested on plain JVM; `:app` depends on `:core`; no other Gradle modules without a demonstrated need and an ADR. No Hilt/Dagger/KSP/Koin; `AppContainer` is the single wiring file.

### 3.2 Rust workspace — `[DECISION]` ADR-002

```
rust/
├── crates/aetherdns-core/     lib, #![forbid(unsafe_code)]
│   ├── proto/                 DNS parse/validate/shape/cache key
│   ├── tun/                   IPv4/IPv6+UDP codec, TUN reader/writer, bounded queues
│   ├── transport/             ProtectedSocketFactory; UDP + internal TCP fallback; DoT; DoH
│   ├── resolver/              engine pipeline, cache (lru), coalescing, failover, fixed limits, stats
│   └── config/                EngineConfig schema 1 validation
├── crates/aetherdns-ffi/      cdylib `aetherdns_core`: C ABI + thin JNI shim; only crate with unsafe
├── crates/aetherdns-testkit/  dev-only fixtures (UDP/TCP/DoT/DoH servers, recording protector, certs, fake TUN)
└── fuzz/                      cargo-fuzz targets (dns_query, dns_response, tun_packet, config_json)
```

Dependency direction inside `aetherdns-core`: `proto` ← `transport` ← `resolver`; `tun` ← `resolver`/`ffi`; `config` consumed by `resolver`/`ffi`. No catalog/signature crate. `aetherdns-testkit` is never a normal dependency; test trust roots never reachable through production config.

### 3.3 Responsibility split

| Concern | Owner |
|---|---|
| UI, navigation, state presentation, localization | Kotlin `:app` (Compose) |
| Resolver model, validation, import/export schema, error codes | Kotlin `:core` (mirrors Rust config rules) |
| Persistence, secrets, SAF import/export, backup exclusion | Kotlin `:app` |
| VpnService consent, Builder, TUN fd lifetime, FGS/notification, boot, network callbacks, `protect(fd)` | Kotlin `:app` |
| IP/UDP packet parse/build, DNS wire validation/shaping, transports, TLS, cache, coalescing, failover, limits, stats | Rust `aetherdns-core` |
| FFI handle table, JNI attach/callbacks, panic containment | Rust `aetherdns-ffi` |
| Build/sign/release | GitHub Actions (`BUILD_AND_CI.md`) |

No per-query JNI. Config crosses as validated JSON once per start; stats are polled at 1 Hz only while a screen is visible; logs/state use three callbacks (`protect_socket`, `on_state`, `on_log`).

---

## 4. Canonical domain model

### 4.1 Kotlin (`:core`)

```kotlin
enum class DnsProtocol { PLAIN_UDP, DOT, DOH }

enum class ResolverSource { PRESET, CUSTOM }

data class Resolver(
  val id: String,                 // [a-z0-9._-]{1,64}, unique
  val name: String,               // display label, <= 64 chars
  val protocol: DnsProtocol,
  val host: String?,              // null for PLAIN_UDP; required for DOT/DOH (ASCII/punycode)
  val port: Int?,                 // default: 53 UDP, 853 DoT, 443 DoH
  val addresses: List<String>,    // IPs: PLAIN_UDP upstreams; DOT/DOH bootstrap/connect IPs (1..8)
  val dohPath: String?,           // DOH only: starts '/', length <= 2048, no fragment; may hold secret token (in-memory only)
  val localResolver: Boolean = false, // permits RFC1918/ULA addresses with warning
  val source: ResolverSource = ResolverSource.CUSTOM,
)
```

- No `ResolverProfile`, no `RoutingMode`, no `DOQ` enum, no `autoSelect`, no `spkiPins`, no limits/trust config objects.
- Active selection is stored in Settings: `activeResolverId: String?` and `fallbackResolverIds: List<String>` (0..4, unique, not equal to active). Resolver list = immutable bundled presets + custom resolvers (`resolvers.json`, ≤ 64 custom).
- Validation rules:
  - `PLAIN_UDP`: `host`, `dohPath` absent; ≥ 1 address; port default 53.
  - `DOT`/`DOH`: `host` present and normalized (IDNA/punycode); ≥ 1 address (unless host is an IP literal, then address may default to that IP); port default 853/443; `DOH` requires `dohPath` starting `/`, no fragment; `DOT` must not have `dohPath`.
  - IP policy (`SECURITY.md` §6.2): reject `0.0.0.0`, loopback, link-local, multicast, unspecified, broadcast; RFC1918/ULA only with `localResolver=true`. Max 8 addresses; string/name/tag caps; reject duplicate ids/unknown fields/future schema.
  - Secrets: a DoH path/query token or URL userinfo is stored encrypted in `SecretStore`; resolved into in-memory `dohPath` at service start; never persisted/exported/logged in plaintext by default.

### 4.2 Engine configuration passed to Rust (schema = 1)

Defined fully in `NETWORKING.md` §18 and `RUST_CORE.md` §6.1: top-level `schema`, `ipv6`, `primary`, `fallbacks[]` (0..4), each resolver with `id`, `protocol`, optional `host`/`port`/`dohPath`, `addresses[]`, optional `localResolver`. No limits/trust/pins/routingMode/autoSelect/dohMethod fields and no route-list/curated fields. Limits and TUN constants are fixed in code. `localResolver` affects only protected upstream dialing, never TUN routes. `ipv6=false` requires at least one IPv4 address per resolver.

### 4.3 Errors and states

`AetherErrorCode` (9 values, UI mapping): `PERMISSION_DENIED`, `CONFIG_INVALID`, `ENGINE_START_FAILED`, `TUN_ESTABLISH_FAILED`, `PROTECT_FAILED`, `UPSTREAM_UNAVAILABLE`, `UPSTREAM_TLS`, `RESOURCE_EXHAUSTED`, `INTERNAL`.

`VpnState` (Kotlin UI/service): `Idle`, `PermissionRequired`, `Starting`, `Connected`, `Reconnecting`, `Stopping`, `Revoked`, `Error(AetherError)`. `Connected` only after TUN established **and** engine state `Ready` (SI-12).

Engine states (FFI): `0 Created, 1 Starting, 2 Ready, 3 Degraded, 4 Stopped, 5 Fatal` (`Degraded` = running but recent upstream failures across configured resolvers; engine remains usable). Native result codes: `0 OK, 1 INVALID_CONFIG, 2 ALREADY_RUNNING, 3 NOT_RUNNING, 4 TUN_IO, 5 RUNTIME, 6 PANIC, 7 PROTECT_FAILED, 8 RESOURCE_EXHAUSTED, 9 UNSUPPORTED`.

---

## 5. Primary flows

### 5.1 Connect (cold start)

1. Dashboard validates active resolver/fallbacks and builds `EngineConfig` (injecting decrypted DoH path from `SecretStore` only in memory).
2. `VpnService.prepare` consent if needed (`PermissionRequired`), then `ACTION_START(configHash)` to service.
3. Service calls `startForeground` (guarded) → builds VpnService.Builder (local TUN `10.111.222.1/32`, optionally `fd00::2/128`; virtual DNS `10.111.222.3` / `fd00::3`; routes only virtual DNS `/32`/`/128`; MTU 1500; no resolver/curated/default routes; no `allowBypass()`; `allowFamily(AF_INET6)` when `ipv6=false`) → `establish()`.
4. `nativeCreate(configJson, callbacks)` → `nativeStart(handle, pfd.fd)`; TUN fd remains non-blocking.
5. Rust runs poll-based TUN reader and writer on dedicated threads and a 2-worker Tokio runtime; emits `Starting` → `Ready`; Kotlin transitions `Starting` → `Connected` and updates notification.
6. Any failure tears down engine/TUN/foreground and shows `Error`; never a silent half-connected state.

### 5.2 Query (steady state)

TUN read (poll-based) → IP validation including destination = enabled synthetic virtual DNS constant → UDP/53 validation (non-UDP/non-53 dropped; client TCP/53 times out) → DNS parse/validate → cache lookup (hit: shape+return) → coalesce duplicate in-flight key → choose primary/fallback → protected socket (protect before connect) → upstream protocol → response validation → cache store (if cacheable) → shape/truncate to client at min(EDNS/512, family MTU cap 1472/1452) → TUN write ≤ MTU. Every drop/error increments a counter and follows `NETWORKING.md` §10. No cache/coalescing in M2; they arrive in M3. Ordinary app traffic to non-virtual-DNS destinations never enters the TUN.

### 5.3 Disconnect / revoke / process death

- User Disconnect or notification action: `ACTION_STOP` → `Stopping` → `nativeStop` (cancel, wake poll/eventfd, ≤ 2 s join, fd untouched) → close PFD → stopForeground/stopSelf → `Idle`; desired state disconnected.
- `onRevoke()` (another VPN/system): explicit teardown, desired disconnected, `Revoked` shown on next UI; no auto-fight.
- Process death: fd closes with process; Android restores networking; desired state remains for validated restore on next start or Restore banner via `reconcile()`.
- Invalid config/restore snapshot: stop + visible `Error(CONFIG_INVALID)`, clear desired; never start with hardcoded defaults.

---

## 6. State model

### 6.1 VPN state machine (`VpnStateMachine` in `:core`)

```
Idle ──connect──▶ PermissionRequired ──granted──▶ Starting ──engine Ready──▶ Connected
Idle ──connect(consent ok)──────────────────────▶ Starting
Starting ──error──▶ Error        Starting ──cancel/stop──▶ Stopping ──▶ Idle
Connected ──stop──▶ Stopping     Connected ──network lost──▶ Reconnecting ──recovered──▶ Connected
Reconnecting ──timeout 30 s/stop──▶ Stopping/Error
Connected/Starting/Reconnecting ──revoke──▶ Revoked ──ack──▶ Idle
Error ──retry──▶ Starting        Error ──dismiss──▶ Idle
```

Rules: stale events from an old session/generation are ignored; `Connected` only after TUN + engine Ready; repeated connect taps debounced/no-op; disconnect while Starting cancels and never leaves a VPN behind; `Reconnecting` does not tear down TUN for Wi-Fi↔cellular; after 30 s unrecovered network failure → Error + stop VPN (no silent proxy).

### 6.2 Engine state

`Created → Starting → Ready → (Degraded) → Stopped/Fatal`; `stop` from any state is idempotent; `Fatal` triggers `on_state(Fatal)` and Kotlin stops the VPN visibly. Engine handle is destroyed after stop; no callbacks after destroy.

---

## 7. Threading and concurrency model — `[DECISION]` ADR-004

| Thread | Owner | Work | Blocking? |
|---|---|---|---|
| Kotlin IO dispatcher | `:app` | native create/start/stop/destroy, stats poll, storage/import | Short; stop ≤ 2 s |
| TUN reader | Rust `aetherdns-ffi` | poll-based read from non-blocking borrowed TUN fd + eventfd → parse → dispatch | Dedicated OS thread (blocks in poll, not read) |
| TUN writer | Rust `aetherdns-ffi` | serialized writes from bounded reply channel; polls writable on EAGAIN | Dedicated OS thread |
| Tokio workers (2) | Rust per-engine runtime | upstream I/O, TLS/HTTP2, timers, cache, shaping | Async; no blocking |
| Kotlin main | `:app` | Compose UI, state collection | Never blocks on native/IO |

One runtime per engine handle, created in `start` and shut down with `shutdown_timeout(2 s)` in `stop`; no global runtime. Only `ProtectedSocketFactory` creates upstream sockets, always `protect(fd)` before `connect()`. Callbacks: `protect_socket` synchronous; `on_state`/`on_log` enqueue non-blocking. No blocking mutex across `.await`. Stats polled at 1 Hz only while Dashboard/Diagnostics visible. Full FFI rules in `ANDROID_INTEGRATION.md` §5 and `RUST_CORE.md` §5.

---

## 8. Storage architecture — `[DECISION]` ADR-013

| Data | Store | Notes |
|---|---|---|
| Settings: theme, language, `ipv6`, active resolver, fallback ids, autoStartOnBoot, verboseLogging | Preferences DataStore | Validated keys; versioned migrations |
| Custom resolvers | `resolvers.json` (`schema_version: 1`) | Atomic temp→fsync→rename→dir fsync best-effort; ≤ 64 entries; reject unknown fields/future schema; preserve previous on load failure |
| Built-in presets | Asset `presets.json` | Immutable; schema-validated in repo tests/CI; owner edits repo to change |
| Desired VPN state | SharedPreferences `service_state` | `desired`, `activeResolverId`, `configHash`, `updatedAt`; validated on restore |
| Secrets (DoH path tokens/userinfo) | `secrets.bin` Keystore AES-256-GCM | Random nonce, AAD schema/version+entry; decrypt failure → re-entry prompt, never crash |
| Diagnostics | In-memory ring (1000 events) | Not persisted; manual SAF export with preview/redaction; no qnames by default |
| Backup | Disabled | `allowBackup=false` + `dataExtractionRules`/`fullBackupContent` exclude all; no cloud backup |

No Room/SQLite, no profiles file, no remote catalog file. Import/export uses SAF (`OpenDocument`/`CreateDocument`, `application/json`) with strict validation; export redacts secrets by default. "Delete all data" clears all stores, Keystore alias, logs, desired state.

---

## 9. UI architecture and navigation

Material 3 + Jetpack Compose (no WebView/Capacitor); **Three** bottom destinations: **Dashboard, Resolvers, Settings**. Pushed screens from Settings/Dashboard: `Diagnostics`, `Logs`, `About`; from Resolvers: `ResolverDetail`, `ResolverEditor` (create/edit/delete custom; presets view-only with duplicate-to-custom).

```
Onboarding (first run only): Welcome → HowItWorks (limitations) → Permissions (VPN consent, notification permission)
MainGraph:
  Dashboard      state, active resolver, protocol, connect/disconnect, last error, quick stats
  Resolvers      presets + custom list, active/fallback indicators
    ResolverDetail
    ResolverEditor (custom create/edit/delete; validation errors inline)
  Settings       language (English/فارسی), theme, IPv6 toggle, fallback resolver selection (0..4),
                 auto-start on boot, diagnostics/logs, backup/restore (SAF), delete all data,
                 OS always-on VPN guidance, About/licenses
  Diagnostics    engine state/version/ABI, counters, active resolver health/failures/latency, export
  Logs           in-memory event ring; verbose qname toggle (off by default, warns, resets on restart)
  About          version, build SHA, licenses, privacy/limitations text
```

Rules:
- One ViewModel per screen, immutable UI state, `StateFlow` + `collectAsStateWithLifecycle`; one-shot effects via `Channel`; no `Context`/`VpnService`/`NativeEngine` in ViewModels; no `GlobalScope`/`runBlocking`; suspend IO off main.
- Connect/disconnect buttons enter Starting/Stopping immediately and disable until state settles or 10 s error timeout.
- No dead controls: a setting either works or is not shown (contrast with reference). M1 may show only implemented settings; VPN-dependent controls appear as each milestone lands.
- Onboarding explains DNS-only coverage limitations and that OS always-on VPN is needed for VPN-down blocking; never claims all leaks blocked.
- Localization: English + Persian (RTL) only. Persian layout/RTL, font scale, TalkBack labels, content descriptions, dark/light/dynamic color. No Russian strings.
- Screen `.resolverId` navigation uses type-safe routes; predictive back supported; no back interception except during connect/disconnect transition.

---

## 10. Platform and compatibility summary

| Item | Value |
|---|---|
| Primary device | Samsung Galaxy A22, Android 13 (API 33), arm64-v8a |
| `minSdk` / `compileSdk` / `targetSdk` | 33 / 36 / 36 (ADR-007; SDK 36 fixed, no 35 fallback; T-1 pins in `BUILD_AND_CI.md` §3) |
| Packaged ABI | `arm64-v8a` only (debug and release); host tests on x86_64 Linux |
| Application ID / namespace | `app.aetherdns` (pending O-1 approval); debug suffix `.debug` |
| Rust workspace | `aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit` |
| Gradle modules | `:app`, `:core` |
| Protocols | `PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST); no DoQ/DoH3 |
| Routing | DNS-only split tunnel with virtual-DNS-only routes (`10.111.222.3/32`, optional `fd00::3/128`); no resolver/curated/default routes; no `allowBypass()`; `allowFamily(AF_INET6)` when `ipv6=false` |
| FGS | `specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE="vpn"`; guarded startForeground |
| Languages | English + Persian (RTL) |
| Distribution | GitHub Releases only (O-2 pending); signed arm64 APK + checksums + manifest |

Android 13–16 relevant behaviors (full matrix in `ANDROID_INTEGRATION.md` §3): API 33 is the only hardware-tested OS; manifest still declares `FOREGROUND_SERVICE_SPECIAL_USE`/`specialUse` subtype for 34+, guarded start handles missing type/permission, notification permission denial degrades with warning, target 36 behaviors on newer OS are code-reviewed but not hardware-tested (residual risk).

---

## 11. Quality attributes and budgets

| Attribute | Target / approach |
|---|---|
| Correctness | All SI-01..SI-17 invariants tested; every failure-matrix row has a test; fixtures not public DNS |
| Security | Protect-before-connect, fail-closed TLS, strict hostname, bundled roots, bounded parsers/config, encrypted secrets, backup disabled, no telemetry |
| Performance | Cache hit ≤ 0.5 ms p95 Rust-only; miss overhead ≤ 2 ms p95; engine RSS ≤ 24 MB; cache ≤ 8 MiB; binary ≤ ~4 MB tracked, no hard gate |
| Battery | No background probes/polling; stats polled only while visible; 2 worker threads parked when idle |
| Reliability | Deterministic stop ≤ 2 s; validated restore; network-change recovery window 30 s; no callbacks after destroy; no silent proxy failure |
| Maintainability | 2 Gradle modules, 3 Rust crates, fixed limits, manual DI, no codegen; tests on host + JVM |
| Build/release | Pinned toolchains, lockfiles, wrapper checksum, CI green, signed release verification, checksums + manifest |

---

## 12. Explicit limitations (must appear in UI Help/Diagnostics and release notes)

1. **DNS-only is not leak-proof.** Only DNS sent through Android's system resolver to the synthetic virtual DNS address is targeted; apps hardcoding any public resolver IP, or using app-embedded DoH/DoT/DoQ (browsers/SDKs), bypass AetherDNS. Android Private DNS can override/bypass/fail the system-DNS path and is OS-controlled. No resolver/curated routes and no `STRICT` mode exist.
2. **VPN-down leak.** When the VPN is stopped/revoked/fatally failed, Android uses underlying-network DNS unless OS **always-on VPN + "Block connections without VPN"** is enabled. AetherDNS guides; it cannot enforce this.
3. **No client-side TCP/53.** If a client sends a UDP DNS query whose answer must be truncated (`TC=1`) because it exceeds the client/family MTU-derived cap (1472 B IPv4 / 1452 B IPv6), the engine retries upstream over internal TCP for UDP resolvers and shapes the answer to the cap; if the client still opens TCP/53 to the virtual DNS address, packets are dropped without RST/ICMP and it times out. A client TCP SYN reaches the TUN because routes are destination-based.
3b. **IPv6 toggle.** `ipv6=false` means IPv4-only DNS interception with `allowFamily(AF_INET6)`; IPv6 DNS and ordinary IPv6 app traffic bypass the VPN. AetherDNS never claims to protect IPv6 application traffic.
3c. **MTU/EDNS.** MTU is 1500 with no IP fragmentation; client UDP DNS input/reply payloads are capped at 1472/1452 bytes (less with IP options/extension headers). 4096-byte client UDP DNS is impossible on this path.
4. **No DNSSEC validation.** DO/AD are forwarded; choose a validating resolver if validation matters.
5. **No DoQ/DoH3, no DoH GET.** HTTP/1.1-only DoH servers are unsupported.
6. **No remote catalog.** Presets only change with a new app build; provider endpoints can change/retire without notice.
7. **IPv6 fragments/AH/ESP dropped**; IPv6 extension-header walk capped; oversized client input rejected; IPv6-only/NAT64 networks require testing/fallback toggle.
8. **Android 13 is the only hardware-tested OS.** Android 14–16 behavior is designed for but untested on hardware; OEM battery savers/autostart managers may kill the service. Always-on VPN is the reliable restore path.
9. **No secrets/backup/cloud recovery.** Losing the release keystore blocks updates on installed devices; losing the phone loses local settings unless exported (secrets re-entered).
10. **Unverified toolchain pins.** Exact AGP/Compose/SDK/NDK/Rust versions are pinned in M0 (T-1); no unverified version is treated as fact.

---

## 13. Document map

| Document | Content |
|---|---|
| `OWNER_DECISIONS.md` | Canonical O-1..O-13 register: recommendation, consequences, reversibility, needed-by, approval flags |
| `DECISIONS.md` | Decision classification (Essential/Useful optional/Unnecessary/Postponed), ADR-001..018, technical opens T-1..T-5, verified facts, change log |
| `README.md` | Index, executive summary, risks, owner-approval gate, roadmap summary, consistency review |
| `NETWORKING.md` | Routing/leak model, packet/DNS pipeline, transports, cache, limits, failure matrix, IPv4/IPv6, config schema |
| `SECURITY.md` | Threat model, SI-01..17 invariants, TLS/bootstrap, storage, local config trust, FFI safety, release integrity |
| `ANDROID_INTEGRATION.md` | Application layer, VpnService lifecycle, FGS/notification, Android 13–16 matrix, FFI/JNI contract |
| `RUST_CORE.md` | 3-crate workspace, dependencies, module internals, runtime, FFI data contract, failure/performance |
| `BUILD_AND_CI.md` | Phone-only workflow, repo layout, toolchains, native ABI, CI/release pipelines, signing without PC |
| `TESTING.md` | Test strategy/layers, fixtures, security matrix, device checklist, milestone gates |
| `ROADMAP.md` | M0–M5 milestones, acceptance, risks, non-scheduled features, definition of done |
