# AetherDNS — Security Architecture (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `NETWORKING.md` (leak analysis), `ANDROID_INTEGRATION.md` (service/FFI), `DECISIONS.md` (ADR-005/011/013/014/018), `OWNER_DECISIONS.md` (O-3/O-5/O-9)
**Grounding:** Phase 0 audit §§3–4; verified reference defects F-04 (DoT hostname unused), F-05 (protect after connect), F-08 (plaintext backup), F-12 (unsigned catalog), F-18 (FGS type), F-19 (LICENSE corruption); Android routing/Private DNS observations in `NETWORK_ROUTING_REVIEW.md` (historical record).
**v2.2 sign-off:** Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3). Signing procedure clarified: PKCS12 single password (`KEYSTORE_PASSWORD` == `KEY_PASSWORD`), immediate M0 backup/restore verification, protected `release` environment, canonical 64-char lowercase hex certificate SHA-256. **M0 signing status (2026-12-31):** release certificate SHA-256 `a2a4547e41fa9be786d3a8cd759e5be9a7ebfc845ec6dfc7d45321ff150a8d0d`; owner confirmed off-device microSD backup SHA-256 verified; credentials stored only as protected-`release` environment secrets; signed dry-run workflow verified 2026-12-31 (run `53023649775`, commit `6930df8`, signer fingerprint and 16 KB/manifest/ABI checks passed, temporary keystore deleted, publish job skipped, no GitHub Release published).
**v2.1 revision:** Leak guarantees narrowed to virtual-DNS-only routing (system resolver only; no resolver/curated route capture); adds SI-17; adds Private DNS, client TCP/53, IPv6 `allowFamily`, and MTU/EDNS residual risks. No guarantee of DoT/DoH interception or IPv6 app-traffic protection.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Threat model

### 1.1 Assets

1. **Query privacy:** which domains the owner resolves and when.
2. **Resolver configuration:** chosen servers, DoH paths/tokens, bootstrap IPs.
3. **Integrity of answers:** no attacker-injected or silently redirected DNS responses.
4. **Availability:** DNS keeps working, or fails visibly — never silently to an unintended resolver.
5. **Release integrity:** the APK installed on the owner's phone is the one CI built from reviewed source.
6. **Signing key:** compromise allows malicious updates.
7. **Owner trust:** no unexpected telemetry, backup, or permission use.

### 1.2 Adversaries

| Adversary | Capability | Primary mitigations |
|---|---|---|
| Passive network observer | Sees plaintext UDP DNS, SNI, IPs | Encrypted transports (DoT/DoH); recommend encrypted resolvers |
| On-path attacker | Can spoof/inject packets, block ports | TLS + hostname verification; connected UDP + random IDs; fail closed |
| Malicious/compromised resolver | Answers arbitrarily, logs queries | Owner choice; TLS authentication; no silent fallback |
| Malicious import file | Crafted JSON, huge values, private/SSRF-ish IPs | Strict schema, size/entry caps, IP policy, no code execution |
| Malicious app on device | Sandboxed; can send intents/broadcasts | Non-exported service/receiver, permission guards, app-private files |
| Device thief / shoulder surfer | Unlocked device, notifications | No secrets/qnames in notifications; `allowBackup=false`; lock-screen visibility private |
| Supply-chain attacker | Compromised dependency/action | Lockfiles, pinned action SHAs, checksum verification, no third-party mirrors |
| Resource-exhaustion app | Floods DNS to the TUN | Bounded queues/in-flight limits, SERVFAIL, counters |
| Rooted/compromised OS | Full control | Out of scope; documented |

### 1.3 Trust boundaries

```
[Owner] → [Compose UI] → [ViewModels/Repositories] → [VpnService] → [JNI] → [Rust engine]
                                                                              │
                                                           TLS trust roots ←──┘
[Bundled presets asset] ──immutable──▶ [ResolverRepository]
[Owner import file] ──schema──▶ [Validator] ──validated──▶ [ResolverRepository]
[GitHub Actions] ──signed APK──▶ [Owner's phone]
```

