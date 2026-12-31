# AetherDNS — Implementation Roadmap (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** all design documents; milestones reference `TESTING.md` gates, `SECURITY.md` SI-01..SI-17, `BUILD_AND_CI.md` pipelines, `OWNER_DECISIONS.md` O-1..O-13, `DECISIONS.md` ADR-001..ADR-018.
**Grounding:** Phase 0 audit §8 (indicative phases) reshaped for one owner/one Android 13 phone/phone-only development; the reference proved the phone→GitHub Actions→APK loop works (v1.0.1 artifact verified) but shipped no tests and several non-functional features. Routing/IPv6/MTU/TCP/Private DNS/TUN corrections per `NETWORK_ROUTING_REVIEW.md` (historical record).
**v2.2 sign-off:** Owner approvals/confirmations recorded 2026-12-31 (`OWNER_DECISIONS.md` §3); O-7 fixed at compileSdk/targetSdk 36 with no 35 fallback; O-6 MIT copyright line finalized; ADR-008 signing procedure clarified. M0 implementation in progress in `/data/data/com.termux/files/home/aetherdns`.
**v2.1 revision:** M0 requires re-confirmation of revised O-3/O-5; removed `curated-routes.json` and resolver/curated routes from M0/M1/M2; M2 uses virtual-DNS-only routes (`10.111.222.3/32`, optional `fd00::3/128`), `allowFamily(AF_INET6)` when `ipv6=false`, 1472/1452 MTU caps, non-blocking TUN poll; M3 uses family caps not 4096; M4/M5 add Private DNS/A22 route/IPv6/client-TCP device evidence. No device tests have been run yet.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 0. Sequencing principles

1. **Working app first, then one capability at a time.** Build the app shell and resolver management without VPN, then a working UDP DNS-only VPN, then encrypted transports plus caching/coalescing, then lifecycle/recovery hardening, then practical UI/tests/release. Nothing earlier is blocked by a later capability.
2. **Contracts before parallel work.** M0 freezes schemas, FFI names, error codes, UI destinations/navigation, and CI. M1 (Kotlin) and M2 (Rust) can then proceed against the same JSON contracts.
3. **Every milestone ends with an installable artifact** (debug APK from CI) and a physical-device increment; M0 ends with a signed dry-run prerelease, not a feature build.
4. **Physical-device evidence gates VPN behavior.** The Galaxy A22 (API 33, arm64) is the only on-device test device. There are no emulator/cloud test mandates (O-12).
5. **No milestone adds scope hidden inside another.** Removed/postponed features are listed in §"Not scheduled / postponed" and must not leak into M0–M5 acceptance; adding one requires a new ADR and roadmap re-baseline.
6. **Indicative effort** is relative for one owner working phone-first with CI (S ≈ days, M ≈ 1–2 weeks, L ≈ 2–4 weeks). Estimates are planning aids, not commitments.

Milestone dependency graph:

```
M0 ──▶ M1 ──▶ M2 ──▶ M3 ──▶ M4 ──▶ M5 (v1.0.0)
 │       │      │      │      │
 └ contracts/CI ┴──────┴──────┴── (all consume frozen contracts)
```

M1 (app shell/data) and M2 (Rust core/UDP VPN) may overlap after M0 contracts are frozen, but M2's Android tasks assume M1's module/navigation/resolver persistence exists.

---

## M0 — Owner approval and repository bootstrap

**Objective:** Obtain the blocking owner approvals, freeze the personal-use baseline/contracts, and stand up a phone-operated repository whose CI can build and deliver a Compose shell and a Rust JNI library with a signed dry-run release.

**Required components / entry gates**
- **Owner approvals recorded (`OWNER_DECISIONS.md` §3, 2026-12-31):** O-1 (new `app.aetherdns` + new release keystore), O-2 (public GitHub repo `aetherdns`, GitHub Releases only), O-6 (canonical MIT, `Copyright (c) 2026 AetherDNS contributors`, no reference content reuse), O-13 (independent `aetherdns`, no code fork, AetherDNS name). All blocking approvals are satisfied; M0 is authorized.
- **Confirmations recorded 2026-12-31:** **revised v2.1 O-3** (virtual-DNS-only routes; system-resolver copy; no resolver/curated routes; `ipv6=false` `allowFamily` semantics; MTU caps; client TCP/53 limitation; Private DNS limits), O-4 (UDP/DoT/DoH POST only), **revised v2.1 O-5** (local presets/custom resolvers; no curated route asset; no remote catalog), O-7 (minSdk 33/compile+target 36, **no silent 35 fallback — stop and report if SDK 36 is unavailable**), O-8 (English + Persian). Any future scope-expanding override requires a new ADR and re-baseline.
- New independent **public** repository `aetherdns` (not a fork of `dnschanger-mobile`), `docs/architecture/` populated with this design set, canonical `LICENSE` (MIT, `Copyright (c) 2026 AetherDNS contributors`) and `README.md`.
- CI skeleton: `ci.yml` (Rust fmt/clippy/test, arm64 native build, Gradle lint/unit tests/debug APK artifact) and `release.yml` (tag pipeline with signing gate). Actions pinned to full commit SHAs; least-privilege permissions; no third-party build scripts.
- Toolchain pinning (T-1): `libs.versions.toml`, `gradle-wrapper.properties` (Gradle 9.9.4 + `distributionSha256Sum`), `rust-toolchain.toml`, NDK/build-tools/Rust stable exact versions chosen from live registries during CI bootstrap and recorded; repositories `google()` + `mavenCentral()` only; `Cargo.lock` committed. Optional `deny.toml` / `gradle/verification-metadata.xml` only if cheap to maintain.
- Release keystore generated on the phone (PKCS12, RSA 4096, alias `aetherdns-release`, validity 10000 days), backed up twice with an immediate restore + SHA-256 verification, four secrets + `AETHERDNS_CERT_SHA256` (canonical 64 lowercase hex) configured under a protected `release` environment; certificate SHA-256 recorded in `BUILD_AND_CI.md` §9. Secrets absent/empty/unequal must fail the release job.
- Frozen contracts: config JSON `schema: 1` (simplified `schema`/`ipv6`/`primary`/`fallbacks[]`; resolver `id`, `protocol`, `host?`, `port?`, `dohPath?`, `addresses[]`, `localResolver?`; unknown fields rejected; `ipv6=false` requires ≥1 IPv4 address per resolver), stats JSON `schema: 1` with `engineVersion` and routing/drop counters (`drop_unexpected_destination`, `drop_ip_family_disabled`, `drop_non_udp`, `drop_oversize_udp`, `client_tcp_unsupported`), shared TUN constants (`10.111.222.1`/`.3`, `fd00::2`/`::3`), FFI C ABI (`aether_engine_*` + `aether_free_string`) + exactly 7 JNI functions (`nativeCreate/Start/Stop/Destroy/GetStats/GetLastError/OnNetworkChanged`) + 3 callbacks, native result codes 0..9, engine states 0..5, `AetherErrorCode` mapping.
- Static assets structure: `presets.json` placeholder with schema validation in JVM tests; assert no `curated-routes.json` asset exists (v2.1); no catalog crate or signature tooling.
- 2 Gradle modules (`:app`, `:core`) and 3 Rust crates (`aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit`) skeleton directories; no Hilt/KSP/Koin.

