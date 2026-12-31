# AetherDNS — Build, CI, and Mobile-Only Development (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `ARCHITECTURE.md` §3/§10, `SECURITY.md` §10, `ANDROID_INTEGRATION.md` §1/§2, `RUST_CORE.md` §2/§3, `OWNER_DECISIONS.md` (O-1/O-2/O-6/O-7/O-13), `DECISIONS.md` (ADR-007/008/011/012/013/014/015/018)
**Grounding:** Phase 0 audit §§1.5, 7; direct environment check on 2026-12-31 (below); routing review corrections per `NETWORK_ROUTING_REVIEW.md` (historical record).
**v2.2 sign-off:** O-1/O-2/O-6/O-13 approved and O-3/O-4/O-5/O-7/O-8 confirmed (see `OWNER_DECISIONS.md` §3). T-1 toolchains are pinned below; O-7 is fixed at compileSdk/targetSdk 36 with no 35 fallback. §9 signing procedure is clarified: PKCS12 single-password semantics, immediate M0 backup/restore verification, protected `release` environment, canonical 64-character lowercase hex certificate fingerprint, and key→backup→verify→record→GitHub-secrets ordering.
**v2.1 revision:** Removed `curated-routes.json` from the repository/assets; asset tests validate only `presets.json` and assert no route asset; SI-17 and updated limitation copy added to release checklist/notes.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Verified development environment (2026-12-31)

| Item | State | Source |
|---|---|---|
| Device | Samsung Galaxy A22, Android 13 (API 33), `aarch64`, 5.6 GB RAM (~2 GB available), ~50 GB free storage | `uname -m`, `getprop`, `free`, `df` on device |
| Termux tools | `git` present; Node/npm/Bun present from the reference work (not needed by AetherDNS) | `command -v` |
| Missing tools | `rustc`, `cargo`, `java`, `gradle`, `gh`, `adb`, `sdkmanager`, `keytool`, `apksigner` — **not installed** | `command -v` |
| Reference repo | `dnschanger-mobile` @ `74d7aa1`, clean tree; Gradle wrapper points at `gradle-9.0-milestone-1`, third-party Maven mirror `maven.myket.ir` first, tracked `local.properties` | re-verified from source |
| Network reach to registries | crates.io API reachable; Maven Central reachable; Google Maven (`dl.google.com`/`maven.google.com`) returned 404/301 in this environment | `curl` on 2026-12-31 |
| Verified tool versions | Gradle **9.9.4** (services.gradle.org "current"), Kotlin **2.5.0** (Maven Central latest stable), Rust crates per `RUST_CORE.md` §3 | registry metadata |

**Consequence `[VERIFIED]`:** the phone cannot be the build host (no JDK/Gradle/SDK/NDK; ~2 GB free RAM). The architecture keeps the phone as **editor + git client + Rust unit-test host (optional) + physical test device**, and GitHub Actions as the **only** build/sign/release environment. No desktop is required at any point. `[DECISION]` ADR-015.

---

## 2. Repository layout

The design documents live outside the reference repository today (`~/aetherdns-design`). In the new AetherDNS repository they move to `docs/architecture/` (split `SECURITY.md` vs root security policy as convenient; the owner decides at M0).

```
aetherdns/
├── .github/
│   └── workflows/
│       ├── ci.yml                 # PR/push: Rust checks, arm64 native build, Gradle checks, debug APK
│       └── release.yml            # tag v* or dispatch: signed release, verification, checksums, Release
├── docs/architecture/             # these design documents (incl. OWNER_DECISIONS.md)
├── android/
│   ├── settings.gradle.kts        # repositories: google(), mavenCentral() only; modules :app, :core
│   ├── build.gradle.kts
│   ├── gradle.properties
│   ├── gradle/
│   │   ├── libs.versions.toml     # single version catalog
│   │   ├── wrapper/gradle-wrapper.properties   # Gradle 9.9.4 + distributionSha256Sum
│   │   └── verification-metadata.xml           # optional but recommended dependency checksums
│   ├── gradlew                    # mode 100755 in git
│   ├── gradlew.bat
│   ├── app/                       # :app — Application, MainActivity, Compose, ViewModels, data, VPN, native bridge, DI
│   │   ├── src/main/AndroidManifest.xml
│   │   ├── src/main/assets/presets.json        # immutable built-in resolver presets (only resolver asset; no route list in v2.1)
│   │   ├── src/main/java/app/aetherdns/...
│   │   ├── src/test/...                        # JVM unit tests (validation, state machine, import/export, assets)
│   │   └── src/androidTest/...                 # optional local instrumentation; not a CI gate
│   └── core/                      # :core — pure Kotlin JVM library, no Android imports
│       ├── build.gradle.kts
│       └── src/main/java/app/aetherdns/core/... # Resolver, DnsProtocol, VpnState, AetherError, validation, state machine, schema helpers
├── rust/
│   ├── Cargo.toml / Cargo.lock / rust-toolchain.toml / deny.toml (optional)
│   ├── crates/
│   │   ├── aetherdns-core/        # modules proto, tun, transport, resolver, config
│   │   ├── aetherdns-ffi/         # cdylib `aetherdns_core`: C ABI + JNI shim (only unsafe)
│   │   └── aetherdns-testkit/     # dev-only fixtures
│   └── fuzz/                      # cargo-fuzz targets (optional smoke)
├── scripts/
│   ├── verify-native-alignment.sh # 16 KB page-size check with llvm-readelf
│   └── build-native.sh            # cargo-ndk wrapper used in CI (and locally if available)
├── .gitignore                     # local.properties, *.jks, *.b64, keystore props, jniLibs outputs, build dirs, target/
└── README.md, LICENSE
```