- Everything crossing into Rust is untrusted input (config JSON, TUN packets, upstream bytes).
- Everything crossing out of Rust is validated/sanitized by Kotlin before persistence/UI (stats JSON parsed with limits; log strings truncated).
- The Android platform (VPN framework, PackageManager, Keystore) is trusted for its documented guarantees.
- There is **no remote resolver catalog** and no catalog signing key (ADR-006/017). Built-in presets are an immutable APK asset reviewed in the repository; custom resolvers are owner-created locally.

### 1.4 Out of scope

- Rooted devices, compromised OS/kernel, physical memory attacks.
- A global adversary defeating correctly configured TLS 1.3.
- Resolver-side logging or correlation (owner choice; documented).
- App-embedded encrypted DNS bypass (see `NETWORKING.md` §16); no TLS interception.
- DRM/copy protection of the APK.
- Remote catalog compromise/key management (no remote catalog).

---

## 2. Security invariants (implementation and tests MUST enforce)

| ID | Invariant | Enforced by | Tested by |
|---|---|---|---|
| SI-01 | No upstream socket is connected before `protect(fd)` returns true. | `ProtectedSocketFactory` in `aetherdns-core::transport` | Unit/integration test with recording protector; fault injection aborts |
| SI-02 | An encrypted resolver never falls back to plaintext. | Resolver/transport policy | Fault-injection test (TLS failure → SERVFAIL, zero UDP to that resolver) |
| SI-03 | TLS hostname matches the configured host (SNI and verification). | rustls `ServerName` + verifier | Wrong-host/expired/untrusted-cert tests |
| SI-04 | Responses are accepted only with matching upstream ID, question, and protected source. | `aetherdns-core::proto`/transport | Mismatch/unsolicited-response tests |
| SI-05 | No input can trigger unbounded allocation, recursion, or CPU. | Fixed limits in `NETWORKING.md` §9/§11 | Property/fuzz tests; memory cap tests |
| SI-06 | No query names are logged or persisted by default. | Logging policy | Log-scan test; code review |
| SI-07 | No configuration or secret is included in Android backup. | `allowBackup=false` + extraction rules | Manifest test; backup config inspection |
| SI-08 | Secrets are encrypted at rest with a Keystore-backed key. | `SecretStore` | Unit/instrumentation test; file scan for plaintext tokens |
| SI-09 | Resolver content comes only from the immutable bundled presets asset or validated owner-created local data; no remote catalog is fetched or applied at runtime. | `:core` validation + repository + no network code | Asset validation tests; dependency/network scan; code review |
| SI-10 | Imported config is schema-validated, size-capped, and IP-policy-checked. | `:core` validation + `:app` repository | Malformed/oversized/private-IP tests |
| SI-11 | The VPN service is non-exported and guarded by `BIND_VPN_SERVICE`. | Manifest | Manifest/lint test |
| SI-12 | `Connected` is emitted only after TUN + engine ready. | `VpnStateMachine` | State-machine tests; device test |
| SI-13 | Release APKs are signed with the release key, never debug. | CI signing gate | APK signature verification against recorded SHA-256 in release job |
| SI-14 | No analytics/telemetry/ads/accounts/cloud/crash upload exists; diagnostics are local and owner-exported only. | App code/deps | Dependency allow-list scan + network-idle test + code grep |
| SI-15 | FGS starts with a declared valid type and is guarded; failure is visible. | Service code + manifest | Manifest/static tests; API 33 device test; API 34+ paths code-reviewed (not hardware-tested) |
| SI-16 | Dependencies are locked/pinned from approved registries only, and release artifacts are checksummed and traceable to commit/toolchains. | CI gates + release manifest | `Cargo.lock`, Gradle wrapper checksum, pinned actions, SHA256SUMS + manifest presence |
| SI-17 | VPN routes contain only synthetic virtual DNS destinations (`10.111.222.3/32`, optional `fd00::3/128`) and no resolver/fallback/bootstrap/curated/default routes or `allowBypass()`; TUN accepts only UDP/53 to enabled virtual DNS constants and drops non-UDP/non-53/non-virtual traffic without forwarding; all upstream sockets are protected or fail closed. `ipv6=false` calls `allowFamily(AF_INET6)`. | Builder code + config validation + `aetherdns-core::tun` destination/protocol checks | Builder/config contract tests; packet-codec property tests; device verification on A22 (`TESTING.md` M2/M3) |

Invariants are non-negotiable acceptance criteria for the milestones that introduce the relevant code (`ROADMAP.md`).