**Dependencies:** architectural approval (this document set); GitHub repository access; phone with Termux; optional `openjdk-17` via Termux for `keytool`.

**Deliverables:** green CI on the empty-but-real skeleton (Compose "Hello AetherDNS" debug APK artifact + `libaetherdns_core.so` for `arm64-v8a` with 16 KB alignment); signed **dry-run** release workflow exercised on a `v0.0.x` prerelease tag with the real release keystore (never debug-signed, never published as v1); owner approvals recorded; docs committed under `docs/architecture/`.

**Acceptance criteria**
- PR CI runs `cargo fmt --check`, `clippy -D warnings`, `cargo test --locked`, arm64 native build + 16 KB alignment assertion, `./gradlew --no-daemon lintDebug testDebugUnitTest assembleDebug`; debug APK downloadable and installs on the A22.
- Release workflow on a `v0.0.x` test tag produces an APK signed with the release key, passes `apksigner verify` + fingerprint comparison + `zipalign -c -P 16` + manifest/ABI assertions, and attaches `SHA256SUMS` + `release-manifest.json`.
- FFI ABI compiles in Rust and Kotlin: `NativeBridge` loads the `.so` on device; minimal smoke `nativeCreate` → `nativeGetStats` (returns `engineVersion`) → `nativeDestroy` works without a TUN fd; a bad config returns `INVALID_CONFIG`.
- Secrets absent test fails release job with a clear error; release keystore temporary files deleted after upload.
- Repository contains no reference source code, no reference keystore, no WebView/Capacitor files, no `local.properties`, no third-party Maven mirror, no catalog signing/dependency code.
- Toolchain pins recorded; T-1 resolved (or documented deviation); optional T-2 `ring` spike attempted in this milestone if the CI job is available.

**Tests:** CI skeleton green; manifest/allow-list static checks; `scripts/verify-native-alignment.sh` passes; static asset placeholders validated; keystore backup checklist signed off (human); M0 gate checklist in `TESTING.md` §11.

**M0 status (2026-12-31):**
- Complete and verified: owner approvals/confirmations; public repo/contracts/CI; T-1 toolchain pins (Rust 1.101.0 asserted in CI); release keystore + off-device backup/fingerprint; protected `release` environment secrets/variable; green CI; signed `v0.0.1-rc1` dry-run workflow run `53023649775` on commit `6930df8` (fingerprint, 16 KB zipalign/LOAD alignment, manifest/ABI checks, checksums, artifact upload, temporary-keystore deletion; `publish` job skipped; no GitHub Release published).
- Remaining M0 device-only item: install the debug APK on the Galaxy A22 and confirm `NativeSmoke` shows `OK 0.1.0; bad-config=INVALID_CONFIG` (host C ABI tests and JVM tests already pass). The `publish` job remains intentionally unexercised until the owner authorizes a release.

**Risks**
- Exact AGP/Compose/AndroidX/NDK/Rust-stable versions unknown at design time (T-1) → resolve via live registry lookup and one CI iteration spiral; record in `BUILD_AND_CI.md`.
- `ring` vs `aws-lc-rs` cross-compile failure (T-2) → spike in M0/M2; switch dependency without changing TLS policy.
- Owner-side GitHub authentication/key custody (secrets, protected environment, off-device backups) stalls or Google Maven/SDK 36 tooling is unavailable → stop and report; no 35 fallback and no unverified release.

**Indicative effort:** M (approval + bootstrap + first CI iteration on phone-only setup).

---

## M1 — Native app shell, data layer, resolver management (no VPN yet)

**Objective:** Deliver the Compose application skeleton with real persistence, local resolver management (bundled presets + owner custom resolvers), import/export, settings, onboarding, and English/Persian localization — all testable without a VPN.