Responsibilities:

| Directory | Responsibility |
|---|---|
| `.github/workflows` | Single source of truth for all builds, tests, signing, releases |
| `android/app` | Composition root, Compose UI, ViewModels, repositories, VPN service/controller, native bridge, assets |
| `android/core` (`:core`) | Pure Kotlin domain types, validation, state machine, error mapping, import/export schema helpers; no Android imports |
| `rust/crates/aetherdns-core` | Data plane modules (`proto`, `tun`, `transport`, `resolver`, `config`) |
| `rust/crates/aetherdns-ffi` | C ABI + thin JNI shim; the only unsafe crate |
| `rust/crates/aetherdns-testkit` | Dev/fixture only |
| `scripts/` | Reproducible helpers; no secrets |

Not present in AetherDNS: `node_modules`, `package.json`, Capacitor, WebView assets, `local.properties`, third-party Maven mirrors, committed `.so` binaries, committed keystores or signing configs with embedded passwords, catalog/signature tooling, SBOM tooling, AAB/Play metadata, emulator jobs.

---

## 3. Toolchain matrix and compatibility requirements

| Component | Version / requirement | Verification status |
|---|---|---|
| JDK | **17** (Eclipse Temurin) | `[DECISION]` baseline for AGP/Gradle and consistent CI behavior |
| Gradle | **9.9.4** via wrapper; `distributionSha256Sum` set; `gradlew` executable in git | `[VERIFIED]` current at 2026-12-31 |
| Kotlin | **2.5.0** (`org.jetbrains.kotlin.android`, `org.jetbrains.kotlin.plugin.compose`, `kotlinx.serialization` plugin) | `[VERIFIED]` latest stable on Maven Central 2026-12-31 |
| Android Gradle Plugin | **9.5.3** (stable, compatible with Gradle 9.9.x, compileSdk 36, Kotlin 2.5.0, JDK 17) | `[VERIFIED]` Google Maven metadata mirrored 2026-12-31; pinned in `libs.versions.toml` |
| Compose | Compose BOM **2026.06.01** (Material 3, `ui`, `ui-tooling-preview`); `activity-compose` **1.13.1**; `lifecycle-runtime-compose` **2.10.0**; `navigation-compose` **2.9.8** (M1+); `datastore-preferences` **1.3.0** (M1+); `core-ktx` **1.18.0** | `[VERIFIED]` Google Maven metadata and AAR metadata inspected 2026-12-31; newest API-36-compatible pins in `libs.versions.toml` |
| Android SDK | `compileSdk 36`, `targetSdk 36`, `minSdk 33`; build-tools **36.0.0**; platform `android-36` | `[DECISION]` ADR-007; versions pinned in CI; SDK 36 tooling must be installed (no 35 fallback) |
| Android NDK | **28.2.13676358** (r28c; 16 KB-aligned linkers) | `[DECISION]` pinned at M0; only the CI Rust job installs it — AGP does **not** invoke the NDK |
| Rust | Stable **1.101.0** (2026-12-22), pinned in `rust-toolchain.toml` (edition 2024); target `aarch64-linux-android`; components `rustfmt`, `clippy` | `[VERIFIED]` static.rust-lang.org channel 2026-12-31; pinned in repo |
| cargo-ndk | **4.1.2** | `[VERIFIED]` crates.io |
| cargo-deny / cargo-audit | Optional CI gate if cheap to maintain; policy in `deny.toml` | `[DECISION]` (useful optional; lockfiles are mandatory regardless) |
| cargo-fuzz | Nightly toolchain pinned separately (only for optional fuzz smoke); not a PR gate | `[DECISION]` |
| Node / Bun | **Not required** — no web toolchain in AetherDNS | — |
| Runner image | `ubuntu-24.04` (recorded in release manifest); all Actions pinned by full commit SHA | `[DECISION]` |