---

## 3. Transport security

### 3.1 TLS stack

- **rustls 0.23.49** `[VERIFIED registry]` for DoT/DoH; TLS 1.2 minimum, TLS 1.3 preferred; no renegotiation; modern cipher suites only; no compression; no 0-RTT.
- **Trust roots:** bundled Mozilla roots via **webpki-roots 1.0.12** `[VERIFIED registry]` `[DECISION]` ADR-011. This deliberately excludes user-installed CAs (corporate MITM) and avoids dependency on the device trust store. Consequences: enterprise TLS interception will not work for DNS; roots update with app releases.
  - Alternative evaluated: `rustls-platform-verifier` (Android system trust, includes user CAs; more JNI/context wiring, user-CA MITM). Not used for a single-owner personal app.
- **Hostname verification:** `rustls::ClientConnection` with `ServerName::try_from(host)`; never disable; IP-literal host verifies the IP SAN and sends no SNI.
- **SNI:** always set to the configured hostname (except IP-literal hosts).
- **ALPN:** `h2` for DoH; none for DoT (not standardized).
- **Certificate validity:** system time window; no "ignore expiry"; no CN-only fallback.
- **Revocation/CT:** rustls/webpki does not perform OCSP/CRL or Certificate Transparency checks by default. Residual risk noted in §12.
- **No SPKI pinning** in v1 (removed; ADR-011/017). Strict hostname verification + bundled roots are the authentication policy.

### 3.2 Bootstrap resolution

- Encrypted resolvers MUST provide `addresses` (bootstrap IPs, v4 and/or v6). The app never resolves the DoH/DoT hostname via the system resolver while the VPN is active.
- Connect to a bootstrap IP, set SNI/Host to the configured host, and verify the certificate against that host. This closes the reference's DoH loop risk (Phase 0 F-06) and prevents bootstrap leaks.
- Bootstrap IPs are validated syntactically and against policy (no loopback/link-local/multicast/unspecified; RFC1918/ULA only with explicit `localResolver` opt-in).
- If all bootstrap attempts fail, the resolver fails closed (`UPSTREAM_UNAVAILABLE`/`UPSTREAM_TLS`); no system-resolution fallback.

### 3.3 Fail-closed policy

- For `DOT`/`DOH`, any TLS/handshake/HTTP error is terminal for that attempt; the next resolver (if configured) may be tried, but encrypted resolvers are never silently downgraded to plaintext.
- The owner may explicitly configure a UDP fallback resolver; the UI shows that the fallback is plaintext. Default: encrypted resolvers have no automatic plaintext fallback.
- DNS errors are surfaced (SERVFAIL + diagnostics), never replaced by a different transport silently.

---

## 4. DNS integrity and leak prevention

### 4.1 Spoofing/poisoning

- Connected UDP sockets filter by source; random 16-bit IDs from `OsRng`; random source ports; strict question match; no unsolicited caching.
- TLS transports provide integrity and authentication; UDP remains vulnerable to on-path spoofing by design (owner choice). DNS cookies are postponed.

### 4.2 Leak guarantees

See `NETWORKING.md` §16 for the complete matrix. Summary:

- Virtual-DNS-only split-tunnel mode aims to capture DNS sent through the Android system resolver while the VPN is healthy and the engine is running; it does **not** route resolver/fallback/curated IP prefixes, so apps hardcoding public resolvers bypass it. Non-DNS traffic to real resolver IPs is unaffected. There is no `STRICT`/full-tunnel mode in this design.
- No mode can prevent fallback to the underlying network when the VPN is down unless the OS **always-on VPN with "Block connections without VPN"** is enabled. AetherDNS:
  - detects always-on state where readable and links to the system VPN settings;
  - never claims the OS kill switch is enabled when it is not;
  - stops the VPN and shows an error rather than leaving a half-configured proxy.