**Required components**
- `:app`: `AetherApp`, single `AppContainer` manual DI (no Hilt/KSP/Koin), `MainActivity`, theme/design tokens, Navigation Compose type-safe graph, onboarding screens.
- `:core` (pure Kotlin/JVM, no Android imports): `Resolver` (fields matching engine config: `id`, `protocol` `PLAIN_UDP`/`DOT`/`DOH`, `host?`, `port?`, `dohPath?`, `addresses[]`, `localResolver?`), `VpnState`, `AetherError`, `AetherErrorCode`, validation rules, `VpnStateMachine`, `ErrorMapper`, import/export schema helpers. No profiles/routing-mode/catalog/SPKI types.
- `:app` persistence: Preferences DataStore settings (theme, language, `ipv6`, active resolver id, fallback ids, autoStartOnBoot, verboseLogging); atomic `resolvers.json` (`schema_version: 1`, ≤ 64 custom entries, strict unknown-field rejection, temp→fsync→rename); immutable `presets.json` asset (only bundled resolver asset; no route asset); `SecretStore` Keystore AES-256-GCM for DoH path tokens/userinfo; `allowBackup=false` + extraction rules. Desired VPN state (`service_state`) schema can be created now and populated in M2.
- Import/export via SAF (`OpenDocument`/`CreateDocument`), schema-validated with field-level errors, secrets redacted by default with explicit warned "include secrets" toggle. No legacy import adapter from the reference app.
- Screens: Dashboard shell (shows resolver summary; connection controls hidden/disabled with honest "VPN not implemented yet" note until M2 — never a fake Connected state), Resolvers (All/Custom, simple search; presets view-only + duplicate-to-custom), Resolver Detail, Resolver Editor (create/edit/delete reachable; field validation), Settings (appearance, language, backup/restore, about/licenses, privacy statement; connection toggles hidden or clearly unavailable until later milestones), Diagnostics placeholder, Logs placeholder (in-memory ring shell), About. Three bottom destinations: Dashboard, Resolvers, Settings; no Profiles destination.
- Localization: English + Persian (`fa`, RTL) complete strings with in-app language switcher; per-app locale on API 33+; no Russian or other languages.
- Static assets: initial reviewed `presets.json` (well-known UDP/DoT/DoH entries; T-4 owner-reviewed content); validated by JVM tests; no runtime fetch; no route list asset. Builder contract tests enforce virtual-DNS-only route generation constants (even before the VPN is enabled in UI).

**Dependencies:** M0 (contracts, CI, toolchain pins, skeleton); O-5/O-8 confirmed.

**Deliverables:** debug APK where the owner can browse/search presets, add/edit/delete custom resolvers, duplicate presets to custom, change settings/language/theme, import/export validated JSON, and see clear errors for invalid imports; all persisted across process death.

**Acceptance criteria**
- App installs and navigates the full M1 graph on the API 33 phone; process death/relaunch preserves data via repositories; resolver editor validation matches `:core` rules and Rust config contract.
- Custom resolver CRUD persists after restart; edit/delete reachable from list and detail (regression vs reference dead paths).
- Malformed, oversized, private-IP, duplicate-ID, unknown-field, and future-schema imports are rejected with field-level errors and no partial application; valid exports round-trip; secrets redacted by default.
- Settings: theme/language (instant switch + RTL) survive restart; language switch works; English/Persian string parity; no toggle claims an effect it does not have.
- `SI-07`, `SI-08` (logic/redaction), `SI-10`, `SI-17` builder contract tests pass; static asset validation passes (no route asset); no telemetry or new permissions.
- No VPN capability yet: Dashboard does not claim connected; no `VpnService` required in this milestone.

**Tests:** Kotlin JVM unit tests (`:core` + `:app` logic), static asset schema/route-cap tests, string-parity check, manifest/backup static checks; physical A22 smoke: install, navigation, resolver CRUD, import error display, export redaction, language/RTL, settings persistence. No emulator instrumentation gate.

**Risks**
- Scope creep into VPN screens before the engine exists → keep Dashboard honest with no fake Connected state; hide connection controls until M2.
- Compose/AGP teething on CI → solve in M0/M1 with pinned versions.
- Preset content freshness/accuracy (T-4) → owner reviews small list at release; factual names only, no unlicensed logos.
- DoH secret handling mistakes → encrypted storage, redacted export, no logging; tests/grep checks.

**Indicative effort:** M–L.

---

## M2 — Rust core foundation and UDP VPN (first real VPN build)

**Objective:** Stand up the 3-crate Rust workspace, the minimal C ABI/JNI bridge, and a correct, testable UDP/53 DNS forwarder over Android `VpnService` in DNS-only split-tunnel mode, with trustworthy connect/disconnect lifecycle.

**Required components**
- Rust workspace per `RUST_CORE.md`: `aetherdns-core` with internal modules `proto` (parse/validate/upstream query/response validation/shaping), `tun` (IPv4/IPv6+UDP codec, reader/writer threads, bounded queues), `config` (schema 1 strict validation), `transport` (only `PLAIN_UDP`; `ProtectedSocketFactory`; connected UDP sockets; 4096 receive buffer; protect-before-connect), `resolver` (single primary + ordered ≤ 4 fallbacks, in-flight map, deadlines, admission limits, counters; **no cache or coalescing until M3**, no health/circuit breaker); `aetherdns-ffi` (C ABI + JNI shim, handle table with generations, panic containment, `protect`/`on_state`/`on_log` callbacks, stats/last_error); `aetherdns-testkit` (fixtures).
- Scope note: M2 ships correct UDP forwarding, deadlines, deterministic failover, counters, and SERVFAIL on failure. Cache, coalescing, DoT, DoH, and internal TCP fallback start in M3 with dedicated tests (`ADR-005`, `ADR-010`); M2 acceptance does not depend on them.
- Kotlin `:app` `NativeBridge`/`NativeEngine`; `VpnStateMachine`/`VpnController`; `AetherVpnService` (manifest with `specialUse` + `vpn` subtype, non-exported + `BIND_VPN_SERVICE`, guarded `startForeground` within 5 s, low-importance privacy-preserving notification with Disconnect/Open immutable explicit `PendingIntent`s, single actor orchestrator, `onRevoke` explicit teardown); `TunFactory`/`EngineFactory` seams; non-exported `BootReceiver` (only `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`, validates snapshot); persisted `service_state` (`desired`, `activeResolverId`, `configHash`, `updatedAt`); default network callback registering/unregistering and basic `nativeOnNetworkChanged`.
- Vpn builder per `ANDROID_INTEGRATION.md` §2.3/§2.4: local TUN addresses `10.111.222.1/32` + `fd00::2/128` when `ipv6=true`; advertised synthetic virtual DNS `10.111.222.3` + `fd00::3`; **only** virtual DNS `/32`/`/128` routes; **no resolver/fallback/bootstrap/curated routes, no default route, no `allowBypass()`**; `allowFamily(AF_INET6)` when `ipv6=false`; MTU 1500; `protect(fd)` before connect via callback; TUN fd borrowed (non-blocking; poll+eventfd) and never closed by Rust.
- Dashboard live: real `VpnState`, connect/disconnect, `PermissionRequired` consent flow, `Starting/Connected/Stopping/Error`, active resolver + fallback selection (persisted, applied via restart), real error banners; Diagnostics basic stats (counts, latency rough, errors, routing/drop counters) polled at 1 Hz only while visible. No route-list asset; `ipv6` toggle honored with explicit `allowFamily(AF_INET6)` when disabled.
- Config path: `SecretStore` decrypted at service start into in-memory `dohPath` (not used until M3 but schema/secret flow can be validated in M2 tests); `resolvers.json` + presets merged into in-memory `EngineConfig`; strict validation both Kotlin (`:core`) and Rust.