Compatibility rules:

- `settings.gradle.kts` declares repositories in order **`google()` then `mavenCentral()` only**, with `repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)`. No third-party mirrors (the reference's `maven.myket.ir` is explicitly removed; Phase 0 F-13).
- `gradle/verification-metadata.xml` is recommended at M0; builds fail on unverified artifacts if enabled.
- `libs.versions.toml` is the only place versions appear; no dynamic versions (`+`, `latest.release`).
- **SDK 36 compatibility (2026-12-31):** Compose 1.12+/1.13+, `core-ktx` 1.19+/1.20+, `lifecycle` 2.11+, and `navigation-compose` 2.10+ declare `minCompileSdk=37` in their AAR metadata. To preserve O-7 (`compileSdk 36`, `targetSdk 36`, no silent fallback), M0 pins the newest stable releases compatible with API 36: Compose BOM **2026.06.01** (Compose 1.11.4 / Material3 1.4.0, `minCompileSdk=35`), `core-ktx` **1.18.0** (`minCompileSdk=36`), `activity-compose` **1.13.1** (`minCompileSdk=36`), `lifecycle-runtime-compose` **2.10.0** (`minCompileSdk=35`), `navigation-compose` **2.9.8** (`minCompileSdk=35`), `datastore-preferences` **1.3.0** (`minCompileSdk=34`). `ci.yml` fails if SDK platform 36 is missing; it never falls back to 35 or upgrades compileSdk silently.
- M0 pinned versions (T-1 resolved): Gradle 9.9.4 (SHA-256 `b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b`), AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, AndroidX core-ktx 1.18.0 / activity-compose 1.13.1 / lifecycle-runtime-compose 2.10.0 / datastore-preferences 1.3.0 / navigation-compose 2.9.8, Rust stable 1.101.0, cargo-ndk 4.1.2. Google Maven is reachable from GitHub Actions even though it returned 404 from the Termux environment; CI installs/validates `platforms;android-36`, `build-tools;36.0.0`, and `ndk;28.2.13676358`.
- `SOURCE_DATE_EPOCH` derived from the commit; Rust path remapping (`--remap-path-prefix`) for stable artifacts. Android builds are **not** bit-for-bit reproducible (signing, AGP packaging); the goal is source→artifact traceability (commit, lockfiles, toolchain versions, checksums in `release-manifest.json`), not byte-identical rebuilds.

---

## 4. Exact native build targets

| Target triple | ABI | Android API | Used for | Packaged into |
|---|---|---|---|---|
| `aarch64-linux-android` | `arm64-v8a` | 33 | **Only packaged target**; debug and release APKs | Release + debug |
| `x86_64-unknown-linux-gnu` | host | — | `cargo test`, `clippy`, fixtures, fuzzing on CI | Not packaged |
| Termux host | host aarch64 (Termux rustc) | device API 33 | Optional local `cargo test` of pure core modules (no Android fds) | Not packaged |

- Output: `libaetherdns_core.so` from `aetherdns-ffi` (`crate-type = ["cdylib", "rlib"]`; `rlib` so the C ABI can be tested from Rust).
- Build command (wrapped by `scripts/build-native.sh`):

```sh
# in rust/
cargo ndk -t arm64-v8a --platform 33 \
  -o ../android/app/src/main/jniLibs \
  build --release --locked -p aetherdns-ffi
```

- `android/app/src/main/jniLibs/` is **generated and gitignored**; CI copies the `.so` there; the Gradle build fails with a clear message if `arm64-v8a/libaetherdns_core.so` is missing.
- **Packaged native-library allow-list (M1):** `lib/arm64-v8a/libaetherdns_core.so`, the pinned AndroidX Compose graphics helper `lib/arm64-v8a/libandroidx.graphics.path.so`, and the pinned DataStore shared-counter library `lib/arm64-v8a/libdatastore_shared_counter.so`; no other ABI or `.so` is accepted by `verify-release-apk.sh`. The release workflow checks 16 KB LOAD alignment for every packaged `.so`.
- **16 KB page-size alignment (Android 15+):** linker arguments `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` are set in `.cargo/config.toml` for Android targets (NDK r28+ defaults are compatible, but the flag is explicit and verified). CI runs `llvm-readelf -l libaetherdns_core.so` and asserts every `LOAD` segment has `Align 0x4000`; release verification also runs `zipalign -c -P 16 -v 4` on the APK. `[OPEN]` confirm transitive C/asm code (crypto provider) is 16 KB compatible in the M0/M2 spike.
- **Crypto provider:** start with rustls `ring` provider if it cross-compiles cleanly with cargo-ndk; `aws-lc-rs` needs CMake and more NDK integration. `[OPEN]` from `RUST_CORE.md` §3.1; resolved in the M0/M2 CI spike.
- **R8/ProGuard:** release builds enable `minifyEnabled true` and `shrinkResources true`; keep rules preserve `app.aetherdns.native.NativeBridge` native methods (name-based JNI lookup) and `kotlinx.serialization` generated serializers. A missing keep rule is caught by the M2 physical-device smoke.
- **Symbolication:** release `.so` is built with `strip = "debuginfo"`; the unstripped `.so` is uploaded as a CI artifact (not shipped) keyed by commit, and R8 `mapping.txt` is retained as a CI artifact (not a release asset by default).

---

## 5. Gradle build configuration (requirements)

- Modules exactly as `ARCHITECTURE.md` §3.1: **`:app`** (Android application) and **`:core`** (pure Kotlin JVM library, no Android imports). No additional modules without an ADR.
- `:app` depends on `:core`; `:core` depends on nothing Android.
- Application ID `app.aetherdns` (O-1 approved); debug build uses `applicationIdSuffix = ".debug"` and `versionNameSuffix = "-debug"` so a debug build can coexist with a release build on the phone (separate VPN consent, separate data). `[DECISION]` (detail of ADR-008).
- Signing: release signing config reads `AETHERDNS_KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`; if any is missing or empty the Gradle build **fails** with a clear message (fixes the reference's `!= null` bug). PKCS12 uses one password for store and key: `KEYSTORE_PASSWORD` and `KEY_PASSWORD` must be equal and non-empty (Gradle fails if they differ). No fallback to debug signing. No keystore path or password in the repo.
- `allowBackup=false`, `dataExtractionRules` and `fullBackupContent` excluding everything; `usesCleartextTraffic=false`; manifest per `ANDROID_INTEGRATION.md` §2.1 and `SECURITY.md` §7.
- Release variant packages **only `arm64-v8a`** (`abiFilters += "arm64-v8a"` in both debug and release; debug uses the same ABI so the owner tests what ships). No `x86_64` packaging.
- Lint: `lintDebug` gating with `warningsAsErrors` for selected issues (manifest/exported/permissions/NewApi at minimum); no lint baseline without review.
- No KSP/KAPT/Hilt/Dagger; Compose compiler via the Kotlin Compose plugin; `BuildConfig` enabled only for version/build SHA fields.
- Versioning: `versionName = <tag without v>`; `versionCode = major*10000 + minor*100 + patch` (e.g. `1.0.0 → 10000`, `1.2.3 → 10203`), computed from the tag and validated in CI; no manual version bumps in source for release builds (a `version.properties` fallback for local debug).
- Asset tests in JVM unit tests validate `presets.json` and JSON schema encapsulation, and assert no `curated-routes.json`/route-list asset exists; no separate catalog crate/CLI. Builder contract tests cover virtual-DNS-only routes and `allowFamily(AF_INET6)`. Native library builds must keep the shared TUN constants contract test in CI.

---

## 6. Phone-only development workflow

### 6.1 One-time Termux setup (phone)

```sh
pkg update && pkg upgrade
pkg install git openssh                 # required
pkg install rust                        # optional: local cargo fmt/clippy/test of pure crates
# optional only:
pkg install openjdk-17                  # keytool for keystore generation/backup checks
pkg install android-tools               # adb for wireless debugging of the same phone
ssh-keygen -t ed25519 -C "aetherdns-phone"
# add ~/.ssh/id_ed25519.pub to GitHub → Settings → SSH keys
git clone git@github.com:<owner-or-org>/aetherdns.git
```

No NDK, Android SDK, Gradle, or Kotlin compiler is installed on the phone. Kotlin/Gradle/NDK compilation is exclusively a CI function.

### 6.2 Daily loop

1. Create a feature branch from `main` (`git switch -c feat/<topic>`).
2. Edit with OpenCode/Termux.
3. Fast local checks (only if `rust` is installed; otherwise skip to push):
   - `cd rust && cargo fmt --all -- --check`
   - `cargo clippy --workspace --all-targets -- -D warnings` (if clippy is available)
   - `cargo test --workspace --locked` — pure core modules only; no Android, no TUN fd; may be slower on the phone but runs offline.
4. Commit, push, open a PR (GitHub web UI on the phone or `gh` if installed).
5. CI runs everything (§7). Read logs in the phone browser; push fixes until green.
6. Download the **PR debug APK artifact** on the phone (GitHub Actions run page → Artifacts, or `gh run download`), install with the system package installer (or `adb install -r` over same-device wireless debugging), and run the on-device checklist (`TESTING.md` §7).
7. Merge with green CI and a passing checklist; tag for release (§8/§10).

`[ASSUMPTION]` GitHub Actions artifacts are downloadable directly in the phone browser without authentication friction; if not, `gh run download` with a fine-grained PAT stored in `~/.config/gh/hosts.yml` is the fallback.

### 6.3 Optional on-phone debugging

- `adb` wireless debugging (`Developer options → Wireless debugging → Pair device`) or loopback connection to the same device; the primary debugging channel is the **in-app diagnostic ring** exported via SAF (`SECURITY.md` §9), not logcat.
- On-device `logcat` can be read with `adb logcat -s AetherDNS` when wireless debugging is paired. Native crash symbolication uses the CI-uploaded unstripped `.so` + `ndk-stack`; not done on the phone (no NDK).
- The only physical test device is the API 33 Galaxy A22. Validation of Android 14–16 behavior is code review + CI compile only; this residual risk is recorded in `OWNER_DECISIONS.md` O-12 and `SECURITY.md` §12.

---

## 7. GitHub Actions — continuous integration (`ci.yml`)

Triggers: `pull_request`, `push` to `main`, `workflow_dispatch`. Also exposed as `workflow_call` so `release.yml` reuses exactly the same checks.

Global settings: `permissions: contents: read`, `concurrency: group=ci-${{ github.ref }}, cancel-in-progress=true`, `timeout-minutes: 45` per job, `persist-credentials: false` on checkout, all actions pinned to full commit SHAs with a version comment. No scheduled workflow, no emulator job.

| Job | Depends on | Steps | Gating |
|---|---|---|---|
| `rust-checks` | — | checkout; Rust toolchain (stable + `rustfmt`, `clippy`); `cargo fmt --all -- --check`; `cargo clippy --workspace --all-targets --locked -- -D warnings`; `cargo test --workspace --locked`; optional `cargo deny check` / `cargo audit` if configured | **Required** |
| `native-android` | `rust-checks` | install NDK (pinned), Rust `aarch64-linux-android` target, cargo-ndk 4.1.2; run `scripts/build-native.sh`; `scripts/verify-native-alignment.sh` (asserts 0x4000 LOAD alignment); upload `native-libs` artifact (`arm64-v8a` only) | **Required** |
| `android-build` | `native-android` | JDK 17 Temurin; Gradle setup with caching; download `native-libs` into `android/app/src/main/jniLibs`; `./gradlew --no-daemon --stacktrace lintDebug testDebugUnitTest assembleDebug`; upload debug APK, lint results, test reports | **Required** |
| `fuzz-smoke` (optional) | — | manual `workflow_dispatch` only or local: cargo-fuzz 30 s per target (`dns_query`, `dns_response`, `tun_packet`, `config_json`), from M2 as targets land | Not a PR gate |
| `dependency-review` (optional) | — | on `pull_request` only; advisory/license check if configured | Useful optional |

Notes:

- No job writes to the repository or touches secrets on `pull_request` (fork PRs receive no secrets). Release signing only runs in `release.yml` under a protected `release` environment.
- Caching: Rust registry + `target/` (keyed on lockfile/toolchain), Gradle wrapper + caches (keyed on version catalog/verification metadata); caches never contain keystores.
- Artifacts retention: debug APK 14 days; test/lint reports 14 days; unstripped native symbols 90 days; release assets are attached to GitHub Releases (permanent).
- No emulator/instrumentation job; physical testing on the owner's A22 is the release gate (`TESTING.md` §7).

---

## 8. GitHub Actions — release (`release.yml`)

Triggers: push of tags matching `v[0-9]+.[0-9]+.[0-9]+*` (including prerelease suffixes), and `workflow_dispatch` with `version` (must match an existing tag) and `prerelease` boolean. `environment: release` (required reviewers optional for one owner), `permissions: contents: write` only in the publish job, concurrency group `release` (no parallel releases).

Pipeline:

1. **Validate** — tag exists, commit is on `main`, semver parses, versionCode derived (`major*10000 + minor*100 + patch`) and > last release versionCode, `versionName` = tag without `v`.
2. **Reuse CI** — call `ci.yml` (`workflow_call`) so the release is built from the same checks; abort on any failure.
3. **Build native** — arm64-v8a only for the release APK; build with `--locked`, record rustc version, cargo-ndk version, NDK version, git SHA; upload unstripped symbols as a workflow artifact; verify 16 KB alignment.
4. **Signing material** — decode `ANDROID_KEYSTORE_BASE64` into `$RUNNER_TEMP/aetherdns-release.p12` (never inside the workspace); export `AETHERDNS_KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. **Fail fast** if any secret is empty. Decode is a shell check, not Gradle's env-null quirk.
5. **Build release** — `./gradlew --no-daemon assembleRelease`. The APK contains `arm64-v8a` only.
6. **Verify artifact** — `apksigner verify --verbose --print-certs app-release.apk`; compare signer certificate SHA-256 with the `AETHERDNS_CERT_SHA256` repository variable (non-secret) and fail on mismatch; `zipalign -c -P 16 -v 4`; verify `versionCode`/`versionName` via `aapt2 dump badging`; verify manifest does not include debug flags (`debuggable=false`, `allowBackup=false`); verify APK contains only the approved arm64-v8a native libraries and no other ABI; assert manifest permissions/services/receivers match the approved allow-list.
7. **Provenance and checksums** — generate `SHA256SUMS` for the APK; `release-manifest.json` with `{tag, commit, versionName, versionCode, rustc, cargo-ndk, ndk, jdk, gradle, agp, kotlin, composeBom, runnerImage, workflowRunId, certSha256}`; R8 mapping file retained as a CI artifact (not attached to the public release if it reveals internals; owner may choose to attach).
8. **Publish** — create GitHub Release via `gh release create` with generated notes (`--generate-notes` or a curated changelog), attach APK, `SHA256SUMS`, `release-manifest.json`; mark prerelease when requested or when the tag has a prerelease suffix. No secrets are echoed in logs; the keystore is deleted in an `always()` step.
9. **No store upload** — no Play/AAB/Myket/CafeBazaar step (O-2).

Required secrets/variables (configure via GitHub phone UI or `gh secret set` / `gh variable set`):

| Name | Type | Purpose |
|---|---|---|
| `ANDROID_KEYSTORE_BASE64` | secret | Base64 of the PKCS12 release keystore |
| `KEYSTORE_PASSWORD` | secret | Keystore password |
| `KEY_ALIAS` | secret | `aetherdns-release` |
| `KEY_PASSWORD` | secret | Key password |
| `AETHERDNS_CERT_SHA256` | variable | Expected signer cert SHA-256; CI fails on mismatch |

---

## 9. Signing-key strategy without a PC (`[DECISION]` ADR-008, **O-1 approved 2026-12-31**)

1. **Identity:** new application ID `app.aetherdns`, new dedicated keystore; do **not** reuse `com.dnschanger.app` or the reference author's self-signed `CN=dns` key (fingerprint `4bfdf4c2…1e96f`, Phase 0 §1.5), which is not in the repo. No in-place upgrade from the reference app is possible; the owner re-enters a few resolvers manually (no legacy import adapter).
2. **Generate on the phone** (one-time; requires `pkg install openjdk-17`), with the password entered silently into an environment variable (never on the command line/history):

```sh
read -rsp 'Release keystore password: ' KEYSTORE_PASSWORD; echo
export KEYSTORE_PASSWORD
keytool -genkeypair -v -storetype PKCS12 -keystore "$HOME/.aetherdns-signing/aetherdns-release.p12" \
  -keyalg RSA -keysize 4096 -validity 10000 -alias aetherdns-release \
  -dname "CN=AetherDNS Release, O=AetherDNS" \
  -storepass:env KEYSTORE_PASSWORD -keypass:env KEYSTORE_PASSWORD
chmod 600 "$HOME/.aetherdns-signing/aetherdns-release.p12"
```

   **PKCS12 password semantic:** the keystore and key share one password. Set both GitHub secrets `KEYSTORE_PASSWORD` and `KEY_PASSWORD` to this same value; the release workflow fails if either is empty or if they differ. `KEY_ALIAS` is `aetherdns-release`. The canonical certificate fingerprint is the SHA-256 of the DER certificate as **64 lowercase hex characters** (no colons/spaces); `keytool -list -v` and `apksigner verify --print-certs` outputs are normalized (colon/whitespace removed, lowercased) before comparison.
3. **Back up immediately (two secure off-device places):** copy the `.p12` and the password to at least two secure off-device places (e.g., password manager plus an encrypted offline copy). **At M0, restore one backup to a separate location, list the certificate with `keytool`, and compare the SHA-256 against the original** before relying on GitHub secrets. Losing the key means the app can never be updated on installed phones; a new key requires a new application ID and uninstall/reinstall.
   **M0 status (2026-12-31):** owner confirmed the release keystore backup was created and SHA-256 verified on the microSD card; the local original was re-opened with the saved password and its certificate SHA-256 matched the recorded fingerprint before uploading to GitHub encrypted secrets. Keystore file, password, and base64 are never committed or echoed.
4. **Record the fingerprint at M0** in the table below and set the non-secret `AETHERDNS_CERT_SHA256` variable to the canonical 64-character lowercase hex value. **M0 status (2026-12-31):** recorded in this table and `SECURITY.md`; the four signing credentials are stored as **environment secrets** on the protected `release` environment (`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), and `AETHERDNS_CERT_SHA256` is an environment variable; no signing credential is stored at repository scope or in the working tree. Never commit `*.p12`, `*.jks`, `*.b64`, keystore properties, or passwords; `.gitignore` blocks them. Delete temporary files from the phone after uploading, and never echo base64/passwords in CI logs or artifacts.
5. **GitHub secrets/CI ordering:** generate key → make two backups → verify restored backup + fingerprint → record fingerprint in docs → set GitHub secrets/variable → create/protect the `release` environment (required reviewer = owner; deployment branch/tag policy only `main` and `v*` tags) → run the `v0.0.x` prerelease dry run with the real key. **M0 status (2026-12-31):** ordering complete; protected `release` environment has required reviewer `thexracc` and deployment policies `main` (branch) and `v*` (tag). Signing secrets/variable are referenced only by the release signing job; workflows use least-privilege permissions (`contents: read` by default; `contents: write` only in the publish job). CI fails if any signing secret/variable is missing/empty, rejects unequal `KEYSTORE_PASSWORD`/`KEY_PASSWORD`, verifies the decoded keystore certificate SHA-256 and the APK signer SHA-256 against `AETHERDNS_CERT_SHA256` before publishing, and deletes the temporary keystore in an `always()` step. `release.yml` supports `workflow_dispatch` `dry_run=true`, which builds/signs/verifies/uploads workflow artifacts and skips the `publish` job; tag pushes still publish.
   **Dry-run verification (2026-12-31):** workflow run `53023649775` on commit `6930df82ba2738f39b1b2da16304d5560a5c8d1c` passed all validation, CI reuse, signed-release build, fingerprint, 16 KB zipalign/LOAD alignment, manifest/ABI allow-list, checksum, and artifact-upload steps; the `publish` job was skipped and no GitHub Release was created. Uploaded `SHA256SUMS` verified locally (`aetherdns-0.0.1-rc1-arm64-v8a.apk`: `13dc9ca44491f5a7751028107c351d9f6a5ca70f077919e30a787e31e4f21563`), `release-manifest.json` reported Rust 1.101.0 and the canonical certificate SHA-256, logs contained no keystore/password material, and the temporary keystore deletion step ran.
6. **Fingerprint table:**

| Item | Value |
|---|---|
| Release keystore alias | `aetherdns-release` (PKCS12, RSA 4096, validity 10000 days) |
| Signer certificate SHA-256 | `a2a4547e41fa9be786d3a8cd759e5be9a7ebfc845ec6dfc7d45321ff150a8d0d` (canonical 64-char lowercase hex; set in `AETHERDNS_CERT_SHA256` and matched in `SECURITY.md` / release manifest) |
| First release signed with it | M0 `v0.0.x` prerelease dry run verified 2026-12-31 (run `53023649775`, commit `6930df8`; workflow artifacts only, no GitHub Release published); first stable release M5 `v1.0.0` uses the same key |

7. **Rotation/compromise:** there is no Play App Signing (no store distribution). If the signing key is lost or compromised, publish a new release under a new application ID + new key and reinstall (documented in `SECURITY.md` §14). APK Signature Scheme v3 rotation is not planned for v1.

## 10. Versioning, release process, and gates

- **Semantic versioning** on tags: `vMAJOR.MINOR.PATCH[-prerelease]`; versionCode formula above; every release comes from a green `release.yml` run. Annotated/signed tags are recommended but optional for a single owner.
- **Release checklist** (all required before tagging):
  1. All M-exit acceptance criteria for the target milestone met and recorded in `ROADMAP.md`.
  2. CI green on `main`.
  3. Physical-device checklist (`TESTING.md` §7) signed off on the debug/RC build from the same commit (owner's API 33 phone).
  4. `SECURITY.md` invariants SI-01..SI-17 reviewed against the diff; any new exception recorded.
  5. `docs/architecture` updated for any decision changed during implementation (ADR status/changelog).
  6. Keystore secrets present; `AETHERDNS_CERT_SHA256` matches; keystore backup/restore verified at M0 (and again before v1.0.0 if the key or backup changes).
  7. Tag created on the reviewed commit; release workflow publishes APK + checksums + manifest; install the published APK over the previous version and verify upgrade preserves data.
- **Release cadence:** milestone-based, not time-based; hotfix releases allowed from `main` with the same pipeline.
- **Artifact naming:** `aetherdns-<version>-arm64-v8a.apk`, `SHA256SUMS`, `release-manifest.json`.
- **Changelog:** curated `CHANGELOG.md` or generated notes; release notes must list user-visible limitations (`ARCHITECTURE.md` §12) when relevant (e.g. "captures only DNS sent through Android's system resolver; hardcoded resolvers/spoof/DoH/DoT bypass; client TCP/53 times out; MTU caps 1472/1452; Private DNS strict unsupported").

---

## 11. Failure modes and operational notes

| Risk | Mitigation in this design |
|---|---|
| Google Maven / Maven Central outage blocks builds | Repositories pinned; Gradle cache in CI; no third-party mirrors; exact versions; build failures are visible on PRs |
| Phone cannot compile Kotlin/native | CI-only build; phone only edits/tests Rust (optional); debug APK downloaded as artifact |
| GitHub Actions minutes/cost (private repo) | CI on PRs and `main`; no emulator/scheduled jobs; concurrency cancels stale runs; public repo is an option (O-2) |
| Supply chain via actions/crates/Gradle | Full-SHA action pins, lockfile, optional `cargo deny/audit`, recommended Gradle verification metadata, no `pull_request_target` |
| Signing key loss or leak | Offline backup ×2, secrets only in GitHub, no local copies in repo, CI verifies cert fingerprint, incident procedure in `SECURITY.md` §14 |
| Toolchain drift (Gradle/AGP/Kotlin) | Version catalog + wrapper checksum + release manifest; upgrades are deliberate PRs verified by CI, one major at a time |
| 16 KB page-size regression | Explicit linker flags + CI `llvm-readelf` assertion + `zipalign -P 16` |
| Artifact not traceable to source | Release manifest records commit/toolchains; tag only from `main`; checksums published |
| Android 14–16 behavior untested | Guarded code paths + manifest; residual risk tracked; revisit when device/OS changes |

---

## 12. Open build questions

1. `[RESOLVED 2026-12-31]` T-1 pinning: Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0, Compose BOM 2026.06.01, AndroidX pins listed in §3, build-tools 36.0.0, NDK 28.2.13676358, Rust stable 1.101.0, cargo-ndk 4.1.2; recorded in `libs.versions.toml`, `rust-toolchain.toml`, `gradle-wrapper.properties`, and release manifest. Optional cargo-deny/cargo-audit/cargo-fuzz versions remain optional/non-blocking and are not in the M0 skeleton.
2. `[RESOLVED 2026-12-31]` Release keystore fingerprint — `a2a4547e41fa9be786d3a8cd759e5be9a7ebfc845ec6dfc7d45321ff150a8d0d` recorded in §9; protected `release` environment and GitHub encrypted secrets configured; signed dry-run workflow verified (run `53023649775`, publish skipped, no GitHub Release published).
3. `[OPEN]` `ring` vs `aws-lc-rs` for rustls on Android cross-compilation (also `RUST_CORE.md` §3.1, T-2).
4. `[OPEN]` Whether to enable `gradle/verification-metadata.xml` and/or `cargo deny/audit` in CI given phone-only maintenance (recommended if cheap).
5. `[OPEN]` Whether to attach the R8 mapping file to public releases or keep it as a CI artifact only.
6. `[OPEN]` Whether annotated/signed git tags are enforced via tag protection (recommended if easy to do from the phone).
7. `[RESOLVED]` Public repository (O-2 approved); standard GitHub-hosted Actions minutes apply. Keep the required jobs lean.
8. `[VERIFIED 2026-12-31]` `cargo-ndk 4.1.2` CLI flags (`-t`, `--platform`, `-o`) behave as documented; `--platform` (or `-P`) is the API-level flag, while `-p` is passed through to Cargo as `--package`.