- Private DNS (`[VERIFIED PLATFORM]` mechanism; A22 outcome `[UNVERIFIED]`): Android applies per-network Private DNS to VPN networks; Automatic may attempt opportunistic DoT (TCP/853) to the virtual DNS address (reaches TUN, dropped as non-UDP; possible fallback/delay/failure), strict hostname mode uses its own DoT server and is not intercepted. AetherDNS cannot read/modify/set Private DNS; best-effort warning and user guidance to use Off (or a tested Automatic mode) only. Never promise DoT/DoH interception.
- Client TCP/53 to the virtual DNS address reaches the TUN (destination route) and is dropped without RST/ICMP; the client times out. Truncated UDP responses (`TC=1`) are more likely under the MTU-derived 1472/1452-byte response cap.
- IPv6: `ipv6=true` intercepts IPv6 DNS to the virtual DNS constant only; `ipv6=false` disables IPv6 DNS interception and calls `allowFamily(AF_INET6)` so ordinary IPv6 app traffic is not blocked. AetherDNS never claims to protect/forward generic IPv6 traffic; IPv6 DNS to other servers bypasses.
- MTU/EDNS: MTU 1500 with no IP fragmentation; client UDP DNS payloads are capped at 1472/1452 bytes (less with IP options/extension headers); 4096-byte client UDP DNS is impossible on this path.

### 4.3 VPN lifecycle as a security control

- `onRevoke()` tears down the engine and closes the TUN; no orphaned proxy.
- `Connected` requires engine readiness (SI-12).
- State is persisted as "desired", validated on restore; no hardcoded defaults (the reference boot bug is explicitly avoided).
- Notification actions are immutable `PendingIntent`s with explicit components; no mutable intents.

---

## 5. Local data protection

### 5.1 Storage

- `allowBackup="false"` and `dataExtractionRules`/`fullBackupContent` excluding all files `[DECISION]` ADR-013. The reference's `allowBackup=true` + WebView localStorage (Phase 0 F-08) is not repeated.
- Settings and resolver metadata live in app-private storage (`/data/data/app.aetherdns/...`), mode 0700; no external storage writes.
- Import/export uses SAF (`ACTION_OPEN_DOCUMENT`/`ACTION_CREATE_DOCUMENT`), owner-selected destinations, no broad storage permission.
- Secrets (DoH URL userinfo/token) are stored in an encrypted blob using Android Keystore AES-256-GCM (random nonce per file/entry, AAD = schema/version + entry key). Non-secret metadata stays in plain JSON/DataStore for debuggability. Decrypted only at service start into in-memory `dohPath`; decryption failure prompts re-entry, never crashes.
- Exported files redact secrets by default; an explicit "include secrets" toggle is off and warned.

### 5.2 Screen and notification privacy

- Notification visibility `VISIBILITY_PRIVATE`; no query content ever. Resolver name hidden on lock screen by default (setting can show it).
- Biometric app lock and `FLAG_SECURE` are not scheduled (ADR-017); they are not a substitute for OS lock.

### 5.3 Deletion

- "Delete all data" clears DataStore, JSON stores, Keystore alias, logs, and the persisted desired state; verifies deletion; UI confirmation.
- Uninstall removes app-private data; no external copies except owner exports.

---

## 6. Local resolver data and import trust

### 6.1 Resolver data model

- **Bundled presets:** immutable asset `presets.json` compiled into the APK, schema-validated by repository tests/CI, immutable at runtime. No network dependency for first run. Owner edits the file in the repo and rebuilds to change presets.
- **Curated route list:** removed in v2.1 (Alternative A); no `curated-routes.json` asset and no resolver/fallback routes. Only `presets.json` is bundled as resolver data.
- **Custom resolvers:** owner-created/edited locally in `resolvers.json` (≤ 64 entries), validated with the same rules.
- **No remote catalog:** no catalog download, no signature verification, no Ed25519/keys, no catalog update UI. No dependency on the reference project's `servers_DB.json` (Phase 0 F-12 showed it is unsigned and contains invalid/private/stale entries).
- Preset freshness is the owner's responsibility at release time; provider names are factual labels, no provider logos unless licensed.

### 6.2 Validation rules