**Dependencies:** M0 (contracts, CI, FFI skeleton, native build, toolchain pins); M1 (persistence, resolver screens, DI, navigation). O-3 confirmed before M2.

**Deliverables:** debug APK (arm64-v8a only) that establishes a working UDP DNS VPN on the phone; stats visible; integration tests with fixture resolvers; FFI smoke on device.

**Acceptance criteria**
- On the API 33 phone: consent → `Connected` → system DNS resolution works through the VPN to the selected UDP resolver via virtual DNS `10.111.222.3`/`fd00::3` (record evidence); route inspection shows only virtual DNS routes and no resolver/LAN collision; hardcoded public-resolver traffic bypasses without being blackholed; disconnect from app and notification restores connectivity; VPN key icon appears/disappears; `Connected` only after TUN+engine Ready (`SI-12`).
- `protect(fd)` precedes `connect()` for every UDP socket; no upstream socket bypasses the factory (`SI-01`); no `allowBypass()`; no resolver/fallback/curated routes; real resolver IPs are not advertised as DNS servers; no default route.
- Malformed/fragmented/non-UDP (including client TCP/53)/non-53/wrong-destination packets are dropped with counters, never crash; client UDP input over family cap (1472/1452 B; 4096 impossible) dropped; replies ≤ MTU 1500; no unbounded memory growth under flood (stress test).
- `ipv6=false` on the A22: IPv4 virtual DNS works, `allowFamily(AF_INET6)` keeps ordinary IPv6 app traffic working, IPv6 DNS bypasses (recorded); dual-stack with `ipv6=true` tested where network provides IPv6.
- Engine shutdown is deterministic: stop/destroy while idle/in-flight/double-stop within 2 s join budget; no callbacks after destroy; borrowed TUN fd never closed by Rust; timeout fault path handled.
- Lifecycle basics: service does not start with default/empty config; revoked VPN updates UI; stop while Starting leaves no VPN running; repeated connect taps debounced; `ACTION_START` while running tears down old TUN/engine before restart.
- Debug APK builds in CI for arm64 only; physical checklist items "Basic connection", "Lifecycle (initial)", "Custom resolver UDP" pass. Host L3 integration tests pass; no emulator required.

**Tests:** `proto`/`tun`/`config` unit + property; FFI handle/panic tests; L3 UDP integration (happy path, deterministic failover, timeout deadline, mismatched response, backpressure, shutdown, protector order, no-cache behavior); Kotlin state-machine/controller tests with fake engine; A22 physical checklist; optional fuzz smoke `dns_query`/`tun_packet` (manual/local).

**Risks**
- OEM VPN/One UI quirks on the A22 → in-app diagnostics and conservative lifecycle; escalate to M4 hardening.
- TUN fd/thread shutdown races → explicit fault-injection tests and fd ownership tests (this is where the reference had races).
- Rust cross-compile + JNI loading issues → solved in M0 spike, but keep `UnsatisfiedLinkError` surfaced clearly.
- Missing R8 keep rules → verified by device smoke; no release build until M0 dry-run/M5.

**Indicative effort:** L.

---

## M3 — DoT, DoH, cache/coalescing, and internal TCP fallback

**Objective:** Make DoT and DoH first-class, fail-closed, pooled transports; add the bounded in-memory cache, request coalescing, full shaping/truncation handling, and internal TCP fallback for upstream UDP truncation, with deterministic ordered failover (no health probing).

**Required components**
- `aetherdns-core::transport`:
  - `DotTransport`: rustls 0.23 + bundled `webpki-roots`; TLS 1.2+; **SNI = configured host and strict hostname/SAN verification**; to be deployed first with M3; no ALPN by default; pipelining ≤ 32; connect only to configured `addresses` (bootstrap IPs, never system-resolve while VPN active); pooled connection per resolver; jittered exponential backoff; idle 30 s; 0-RTT off; certificate/handshake failure terminal (`UPSTREAM_TLS`), no plaintext fallback.
  - `DohTransport`: rustls + `h2`; HTTP/2 POST only (`content-type`/`accept: application/dns-message`) to `https://host<dohPath>`; ALPN `h2`; Host/SNI = configured host; connect to bootstrap IP; no redirects (3xx error); non-200 error; response body ≤ 65535 B; one multiplexed connection/origin; idle 60 s; reconnect with backoff; no plaintext fallback.
  - Internal TCP fallback for `PLAIN_UDP`: when UDP response has `TC=1`, retry same resolver over protected TCP/53 (length-prefixed, one query per connection, pool 1, same total deadline); if fallback fails/times out, return the TC response (no hang).
  - Happy-eyeballs across configured `addresses` for DoT/DoH (250 ms stagger, first successful TLS handshake wins); `protect(fd)` before every connect; bootstrap address validation/policy; no system resolver path.