- Strict schema (`schema_version`), reject unknown fields, cap entries (custom ≤ 64), string lengths, list lengths (addresses 1..8 per resolver), DoH path length (2048).
- IP policy: reject 0.0.0.0, loopback, link-local, multicast, unspecified, broadcast; reject 127/8, ::1, fe80::/10, ff00::/8, IPv4-mapped variants; RFC1918/ULA only with an explicit `localResolver` flag and warning.
- DoH: `https` only; host required; no `javascript:`/`file:`; userinfo allowed but stored encrypted and redacted; path normalized (starts `/`, no fragment).
- DoT: host required; IDNA/punycode normalized; port default 853; bootstrap `addresses` required unless host is an IP literal.
- Plain UDP: host/dohPath absent; ≥ 1 address; port default 53.
- Reject duplicate IDs, prototype-pollution-style keys, non-finite numbers, deeply nested structures (flat schema; depth ≤ 3).
- Import never executes code, never follows URLs, never writes outside the app.

---

## 7. Permissions and exported components

| Permission | Why | Notes |
|---|---|---|
| `INTERNET` | Upstream DNS | Normal |
| `ACCESS_NETWORK_STATE` | Network callbacks | Normal |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE` | VPN notification | API 34+ permission declared in manifest; harmless on API 33 |
| `POST_NOTIFICATIONS` | FGS notification (API 33+) | Runtime; requested in onboarding; denial degrades gracefully (FGS runs, notification may be hidden) |
| `RECEIVE_BOOT_COMPLETED` | Optional auto-start | Normal; gated by owner setting |
| `BIND_VPN_SERVICE` | Service guard | Signature-level system permission |
| `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE` | **Not declared** | The reference declared them unnecessarily; AetherDNS does not toggle radios |

- No `QUERY_ALL_PACKAGES`, no location, contacts, storage, accessibility, or device admin.
- `AetherVpnService`: `android:exported="false"`, `android:permission="android.permission.BIND_VPN_SERVICE"`, intent filter `android.net.VpnService`.
- `BootReceiver`: `android:exported="false"`; listens only to protected system broadcasts `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`; validates persisted config before starting; no custom actions.
- All `PendingIntent`s use `FLAG_IMMUTABLE`; explicit intents; no dynamically exported receivers.
- `debuggable=false` in release; `usesCleartextTraffic=false` (no HTTP anywhere); no user CA trust in the app.

---

## 8. Memory safety and FFI

- `#![forbid(unsafe_code)]` in `aetherdns-core` (modules `proto`, `tun`, `transport`, `resolver`, `config`) and `aetherdns-testkit`.
- `unsafe` is allowed only in `aetherdns-ffi` (JNI/raw fd), reviewed and covered by tests; every block has a `// SAFETY:` justification.
- Panics are caught at the FFI boundary (`catch_unwind`) and converted to `INTERNAL`/`PANIC`; panic = unwind for the cdylib; no unwinding across `extern "C"`.
- Every FFI handle is validated with a generation counter; stale handles return `NOT_RUNNING` instead of dereferencing freed memory.
- Strings crossing FFI are copied; Rust-allocated strings are freed exactly once by `aether_free_string`; Kotlin never frees Rust memory directly.
- Config JSON is parsed with size limits (≤ 64 KiB) and strict schema (unknown fields rejected); no deserialization of arbitrary types.
- Callbacks never receive Rust pointers; only primitives/strings.
- Fuzz targets for DNS query/response, TUN packet parsing, and config JSON; run as optional smoke/local jobs, with every finding added as a regression seed.

---

## 9. Logging and privacy

- Default log: connection lifecycle, resolver id/name, protocol, latency, error codes, counters. **No query names, no response contents, no client app identities.**
- Optional verbose mode (explicit toggle in Settings, warning, off by default, resets on app restart): qnames event codes/messages to the local ring only; never uploaded.
- Ring buffer 1000 events; export via SAF as text/JSON; owner sees a preview and can redact.
- **No third-party analytics, crash reporting, ads, accounts, or cloud sync** (O-9, SI-14). An uncaught-exception hook may write a redacted record to the local ring; never upload.
- Rust `tracing` is filtered to event codes; no `dbg!`/`println!` in release; log strings truncated (≤ 512 bytes) before crossing FFI.
- Release notes/UI must state limitations honestly (`ARCHITECTURE.md` §12).

---

## 10. Supply chain, signing, and release integrity