- `aetherdns-core::resolver`: in-memory cache via `lru` 0.19.3 in small sharded `Mutex` (8192 entries / 8 MiB, TTL/negative rules per `NETWORKING.md` §8 and `ADR-005`; TTL 0 not cached; no TC/SERVFAIL/REFUSED/FORMERR/NOTIMP/oversize; cleared on stop/network change); coalescing on in-flight key (followers get leader result/error; no re-election); deterministic ordered failover (no EWMA/health probes/circuit breaker); admission limits (1024 global, 256 per upstream, 2048 queues); latency samples from real queries only (p50 of last 10) for stats.
- `aetherdns-core::proto`/`tun`: full response shaping (client effective limit `min(512 or EDNS, family_max)` with `family_max` 1472 B IPv4 / 1452 B IPv6 at MTU 1500; advertised EDNS above cap clamped; truncate at RR boundary with TC=1; strip ECS/padding; OPT handling), upstream TC retry. No client TCP/53 listener.
- Kotlin: resolver editor supports DoT/DoH fields (host, port, `dohPath`, `addresses`, `localResolver`) with validation and secret handling; `SecretStore`-decrypted DoH path tokens in memory at service start, redacted in export/logs; presets include reviewed DoT/DoH entries; config sent to Rust is strict schema 1.
- Diagnostics/Dashboard: real query counts, cache hit/miss, upstream RTT p50; no background probes.

**Dependencies:** M2 (UDP engine, service, FFI); M1 (resolver editor/detail screens); O-4 confirmed; M0 toolchain/T-2/T-3 resolved or defaulted.

**Deliverables:** debug APK with working DoT and DoH resolvers (built-in presets + custom), validated cache/coalescing/failover/TCP fallback; integration test suite with loopback DoT/DoH/TCP fixtures; wrong-hostname rejection proven on the A22.

**Acceptance criteria**
- DoT and DoH resolve through configured resolvers on the API 33 phone; Diagnostics/log shows protocol used and no plaintext datagrams to encrypted resolver (fixture assertion + device smoke with a DoT/DoH provider).
- Wrong hostname (custom DoT/DoH resolver pointing to a mismatched certificate) fails closed with visible `UPSTREAM_TLS` error and no UDP fallback (`SI-02`, `SI-03`).
- DoH uses a bootstrap IP (works without system resolution of resolver hostname; no system DNS lookup in engine); redirects/non-200/oversize rejected; HTTP/2 POST only.
- Cache: second identical query served from cache with decremented TTL; TTL 0/SERVFAIL/REFUSED/FORMERR/TC not cached; negative caching only NXDOMAIN/NODATA with SOA; DO/CD keys separate; caps 8192/8 MiB enforced; coalescing merges duplicate in-flight queries.
- UDP `TC=1` retried internally over protected TCP to same resolver (upstream fallback only); client gets complete answer when within family cap or properly truncated `TC=1` reply ≤1472/1452; never oversized/IP-fragmented write; client TCP/53 retry is dropped and times out (documented/counted; measured on A22).
- `protect` ordering asserted for DoT/DoH/TCP; TLS failure paths covered; config strictness (unknown/removed fields rejected) tested.
- No cache/coalescing before this milestone; no health probes/circuit breaker/SPKI pins/DoQ. `cargo test` green; optional fuzz `dns_response`; physical checklist protocol items pass (fixtures + manual smoke recorded non-gating).

**Tests:** L3 DoT/DoH/TCP fixtures, TLS negatives, pooling/reuse, redirect/non-200/oversize, bootstrap; L1 cache/coalescing/failover/deadline tests; property/fuzz expansions; Kotlin tests for editor validation/secret redaction/error mapping; A22 wrong-host rejection and protocol checklist; optional manual public smoke.

**Risks**
- `h2` client compatibility with providers (HTTP/1.1-only or unusual DoH servers) → v1 requires HTTP/2; document limitation; evaluate minimal HTTP/1.1 POST only if owner needs a specific resolver (new ADR).
- TLS/crypto provider/NDK build issues → resolved in M0/M2 spike; keep provider swap isolated.
- DNS TTL/negative-caching subtleties → fixtures derived from RFC 2308; property tests.
- Cache/coalescing memory or deadline bugs → bounded capacity, paused-time tests, stress test.

**Indicative effort:** L.

---

## M4 — Lifecycle hardening, recovery, diagnostics, and advanced settings

**Objective:** Make the VPN lifecycle robust across network changes, process death, boot, revocation, and foreground-service rules; give the owner a privacy-preserving local diagnostic channel; finish practical settings.

**Required components**
- Network handling: `ConnectivityManager.registerDefaultNetworkCallback` (`onAvailable`, `onLost`, `onCapabilitiesChanged`) → `nativeOnNetworkChanged`; UI `Reconnecting` when default network lost; engine recovers on new network epoch; no TUN teardown on Wi-Fi↔cellular; if engine cannot recover within **30 s**, transition to `Error` and stop VPN (visible failure, no silent proxy). `[OPEN]` whether `setUnderlyingNetworks(null)` suffices on A22; only add if handover breaks.
- Revocation/restore: `onRevoke()` explicit teardown + `Revoked`, desired state disconnected, no fighting another VPN; `ACTION_RESTORE` for sticky/null intent/boot/always-on; `BootReceiver` checks `autoStartOnBoot` + desired Connected + valid snapshot, catches `ForegroundServiceStartNotAllowedException`; foreground `reconcile()` banner when desired Connected but service absent; stop-while-starting cancel; process death behavior.
- FGS/notification hardening: `specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE="vpn"`, `FOREGROUND_SERVICE_SPECIAL_USE` permission, guarded `startForeground` mapping all failures to visible Error + best-effort notification within 5 s; `POST_NOTIFICATIONS` denial UX (FGS still runs, in-app warning); low-importance ongoing notification privacy; immutable explicit `PendingIntent`s. Android 14–16 behavior is designed for/static-reviewed only; API 33 phone is the test device.
- Diagnostics: in-memory ring 1000 events fed by `onLog` + Kotlin lifecycle events with level/event code/timestamp; SAF export with preview and redaction; verbose qname logging toggle (explicit, off by default, warns, resets on restart, local ring only); stats screen (engine state/version/ABI/build SHA, real query counts/cache/latency, queue/drops, routing/drop counters including `drop_non_udp`, `client_tcp_unsupported`); leak-test links/instructions; Private DNS best-effort detection/warning via `Settings.Global` plus explicit Off/Automatic/strict guidance per `NETWORKING.md` §15 (never modify); always-on VPN guidance/link (never claim OS kill switch); error presentation polish via `ErrorMapper` (no raw stack traces/userinfo/qnames).
- Settings: theme, language, `ipv6`, autoStartOnBoot, active resolver/fallbacks (applied via service restart), verbose logging, backup/export/import, delete-all-data (clears DataStore, JSON stores, Keystore alias, logs, desired state, verifies), About/licenses/privacy statement.
- Tests for lifecycle/network/revoke/restore/diagnostics; no emulator/cloud requirement.

**Dependencies:** M3 (engine/transports/cache); M2 (service); M1 (settings, diagnostics/log shells).

**Deliverables:** hardened debug APK; lifecycle integration tests; diagnostic ring/export; settings screen fully functional for implemented options; updated physical checklist results.

**Acceptance criteria**
- Wi-Fi↔cellular switch and airplane mode on the A22: no crash, queries resume, state reflects `Reconnecting` only when network is lost; TUN not torn down unnecessarily; after network loss if engine cannot recover within 30 s, VPN stops visibly with Error.
- Revoke from system settings / another VPN starts: `Revoked` shown, teardown complete, no orphan notification; no auto-fight.
- Reboot with autoStart + desired Connected starts the **same** resolver (not defaults); boot with autoStart off/desired Disconnected starts nothing; third-party broadcast cannot trigger receiver (non-exported, no custom action) (`SI-11`); boot delivery limitations documented.
- Process death: reconcile banner/restore works; no silent claim of Connected.
- Diagnostics log contains no qnames by default (tested); export redacts secrets and supports preview; verbose mode warns, logs locally, resets on restart; ring caps at 1000; stats show engine `engineVersion` and build info.
- Private DNS guidance/warning observable; actual Off/Automatic/strict behavior tested and recorded on A22 (Wi-Fi + cellular) per `TESTING.md` §7, with support claims updated to observations; always-on guidance matches OS state; `POST_NOTIFICATIONS` denial doesn't crash and shows warning.
- `SI-07`, `SI-08`, `SI-15` checks pass for API 33 + static Android 14+ declarations; 16 KB alignment CI check passes; Android 14–16 hardware untested residual risk recorded.
- Full physical checklist (network, lifecycle, boot, diagnostics, Private DNS, always-on) passes on API 33.

**Tests:** network-change tests with fake network monitor + A22 device checklist; revocation/restore/stop-while-starting state tests; BootReceiver unit/static tests; diagnostics ring/privacy/redaction tests; manifest/backup/static FGS checks; A22 checklist. No emulator API 34/35 requirements.

**Risks**
- OEM battery savers/autostart managers kill FGS or block `BOOT_COMPLETED` → documented limitations, always-on VPN as reliable path, diagnostics events for restore failures.
- `START_STICKY` delivery differs across versions/OEMs → restore banner + foreground reconciliation; always-on is primary restoration path.
- Private DNS settings read may be restricted → best-effort warning only; document.
- Android 14–16 untested on hardware → static compliance (manifest/guarded code) + explicit residual risk; revisit when the owner's device/OS changes.

**Indicative effort:** M–L.

---

## M5 — Practical UI/tests, release readiness, v1.0.0

**Objective:** Complete the practical user experience (English + Persian), accessibility/RTL, documentation, tests, and release engineering, then publish v1.0.0 from a green, verified pipeline.

**Required components**
- UX completion: Dashboard final (connection status, active resolver, quick stats, error banner, honest limitations copy); Resolvers final (All/Custom, search, built-in DoT/DoH/UDP presets with honest labels, custom editor create/edit/delete/validation, secrets handling); Settings final (appearance, language en/fa, connection toggles all functional, DNS active/fallbacks, IPv6 with `ipv6=false` IPv6-DNS-bypass explanation, backup/restore, diagnostics, About/licenses/privacy, always-on/Private DNS guidance, delete-all-data); Diagnostics/Logs/About complete; onboarding final (welcome, how it works with **explicit limitations** — "intercepts DNS sent through Android's system resolver only", not "blocks all leaks" or "common resolvers"; VPN consent; notification permission; always-on and Private DNS guidance).
- No Profiles screen or profile concepts; three bottom destinations Dashboard/Resolvers/Settings; pushed Diagnostics/Logs/About/ResolverDetail/ResolverEditor.
- Empty/loading/error states everywhere; content descriptions; touch targets; large-font and RTL QA; dark/light/dynamic color; Persian/English translation completeness; no hardcoded English strings (lint/check).
- Docs: user-facing limitations (`ARCHITECTURE.md` §12), FAQ (Private DNS, always-on, encrypted DNS bypass honesty, client TCP/53 limitation, no DNSSEC validation), troubleshooting from diagnostics export; privacy statement (no telemetry, local diagnostics only); security policy/notes (`SECURITY.md` §14); license/attribution for any reused reference text/data (O-6/O-13) and dependency licenses; release notes template listing limitations honestly.
- Release engineering: R8 keep rules verified (device smoke), release checklist (`BUILD_AND_CI.md` §10), versionCode/versionName derived from tag formula, `SHA256SUMS` + `release-manifest.json` with commit/toolchains; no SBOM/AAB/Play; optional cargo-deny/verification metadata if cheap; keystore backup restore drill (restore from backup + sign a test tag) before v1.0.0 tag.
- Performance/soak validation on the A22: 30–60 min normal use; memory stable; engine RSS ≤ 24 MB; cache ≤ 8 MiB; no leaks across connect/disconnect cycles; battery acceptable.
- Resolve or explicitly record by ADR note any remaining `[OPEN]` technical items relevant to v1 (T-2 provider, T-3 codec, T-4 preset contents, T-5 TCP fallback details; T-1 pinned at M0). Record/A22-validate any remaining device opens (Private DNS modes, virtual-constant collisions, protected-socket handover, IPv6-only/NAT64, client TCP/53 UX) before v1 release claims.