- **Source control:** owner-controlled repository; protected `main` recommended; no secrets in repo. Single-owner personal project; PR review is self-review via CI gates.
- **Rust:** committed `Cargo.lock`; registry sources limited to crates.io in `Cargo.toml`/config; `cargo deny`/`cargo audit` are useful optional gates if cheap to run in CI (`DECISIONS.md` §1.2).
- **Gradle:** version catalog pinned; Gradle wrapper with `distributionSha256Sum`; `gradle/verification-metadata.xml` recommended; repositories `google()` + `mavenCentral()` only; no third-party Maven mirrors (the reference's `maven.myket.ir` is explicitly removed); no dynamic versions.
- **Actions:** pin every action to a full commit SHA; least-privilege `permissions:`; no `pull_request_target` with secrets; `release` environment for signing; no third-party build scripts.
- **Signing:** dedicated PKCS12 release keystore (RSA 4096, alias `aetherdns-release`, validity 10000 days) generated on the phone, backed up immediately in two secure off-device places with a restore/SHA-256 verification at M0; stored only in GitHub encrypted secrets (`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) plus non-secret `AETHERDNS_CERT_SHA256` variable; **canonical certificate SHA-256 `a2a4547e41fa9be786d3a8cd759e5be9a7ebfc845ec6dfc7d45321ff150a8d0d`**; `KEYSTORE_PASSWORD` and `KEY_PASSWORD` carry the same PKCS12 password and CI rejects missing/empty/unequal values; release signing secrets are scoped to the protected `release` environment (required reviewer, branch/tag deployment policy only `main` and `v*`); decoded keystore certificate and release APK signer are both verified in CI (`apksigner verify --print-certs` normalized to 64 lowercase hex compared to `AETHERDNS_CERT_SHA256`); no debug signing for release. No Play App Signing (no store distribution, O-2).
- **Reproducibility:** lockfiles, pinned toolchains, fixed build image (`ubuntu-24.04`) with pinned tool versions, `SOURCE_DATE_EPOCH` where supported. Android builds are **not** claimed bit-reproducible due to signing/packaging timestamps; source-to-artifact traceability is recorded in `release-manifest.json` (commit SHA, toolchain versions, checksums).
- **Release artifacts:** signed `arm64-v8a` APK, `SHA256SUMS`, `release-manifest.json` on GitHub Releases. No SBOM, AAB, or store metadata (ADR-017 personal-use scope).
- **Release gate:** CI tests green, signature/fingerprint check, 16 KB alignment check, manifest/ABI assertions, checksum/manifest publication.

---

## 11. Abuse and resource exhaustion

- Bounded queues/in-flight/cache (`NETWORKING.md` §9); admission control returns SERVFAIL, never OOM.
- Deterministic ordered failover with per-attempt/total deadlines prevents retry storms; no background probes.
- No open resolver behavior: only local apps' traffic enters the TUN; the engine never listens on a network socket for inbound DNS.
- Import caps prevent memory/CPU blowups.
- Log ring caps prevent storage growth; debug logging rate-limited; no unbounded string formatting.

---

## 12. Residual risks (accepted, documented)

1. **Hardcoded/encrypted app DNS bypass:** apps hardcoding public resolver IPs or using their own DoH/DoT/DoQ are not intercepted (virtual-DNS-only routing has no resolver/curated routes); queries may reveal domains to that provider. Cannot be fixed without route capture/forwarding and TLS interception.
2. **VPN-down leak:** without OS always-on + block, DNS uses the underlying network when the VPN stops.
3. **Private DNS:** Automatic/Opportunistic may attempt opportunistic DoT to the virtual DNS address (dropped TCP) and cause fallback/delay/failure or bypass; strict hostname mode is unsupported and may fail or bypass. OS-controlled; only user guidance and best-effort warning.
4. **Client TCP/53:** clients retrying a reply truncated to `TC=1` over TCP/53 time out (no RST/ICMP); mitigated only for upstream UDP truncation by internal TCP fallback.
5. **MTU/EDNS truncation:** replies larger than the client/family cap (1472 B IPv4 / 1452 B IPv6, less with headers) are truncated; clients with small EDNS buffers may retry TCP/53 unsuccessfully.
6. **IPv6 toggle:** `ipv6=false` does not intercept IPv6 DNS (bypasses VPN) and does not protect IPv6 app traffic; `allowFamily(AF_INET6)` merely avoids blocking it. `ipv6=true` intercepts only IPv6 DNS addressed to the virtual DNS constant.
7. **User-installed CAs:** excluded by bundled roots, so enterprise MITM breaks encrypted DNS; the owner cannot add a CA to AetherDNS (by design; UDP still works).
8. **No revocation/CT checks:** rustls/webpki does not perform OCSP/CRL/CT by default; short-lived certs and CA monitoring mitigate.
9. **UDP spoofing:** plain UDP resolvers are vulnerable to on-path attacks; the owner should choose DoT/DoH.
10. **Resolver trust:** a malicious resolver sees and can forge answers; TLS only authenticates identity, not honesty.
11. **Side channels:** traffic analysis can infer activity even with encrypted DNS (timing/size); out of scope.
12. **Device compromise:** rooted/compromised OS defeats app sandboxing and Keystore assumptions.
13. **Preset staleness/inaccuracy:** bundled presets are only as current as the last app build; provider endpoints can change/retire; owner reviews at release.
14. **Android 14–16 untested on hardware:** the only physical device is Android 13; newer-OS FGS/background behavior is designed for and code-reviewed (guarded start, manifest type) but not hardware-verified until the owner's device/OS changes.
15. **Losing the release keystore** blocks updates on installed phones; mitigated by two backups.
16. **No remote crash visibility:** debugging relies on local diagnostics export and CI artifacts.
17. **Device-specific behavior unverified:** A22/One UI Private DNS outcomes, virtual-DNS/local-TUN address collisions, protected-socket handover, IPv6-only/NAT64, and client TCP/53 timeout UX are `[OPEN]` until M2/M4 physical tests.

---

## 13. Security testing matrix (summary; details in `TESTING.md`)

| Area | Tests |
|---|---|
| TLS | wrong hostname, expired, untrusted CA, IP-literal SAN, TLS 1.1 rejection, redirect rejection |
| Protect ordering | recording protector asserts `protect` before `connect` for UDP/TCP/DoT/DoH; failure aborts |
| Fail-closed | DoT/DoH failure yields SERVFAIL and zero UDP packets to that resolver |
| Bootstrap | no system resolver calls in engine; bootstrap failure is fatal |
| DNS validation | wrong ID/question/source, malformed, compression loops, oversized, unsolicited |
| Cache | TTL expiry, negative caching, DO separation, no TC/SERVFAIL caching |
| Resource limits | queue/in-flight/cache caps; property/fuzz tests |
| Local data/import | schema, private/loopback IP policy, oversized JSON, duplicate IDs, `presets.json` asset checks (no route asset), no remote fetch code |
| Routing/IPv6 | Builder emits only virtual DNS `/32`/`/128` routes; no resolver/curated/default routes or `allowBypass`; `allowFamily(AF_INET6)` called when `ipv6=false`; contract tests + A22 verification |
| Packet limits/TCP | MTU 1500 unfragmented; client payload/reply caps 1472/1452 B; malformed/fragment/non-udp/non-53/non-virtual dropped with counters; client TCP/53 dropped/timeout; upstream TCP fallback tested |
| Android | non-exported components, backup disabled, FGS type, consent, revocation, process death (unit/physical) |
| Supply chain | lockfiles, pinned actions, wrapper checksum, no third-party mirror, checksum/manifest presence, APK signer check |

---

## 14. Incident response and updates

- This is a personal app with no server-side data and no user accounts; there is no cloud privacy policy needed beyond the app's honest in-app description.
- Security issues: fix, bump version, release, install on the owner's phone.
- Signing key compromise: publish notice if shared; rotate to a new application ID + new key and reinstall (documented).
- Dependency advisory: update dependency, run CI, release a patch.
- Local data loss/theft: app-private data is not backed up; owner deletes all data or uninstalls.

---

## 15. Open security questions

1. `[OPEN]` Whether `gradle/verification-metadata.xml` and `cargo-deny` are worth the setup/maintenance on the phone-only workflow (recommended if cheap; CI test gates are mandatory regardless).
2. `[OPEN]` Whether an "allow user CA" advanced setting should ever exist (recommend no; bundled roots only).
3. `[OPEN]` Exact redaction format for diagnostics export preview (finalized in M5; default never includes qnames/tokens/IPs).
4. `[RESOLVED]` M0 requires a backup restore + SHA-256 verification before relying on GitHub secrets, followed by the `v0.0.x` signing dry run; repeat the restore drill before v1.0.0 if the key or backups change.