**Dependencies:** M4 (hardened lifecycle/diagnostics/settings); M1–M3 (features).

**Deliverables:** **v1.0.0** release APK (arm64-v8a only) + `SHA256SUMS` + `release-manifest.json` on GitHub Releases; complete docs and privacy/security notes; release checklist archived; RC install/upgrade verified on the A22.

**Acceptance criteria**
- All v1 screens/interactions complete; all toggles have real effects; no dead controls (contrast with Phase 0 §2.3); TalkBack navigation of primary flows; Persian RTL layout verified; no missing string lint issues.
- Release APK installs on the API 33 A22 and upgrades from a v0.9 RC preserving data; signer fingerprint matches recorded value; `zipalign -c -P 16` and `apksigner` gates pass; `SHA256SUMS`/`release-manifest.json` attached; no debug/debuggable artifacts.
- Complete physical-device checklist (`TESTING.md` §7) passes; leak checks recorded for UDP/DoT/DoH; wrong-host test fails closed; manual smoke results recorded as non-gating evidence.
- `SI-01..SI-17` security matrix green or explicitly documented with accepted residual risk (matching `SECURITY.md` §12); no telemetry; privacy statement accurate.
- Performance budgets verified or deviations documented; no open P0/P1 defects; no crashes in 30-min soak; diagnostics export redaction verified; Keystore backup restore drill recorded.
- Release notes state limitations honestly: system-resolver-only coverage (virtual-DNS-only routes; no hardcoded-resolver capture), app-embedded DoH/DoT/DoQ bypass, client TCP/53 timeout limitation, MTU 1500 / 1472/1452 EDNS caps, `ipv6=false` IPv6-DNS bypass, no DNSSEC validation, VPN-down behavior without OS always-on + block, Private DNS Off/Automatic/strict behavior as tested on A22.

**Tests:** full JVM unit suite; accessibility/RTL/A22 physical checklist; upgrade test; release workflow dry run + production tag; dependency/license and release-integrity checks; soak; security matrix; no emulator/cloud gates.

**Risks**
- Scope creep (STRICT, DoQ, per-app, DNSSEC, catalog) → explicitly not scheduled; reject changes in M5 unless blocking release correctness; each would require new ADR/re-baseline.
- Signing key unavailability at release → backup verification drill before M5 tag; CI fails fast; recorded fingerprint.
- UI polish time sinks → prioritize correctness/a11y/honest copy over visual novelty.
- Limited only-API-33 hardware → Android 14–16 behavior remains statically checked/residual risk; note in release artifacts.

**Indicative effort:** M–L (including soak/release).

---

## Not scheduled / postponed until demonstrated need (ADR-017)

None of these are milestone work and none have schema/enum/config placeholders. Each requires a new ADR and roadmap re-baseline if the owner ever requests it.

| Item | Why excluded now | Revisit trigger |
|---|---|---|
| `STRICT` full-tunnel mode / userspace forwarding | Project-scale TCP/IP stack, battery/performance/testing cost; does not stop app-embedded encrypted DNS anyway | Concrete leak/coverage failure DNS-only cannot solve and owner accepts complexity |
| Client TCP/53 listener | Needs TCP state machine in TUN; upstream TC handled internally | Real client failure with 512-byte EDNS needing >512-byte answers |
| DoQ / DoH3 / DoH GET | Extra QUIC/HTTP-3 dependencies/tests; no current need | Required resolver only reachable via that transport, or blocking of UDP/53/853/TCP 443 |
| Per-app VPN | Not needed for one owner | Owner needs include/exclude specific apps |
| Remote/signed resolver catalog, Ed25519 keys, catalog crate/UI | Explicitly no public catalog; local presets/custom suffice | Sharing app with other people (new product decision) |
| Profiles, auto-select, EWMA health, background probes, circuit breaker | One active resolver + ordered fallbacks is enough | Observable failover/latency problem ordered fallbacks cannot solve |
| SPKI certificate pinning | Hostname verification + bundled roots suffice; user-hostile maintenance | Concrete resolver/MITM threat not addressed by current TLS policy |
| Telemetry/analytics/crash upload/ads/accounts/cloud | Fixed privacy constraint (O-9) | Only by explicit new decision/ADR |
| iOS/UniFFI | Android-only personal app | Owner requests another platform |
| Play/Myket/CafeBazaar/AAB/Play App Signing/SBOM/emulator/cloud test matrices | Unneeded personal overhead; GitHub Releases + A22 checklist + unit tests kept | Owner decides to publish to a store or run broader device testing |
| Russian/other languages | Owner uses English + Persian only (O-8) | Owner requests another language |
| Legacy reference-app import adapter | Owner re-enters a few resolvers manually | Many resolvers to migrate |
| Quick Settings tile, biometric app lock, `FLAG_SECURE`, blocklists, DNSSEC validation, query analytics, stale-while-revalidate, DNS cookies, 0-RTT, self-test probe | Not needed for a working personal DNS changer; each adds correctness/UX surface | Concrete need with its own ADR/threat review |

---

## Cross-milestone risk register (design-level)

| # | Risk | Affects | Likelihood | Impact | Mitigation |
|---|---|---|---|---|---|
| R1 | A22/One UI VPN/battery/autostart quirks | M2/M4/M5 | Medium | High | Physical-device checklist, diagnostics, always-on guidance, no reliance on sticky restart |
| R2 | Android 14–16 FGS/background rules untested on hardware (only API 33 phone) | Design/M4/M5 | Medium | Medium | `specialUse` + subtype, guarded starts, target 36, restore banner, static checks/code review; explicit residual risk |
| R3 | DoH bootstrap loop / protect ordering defects | M2–M3 | Medium | High | Protect-before-connect by construction + recording-protector tests; bootstrap IP only; no system resolution |
| R4 | Rust/NDK/16 KB/crypto-provider build issues | M0–M5 | Medium | Medium | Arm64 build at M0, alignment assertions, provider spike (T-2) |
| R5 | JNI callback safety/attach bugs | M2–M4 | Medium | Medium | Tiny FFI surface, panic containment, handle generations, tests; 3 callbacks only |
| R6 | Blocking of DoT/DoH on owner's networks | M3–M5 | Medium | Medium | User-visible UDP fallback policy (owner-configured); honest limitations; no circumvention promises |
| R7 | Signing key loss / identity decision (O-1) | M0/M5 | Medium | High | Decide/record in M0, backup ×2, restore drill, fingerprint gate; document upgrade limits |
| R8 | Phone-only debugging limits | All | Medium | Medium | In-app diagnostics/export, CI artifacts with symbols, optional wireless adb |
| R9 | Scope creep | All | High | Medium | Explicit non-goals/postponed table; milestone acceptance gates; ADR required to add scope |
| R9a | Virtual DNS/local TUN constants collide with LAN/phone addresses or OEM rejects them | M2/M4 | Low–Medium | High | Distinct synthetic constants (`10.111.222.1/.3`, `fd00::2/::3`); A22 route/collision test in M2/M4; change constants + contracts only if observed conflict |
| R9b | `ipv6=false` `allowFamily(AF_INET6)` behavior differs on One UI, breaking IPv6 or blocking traffic | M2/M4 | Medium | Medium | A22 device test; fallback is `ipv6=true` dual-stack; document actual behavior |
| R9c | Private DNS Automatic/strict interferes with virtual DNS on A22 (TCP/853 dropped/timeouts) | M2/M4/M5 | Medium | Medium | Measure Off/Automatic/strict; user guidance to Off/tested mode; best-effort warning; no interception promise |
| R9d | Truncation at 1472/1452 causes client TCP/53 retries that time out | M2/M3/M5 | Medium | Medium | Documented; measure frequency with real TXT/DNSSEC/SVCB queries; upstream TC handled internally; no client TCP listener in v1 |
| R10 | IPv6-only/NAT64 environments break assumptions | M2–M5 | Low–Medium | Medium | Dual-stack code, v6 fixtures, `ipv6` toggle, happy eyeballs; validate on real A22 networks where possible |
| R11 | Supply-chain compromise | All | Low–Medium | High | SHA-pinned actions, lockfiles, wrapper checksum, no third-party mirrors, optional cargo-deny/verification metadata, license check, release manifest/checksums |
| R12 | Preset staleness/inaccuracy | M1/M5 | Medium | Low | Small owner-reviewed preset list; edit repo + release; factual names only; no logos unless licensed |
| R13 | App-embedded DoH/DoT/DoQ AND hardcoded public-resolver bypass / leak expectations | M2–M5 | High | Medium | Honest UI copy ("intercepts DNS sent through Android's system resolver only"), no resolver/curated routes, limitations in README/onboarding/FAQ; no false guarantee |
| R14 | Private DNS / always-on interaction on A22 | M4/M5 | High | Medium | Best-effort warning, explicit Off/Automatic/strict guidance, device checklist recording observed behavior; never modify system settings |
| R15 | Non-blocking TUN poll/eventfd bugs (spin, missed wake, stop timeout) | M2/M4 | Low–Medium | Medium | Dedicated poll/eventfd unit+fault tests; deterministic 2 s stop; borrowed fd ownership tests |

---

## Definition of Done (applies to every milestone)

- Deliverables merged to `main` behind green CI (including the milestone's required tests).
- Acceptance criteria demonstrated with evidence: CI run link and physical-device checklist entries for milestones touching VPN/device behavior.
- Security invariants affected by the milestone have tests and are listed in milestone notes; any deviation is recorded as an ADR clarification/superseding ADR.
- Architecture docs updated (`docs/architecture/`) for any contract/behavior change; no undocumented divergence between `ARCHITECTURE.md`, `NETWORKING.md`, `SECURITY.md`, `ANDROID_INTEGRATION.md`, `RUST_CORE.md`, `BUILD_AND_CI.md`, `TESTING.md`, `ROADMAP.md`, `DECISIONS.md`, `OWNER_DECISIONS.md`.
- Known limitations are reflected in UI copy and release notes; no claim exceeds `NETWORKING.md` §16.
- Next milestone's dependencies are unblocked.

---

## Open roadmap questions

1. `[RESOLVED 2026-12-31]` Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8; recorded in `OWNER_DECISIONS.md` §3. M0 authorized.
2. `[RESOLVED 2026-12-31]` T-1 toolchain pins recorded in `DECISIONS.md` §3.2 and `BUILD_AND_CI.md` §3 (Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, build-tools 36.0.0, NDK 28.2.13676358, Rust 1.101.0, cargo-ndk 4.1.2); CI validates installation.
3. `[OPEN]` T-2 Rust TLS provider: `ring` vs `aws-lc-rs` for rustls on `aarch64-linux-android` — M0/M2 build spike; switch is dependency-only and does not change TLS policy.
4. `[OPEN]` Owner availability/cadence and whether M1 (Kotlin shell) and M2 (Rust/UDP VPN) overlap after M0 freezes contracts; the sequence is dependency-ordered, not calendar-committed.
5. `[ASSUMPTION]` The Galaxy A22 remains the owner's primary device through v1.0.0; if the owner replaces it or upgrades Android, re-run the M4 static/design checklist and revisit O-12 with a new decision record.
