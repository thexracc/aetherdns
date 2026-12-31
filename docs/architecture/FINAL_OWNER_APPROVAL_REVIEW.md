# AetherDNS — Final Owner Approval Review

**Review date:** 2026-12-31
**Baseline reviewed:** v2.1 design baseline — approval pending
**Review status:** Review-only; **no owner decision is approved by this document; M0 has NOT started**
**Scope:** Final owner-approval review of the 11 v2.1 design documents, `NETWORK_ROUTING_REVIEW.md`, and `AetherDNS-Phase0-Audit-Report.md`
**Reference repository:** `dnschanger-mobile` @ `74d7aa1ce41ab22032547ff6b6d17bf6f62f5dcb` — clean, read-only, not modified for this review
**Files changed by this review:** **only this new file** was created; no existing architecture document, routing review, audit report, or reference-repository file was modified
**Post-approval status (2026-12-31):** Historical pre-approval snapshot; owner decisions are recorded in `OWNER_DECISIONS.md` §3 and M0 implementation status is tracked in `BUILD_AND_CI.md`, `SECURITY.md`, and `ROADMAP.md`. Statements below such as "no key exists yet" describe the review-date baseline before M0 started.

---

## 0. Bottom line up front

### Overall verdict

**Conditionally acceptable design baseline; NOT yet approved; NOT M0-ready.**

The v2.1 architecture is substantially complete, internally coherent, and unusually explicit about its limits. The v2.1 routing correction (ADR-018 / Alternative A) fixes the serious v2.0 problems: it removes resolver/fallback/curated routes that would capture and blackhole non-DNS traffic to those IPs, separates the local TUN addresses from virtual DNS addresses, makes the IPv6-disabled behavior explicit with `allowFamily(AF_INET6)`, replaces the impossible 4096-byte client UDP claim with MTU-derived 1472/1452-byte limits, distinguishes upstream TCP fallback from unsupported client TCP/53, and records the Android Private DNS and TUN non-blocking realities. The security design (protect-before-connect, fail-closed TLS, bundled roots, strict validation, bounded resources, local-only diagnostics, secret redaction) is strong in design, though none of it is implemented or tested yet.

This review does **not** rubber-stamp it. M0 should not start until the owner records the four required decisions, confirms the revised/O-3/O-5 and related baseline choices, and resolves the limited contradictions/clarifications identified below (chiefly ADR-007's SDK-35 fallback versus O-7, the missing copyright-holder line for O-6, and the signing procedure details in ADR-008). Several owner-visible limitations are unverified on the actual Galaxy A22/One UI and should be acknowledged before approval, not discovered after implementation.

### Blocking issues before M0

1. **Mandatory owner approvals are unrecorded:** O-1 (identity/key), O-2 (distribution and repository visibility, including GitHub account/org), O-6 (license and copyright holder line), O-13 (independent repository/name/attribution).
2. **Required baseline confirmations are unrecorded:** revised v2.1 O-3 and O-5 (explicitly required before M0 by `ROADMAP.md`, `DECISIONS.md` and `TESTING.md` §11 even though their approval flag is "Confirm"), plus O-4, O-7 and O-8. If O-3 or O-4 is rejected or expanded (for example to `STRICT` or DoQ), the roadmap and dependent documents must be re-baselined before M0/M2.
3. **O-7/ADR-007 contradiction:** O-7 requires `compileSdk 36` / `targetSdk 36`, while ADR-007 and T-1 permit falling back to "newest stable 35/36" if SDK 36 tooling is unavailable. The owner must either confirm the 36 requirement without a silent fallback or explicitly authorize a 35 fallback. This is relevant because Google Maven was unreachable from the design environment and exact toolchains remain T-1.
4. **O-6 needs one concrete input:** the exact MIT copyright-holder line (name/handle and year) and confirmation whether any reference-project text/data is reused. `OWNER_DECISIONS.md` §3 explicitly expects a "copyright holder line", but O-6 does not specify one. The reference's corrupted MIT file must not be copied.
5. **ADR-008 signing details need clarification before key generation:** how PKCS12 store/key passwords are configured (`KEYSTORE_PASSWORD` and `KEY_PASSWORD`), concrete backup locations with a restore/fingerprint check **at M0** (not only before v1), protected GitHub `release` environment/tag rules, and a canonical fingerprint comparison format. The strategy itself is sound; the procedure must be tightened before the first real key is created.
6. **Pre-decision risks need owner acknowledgment:** Android Private DNS behavior, IPv6 `allowFamily` behavior, virtual-DNS/local-address collision, MTU/EDNS truncation and client TCP/53 timeouts, phone-only build/toolchain constraints, Android 14–16 untested hardware, and signing-key custody. These are mostly documented; approval should explicitly accept them as limitations/gates, not as proven behavior.
7. **No M0 security prerequisites exist yet:** no release key, no fingerprint recorded (`PENDING — record at M0`), no verified backup, no GitHub secrets/variable/environment, no CI/release gate. These are M0 tasks and must not be started before approval.

### Recommended next action

**Do not start M0.** First, the owner should review this document and record decisions using the template in `OWNER_DECISIONS.md` §5: explicitly approve or amend O-1, O-2, O-6 and O-13; confirm revised O-3/O-5 and O-4/O-7/O-8; resolve the ADR-007 fallback and ADR-008 signing clarifications in the decision record/ADR amendment; acknowledge the pre-decision risks. Only after those records exist should the owner explicitly authorize M0. Until then, no repository, source, license, keystore, secret, workflow, APK, or dependency installation should be created.

---

## 1. Review basis, evidence, and limits

### 1.1 Inputs reviewed

- All 11 v2.1 design documents: `README.md`, `OWNER_DECISIONS.md`, `ARCHITECTURE.md`, `NETWORKING.md`, `SECURITY.md`, `ANDROID_INTEGRATION.md`, `RUST_CORE.md`, `BUILD_AND_CI.md`, `TESTING.md`, `ROADMAP.md`, `DECISIONS.md`.
- `NETWORK_ROUTING_REVIEW.md` (historical routing/platform review; unchanged, SHA-256 `7dd63c0311fe00b83142d29cfcdd29c18933f3c576d4ad4e3e6b24fc851e3dd3`).
- `AetherDNS-Phase0-Audit-Report.md` (reference repository audit; source for the identified reference defects).
- Reference repository state checked clean at `74d7aa1ce41ab22032547ff6b6d17bf6f62f5dcb`.

### 1.2 Evidence standard

This is a design review, not acceptance testing. The design consistently distinguishes `[VERIFIED]` facts, `[DECISION]`s, `[RECOMMENDATION]`s, `[ASSUMPTION]`s and `[OPEN]` items. No physical-device tests have been run on the Galaxy A22; all Android 14–16 behavior is code-review/static-check only. The A22/One UI behaviors listed in §4.1 are therefore **unverified design assumptions**, not proven behavior. Registry versions were checked on 2026-12-31 for Rust crates, Gradle and Kotlin, but AGP/Compose/AndroidX/build-tools/NDK/Rust-stable are explicitly T-1 (`[OPEN]`), and exact pins must be selected in M0 from live registries.

### 1.3 Restrictions observed by this review

This review did not modify any existing document, did not modify the reference repository, did not implement code, did not create a project repository, did not generate signing keys, did not request or access secrets, did not install dependencies, did not build an APK, and did not start M0. It created only this review file.

---

## 2. Owner decisions O-1..O-13

**Approval-key reminder from `OWNER_DECISIONS.md`:** a planning default is not approval. Only O-1, O-2, O-6 and O-13 are classified "Explicit approval REQUIRED" (irreversible or hard to reverse once an APK is installed or source/artifact published). The remaining items are "Confirm before dependent milestone" or "No approval needed". However, `ROADMAP.md` M0, `DECISIONS.md` §3.1 and `TESTING.md` §11 require revised O-3/O-5 re-confirmation before M0, and expect O-4/O-7/O-8 confirmations in the same review. This review follows that stricter M0-entry reading and flags it here so there is no silent conflict.

### O-1 — Application identity and signing key

- **Exact proposed decision:** New application ID and namespace **`app.aetherdns`** and a **new** release keystore: PKCS12, RSA 4096, alias `aetherdns-release`, validity 10000 days, generated on the phone, backed up in two secure places. Do **not** reuse `com.dnschanger.app` or the reference author's `CN=dns` key. Debug builds use `.debug` suffix and coexist with release.
- **Plain-language explanation:** AetherDNS gets its own app identity and its own signing key. It will install alongside the old DNS Changer app rather than updating it in place. Every future AetherDNS update on that phone must be signed with the same key.
- **Why it matters:** Application ID + signing key are the root of Android install/update identity. This is the decision that is hardest to reverse: changing either after an install/release forces an uninstall/reinstall and breaks updates. Reusing the reference ID/key would impersonate another app's identity and the reference signing key is not available.
- **Practical consequences:** Side-by-side installation with the reference app; no migration of the reference app's data/resolvers (manual re-entry); debug and release builds can coexist with separate VPN consent/data; losing the key blocks updates on that install; compromising the key enables malicious updates on that install; no Play App Signing; key rotation means new application ID + reinstall; release builds fail without signing secrets.
- **Reversibility:** **Low.** Before the first real release/install the choice is still changeable (with rework); after any release is installed, changing ID/key is destructive. This document treats it as irreversible.
- **Risks / concerns:** Key loss or compromise; unverified backup/restore; weak password handling; GitHub secret/release-environment exposure; PKCS12 store/key password ambiguity (see §5); no domain/trademark check for the `app.aetherdns` namespace; debug builds sharing test expectations but not data with release. The adjective "generated on phone" also means the phone is a key-generation endpoint—use a private directory, no password on the command line/history, and keep backups off-device.
- **Recommendation:** **Approve O-1 only after accepting** the fresh-install/no-migration consequence and the key-custody plan. Require the ADR-008 clarifications in §5 before key generation. Do not reuse `com.dnschanger.app` or the reference key.
- **Explicit owner approval required?** **YES — REQUIRED before M0** (irreversible identity/key).

### O-2 — Distribution channel and repository visibility

- **Exact proposed decision:** **GitHub Releases only**, as a personal repository. Repository visibility (private vs public) is owner choice; private is recommended unless the owner wants to share source (public avoids private Actions-minute limits). No Google Play, Myket, CafeBazaar, or other store. Release assets: signed arm64 APK, `SHA256SUMS`, `release-manifest.json`.
- **Plain-language explanation:** The app is delivered by downloading APKs from GitHub Releases (or CI artifacts) and installing them manually. The owner chooses whether the source repository is private or public. No app store is involved.
- **Why it matters:** This controls who can see the source and releases, licensing exposure, and how builds/releases are paid for and secured. Public publication and private repository configuration have immediate effects and cannot be undone for copies already downloaded/forked.
- **Practical consequences:** Manual APK installs/updates on the A22; no store review, AAB, Play App Signing, data-safety form, or store listing; private repositories may consume paid/limited GitHub Actions minutes; public repository exposes source under MIT and allows forks; release assets must be built and signed by GitHub Actions and verified before publication.
- **Reversibility:** **Reversible in principle** (store publishing or visibility changes can be added later), but public disclosure is effectively irreversible for already-published content. Repository visibility and account/org selection are required at M0.
- **Risks / concerns:** GitHub account compromise or loss of repository access; Actions billing/minutes for a private repo; public-source disclosure and license obligations; unsigned/wrongly signed releases if CI protection is weak; GitHub Releases as a single distribution channel; owner availability to install and test APKs. The exact GitHub account/org is not yet named.
- **Recommendation:** **Approve O-2 only after choosing** private vs public, naming the account/org, and accepting Actions cost and publication consequences. For a personal-use app with no sharing intent, **private** is the safer default; enable 2FA, repository protection, and a protected release environment. If the repo is public, accept that source and release artifacts remain public once published.
- **Explicit owner approval required?** **YES — REQUIRED before M0** (distribution/publication choice).

### O-3 — Leak-protection scope (revised v2.1)

- **Exact proposed decision:** **DNS-only split-tunnel with virtual-DNS-only routes (Alternative A):** distinct synthetic local TUN addresses (`10.111.222.1/32`, `fd00::2/128` when IPv6 enabled) and advertised virtual DNS addresses (`10.111.222.3`, optional `fd00::3`); routes **only** the virtual DNS `/32`/`/128`. No active/fallback resolver IP routes, no curated resolver routes, no default route, no `allowBypass`, no full-tunnel/`STRICT` mode. `ipv6=false` = IPv4-only DNS interception with `allowFamily(AF_INET6)` so ordinary IPv6 application traffic is not blocked; every resolver must retain ≥1 IPv4 address; IPv6 DNS is not intercepted. Copy must say **"intercepts DNS sent through Android's system resolver only"**, never "blocks all DNS leaks" or "common resolvers".
- **Plain-language explanation:** AetherDNS is a small VPN wrapper that only catches DNS queries Android's own system resolver sends to a synthetic internal DNS address. It does not take over all phone traffic and does not catch apps that talk directly to other DNS servers. With IPv6 off, it catches IPv4 system DNS and lets ordinary IPv6 traffic bypass the VPN instead of blocking it. It never claims to be a full leak-proof VPN.
- **Why it matters:** This is the core security promise and the biggest user-expectation risk. The v2.0 design over-captured resolver IP routes (which blackholed non-DNS traffic to those IPs) and silently blocked IPv6 when disabled; v2.1 corrects that. Misunderstanding this scope would cause the owner to trust a guarantee the app cannot provide.
- **Practical consequences:** System-resolver DNS is captured only while the VPN is healthy and the engine is running, subject to Private DNS, client TCP/53 and MTU limits. Apps hardcoding resolver IPs or using app-embedded DoH/DoT/DoQ bypass AetherDNS. Non-DNS traffic to public resolver IPs is unaffected. Upstream sockets rely on `protect(fd)`; resolver addresses are not routed. Without OS always-on VPN + "Block connections without VPN", DNS falls back when the VPN stops. No userspace TCP/IP stack and no client TCP/53 listener. Truncated UDP responses cause client TCP/53 retries that time out.
- **Reversibility:** **Reversible in principle but large.** A full-tunnel mode or hardcoded-resolver capture would be a new project-sized capability requiring a new ADR and roadmap re-baseline; not scheduled.
- **Risks / concerns:** Android Private DNS Automatic/strict behavior on A22/One UI is unverified and can interfere with/override system DNS; `allowFamily(AF_INET6)` behavior is unverified; virtual/local constants may collide with LAN/phone addressing; client TCP/53 timeouts may appear as broken DNS for large answers; users may expect "VPN" to mean all-traffic protection. These are **pre-decision/accepted-limitation risks** (see §4.1), not merely coding bugs.
- **Recommendation:** **Confirm the revised v2.1 text explicitly** with acceptance of bounded system-resolver-only coverage and the listed limitations. If the owner actually requires full-tunnel/all-traffic DNS capture or full IPv6 protection, **reject/re-baseline now** (new ADR and roadmap) rather than approving v2.1 and discovering the mismatch at M2/M5.
- **Explicit owner approval required?** **Formally "Confirm" (not one of the four irreversible REQUIRED approvals), but practically a mandatory M0-entry confirmation** under `ROADMAP.md`, `DECISIONS.md` §3.1 and `TESTING.md` §11. Do not start M0 without it.

### O-4 — Protocol scope

- **Exact proposed decision:** **`PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST only)**, built in that order: UDP first (M2), then DoT and DoH (M3). No DoQ, no DoH/3, no DoH GET. Internal TCP fallback for an upstream UDP `TC=1` response is included (M3). Encrypted resolvers fail closed with no automatic plaintext fallback.
- **Plain-language explanation:** The app supports three ways to talk to a DNS resolver: ordinary UDP, DNS-over-TLS, and DNS-over-HTTPS using HTTP/2 POST. It does not support QUIC-based DNS or DoH GET. If an encrypted resolver fails, it reports an error instead of quietly downgrading to plaintext; the owner may explicitly configure a UDP fallback, which is shown as plaintext.
- **Why it matters:** Defines the security/feature envelope, dependencies, tests, roadmap, and compatibility. DoT/DoH are the privacy-preserving options; UDP is the simple fallback. Choosing protocols now avoids later schema/scope churn.
- **Practical consequences:** Practical modern DNS set; DoT/DoH use bundled roots and strict hostname/SNI verification; DoH requires HTTP/2 and bootstrap IP addresses; HTTP/1.1-only DoH servers are unsupported; no QUIC dependencies or DoQ tests; DoT/DoH may be blocked on some networks; no DNSSEC validation (DO/AD forwarded only); no automatic plaintext downgrade; no per-query DoH GET caching surface.
- **Reversibility:** **Reversible/additive** via a new ADR later (DoQ/DoH3/GET could be added); no placeholders are kept now.
- **Risks / concerns:** DoH provider compatibility (HTTP/2-only), no user-installed CA trust (enterprise TLS inspection breaks encrypted profiles), bootstrap address requirement, T-2 crypto provider/T-3 codec implementation risks, blocked TCP/853 or TCP/443 on some networks, no OCSP/CRL/CT checks, preset staleness (O-5).
- **Recommendation:** **Confirm O-4 as proposed**; accept HTTP/2-only DoH, no DoQ/DoH3/GET, and no DNSSEC validation. If the owner needs a specific HTTP/1.1-only or DoQ resolver, that is a scope change requiring a new ADR before M2/M3.
- **Explicit owner approval required?** **No hard irreversible approval; confirm before M0/M2–M3** (expected in the M0 confirmation set).

### O-5 — Resolver catalog ownership/trust (revised v2.1)

- **Exact proposed decision:** **Local, owner-controlled list only:** a small immutable `presets.json` bundled in the APK (reviewed well-known UDP/DoT/DoH resolvers in the repo) plus owner-created/edited custom resolvers stored locally. **No public/remote catalog, no signed catalog, no Ed25519 infrastructure, no runtime fetch.** No curated resolver route asset; `presets.json` is the only bundled resolver asset.
- **Plain-language explanation:** The built-in resolver suggestions ship inside the APK; the owner edits the repo and rebuilds to change them. Custom resolvers live only on the phone. Nothing downloads resolver lists at runtime.
- **Why it matters:** Avoids an untrusted remote content path and signing-key custody; keeps the app offline-first and simple. It also makes preset accuracy/freshness the owner's responsibility.
- **Practical consequences:** Owner edits `presets.json` in the repo and releases to update built-ins; custom resolvers/settings stay on-device; presets are view-only in-app and can be duplicated to custom; provider names are factual labels, no provider logos unless licensed; no remote catalog compromise, but no automatic updates; no legacy import adapter (manual re-entry).
- **Reversibility:** **Reversible** (a signed remote catalog could be designed later; not planned; no trust infrastructure retained).
- **Risks / concerns:** Stale/incorrect preset endpoints, operator/provider changes requiring an app rebuild, preset content T-4 not yet chosen, owner burden to review resolvers, accidental provider trademark/logo use, DoH tokens stored encrypted. Not security-critical beyond accuracy.
- **Recommendation:** **Confirm the revised v2.1 text** (including removal of `curated-routes.json` and no network fetch). Plan owner review of the initial `presets.json` at M1 (T-4).
- **Explicit owner approval required?** **Formally "Confirm" (content), but revised text must be re-confirmed before M0/M1** per the roadmap/decision table; treat as an M0-entry confirmation.

### O-6 — License

- **Exact proposed decision:** **Canonical MIT text** for the new independent repository, with attribution notices for any reference text/data actually reused. The reference project's corrupted MIT file must **not** be copied. `OWNER_DECISIONS.md` §3 also requires a copyright-holder line, but no holder name/year is specified in the decision text.
- **Plain-language explanation:** The new project is published under the standard MIT license. If any text/data from the reference project is reused, its attribution must be included after verifying the license; the reference's malformed license file must not be copied. The MIT copyright line needs the owner's name/handle and year.
- **Why it matters:** Licensing is required before publishing source or any artifact, affects legal reuse, and is hard to reverse for published copies. Missing attribution or copying a corrupted license creates legal/administrative risk.
- **Practical consequences:** Permissive use/reuse; must include copyright and license text; if the repository is private/personal, licensing still must be recorded before any source/APK is published; if any reference text/data is reused, include its verified attribution. If nothing is copied (the recommended independent approach), only the project's own MIT notice is needed.
- **Reversibility:** **Hard to reverse for published versions** (a released license cannot be retracted for copies already distributed); private/unpublished status is more flexible.
- **Risks / concerns:** No copyright-holder line specified; potential accidental reuse of reference text/data without attribution; the reference LICENSE is corrupted (verified in audit); using "MIT" without the canonical text/notice; future contributors/reusers relying on the license.
- **Recommendation:** **Approve canonical MIT only after supplying the exact copyright-holder line and year**, and confirming whether any reference text/data is actually reused (if yes, identify it and include verified attribution; if no, state independent implementation). Do not copy the reference LICENSE.
- **Explicit owner approval required?** **YES — REQUIRED before M0 / before publishing source or any artifact.**

### O-7 — Minimum Android API

- **Exact proposed decision:** **`minSdk 33` (Android 13)** — the owner's device — with **`compileSdk 36`** and **`targetSdk 36`**, no API 26–32 compatibility branches. (ADR-007/T-1 also mention falling back to "newest stable 35/36" if SDK 36 tooling is unavailable; see contradiction below.)
- **Plain-language explanation:** AetherDNS only installs on Android 13 or later and is compiled/targeted at the Android 16 SDK level. The owner's Android 13 phone is the only hardware test device, so Android 14–16 behavior is designed and statically checked but not hardware-tested.
- **Why it matters:** Sets installation compatibility, available modern APIs (notifications, per-app locale, FGS types), and the amount of compatibility code. It also sets an expectation gap: target SDK 36 behavior on newer OS versions is not physically tested.
- **Practical consequences:** App cannot install on Android 12 or older; simpler code with no legacy branches; uses `POST_NOTIFICATIONS`, per-app locale, modern network APIs directly; target 36 manifest/FGS-forward-compatible code; Android 14–16 residuals untested; SDK 36/AGP/tooling availability T-1 unresolved.
- **Reversibility:** **Reversible build configuration:** lowering minSdk later adds compatibility work/testing; raising later drops older devices. Changing target/compile SDK before release is possible but should be deliberate.
- **Risks / concerns:** **Contradiction/clarification:** O-7 says compile/target 36, while ADR-007/T-1 permits a 35 fallback. That fallback would change target behavior and should require explicit owner authorization, not a silent recorded deviation. Exact AGP/Compose/AndroidX/build-tools/NDK/Rust versions are unverified; only API 33 hardware is tested; Android 14–16 FGS/background behaviors untested.
- **Recommendation:** **Confirm `minSdk 33` / `compileSdk 36` / `targetSdk 36`**, and explicitly decide whether a 35 fallback is authorized if SDK 36 tooling cannot be obtained. If the fallback is not authorized, O-7/ADR-007 should be clarified before M0.
- **Explicit owner approval required?** **No irreversible approval; confirm by M0** as build config (part of expected M0 confirmations).

### O-8 — Languages

- **Exact proposed decision:** **English + Persian (`fa`, RTL) only**, with an in-app language switcher; drop Russian and all other languages.
- **Plain-language explanation:** The UI will have complete English and Persian translations; Persian uses right-to-left layout. No other languages are maintained.
- **Why it matters:** Owner language requirement; determines string/QA scope, RTL layout effort, and accessibility testing. It is not security-sensitive.
- **Practical consequences:** Two complete string sets; RTL layout QA on Dashboard/Resolvers/Settings/dialogs; per-app locale on API 33+; no Russian translation burden; string-parity lint/check needed; no other locales.
- **Reversibility:** **Reversible/additive** (add another language later).
- **Risks / concerns:** Missing/partial translations, hardcoded English strings, RTL layout/number/font/accessibility defects, translation quality; not a blocker to architecture.
- **Recommendation:** **Confirm O-8**; enforce English/Persian string parity in CI and perform RTL/accessibility device checks per the test plan.
- **Explicit owner approval required?** **No irreversible approval; confirm by M0/M1** (expected in the M0 confirmation set).

### O-9 — Telemetry / crash reporting / ads / accounts / cloud

- **Exact proposed decision:** **None.** No analytics, ads, accounts, cloud sync, or automatic crash upload. Diagnostics are local only: in-memory ring (1000 events), user-exported via SAF, no qnames by default. A local uncaught-exception hook may write a redacted record to the local ring, never upload.
- **Plain-language explanation:** The app collects nothing and sends nothing to the owner or third parties. Diagnostic events stay in memory on the phone and are only exported when the owner chooses.
- **Why it matters:** Fixed privacy constraint and a core trust promise. It forbids telemetry SDKs, accounts, cloud backups, and remote crash reporting, and shapes dependency/manifest/code checks.
- **Practical consequences:** Privacy by construction; no consent screens for data collection; owner must inspect diagnostics manually; no remote crash visibility; debugging relies on local ring export, diagnostic stats, and CI artifacts; adding telemetry later would require an explicit new decision/ADR and privacy review.
- **Reversibility:** **Reversible only by explicit new decision/ADR**; effectively fixed by scope.
- **Risks / concerns:** Accidental telemetry via transitive dependencies; verbose mode logging qnames if left enabled; export/redaction bugs; local uncaught-exception hook accidentally including secrets; log ring immutability/export scope. Enforce via dependency allow-list, grep/CI checks, redaction tests, and disabling verbose mode reset on restart.
- **Recommendation:** **Record as decided (fixed constraint)**; enforce SI-14 from M0 onward.
- **Explicit owner approval required?** **No** (fixed constraint).

### O-10 — FFI strategy

- **Exact proposed decision:** **Handwritten C ABI + thin JNI shim** in one `aetherdns-ffi` crate; exactly **7 JNI functions** and **3 callbacks**; C ABI host-testable; no UniFFI. JSON config/stats boundary with strict schema validation and tests.
- **Plain-language explanation:** Kotlin talks to the Rust core through a tiny manually written bridge instead of a generated cross-platform binding layer. This keeps the unsafe/JNI code in one small crate and makes the core testable on a normal host.
- **Why it matters:** The FFI boundary is where memory safety, thread attach, callbacks, handle lifetimes, and panic containment must be right. The chosen shape minimizes surface area and build/codegen complexity.
- **Practical consequences:** Only `aetherdns-ffi` contains `unsafe`/JNI; core is `#![forbid(unsafe_code)]`; callbacks cross only via `protect_socket`, `on_state`, `on_log`; JSON config ≤64 KiB and stats ≤16 KiB; coordinated Kotlin+Rust releases if ABI changes; no UniFFI/JNA/codegen toolchain.
- **Reversibility:** **Reversible inside design** (UniFFI could replace the shim later if the boundary grows), but changes the M2 boundary implementation.
- **Risks / concerns:** Manual JNI/unsafe defects; callback lifetime/thread attach/GlobalRef bugs; use-after-free/stale handles; panic across FFI; schema drift between Kotlin and Rust; string ownership/free errors; JNI local-reference pressure under log bursts. Mitigations are design-level (handle generations, `catch_unwind`, no `Send` `JNIEnv`, safe core, tests/fuzz/device smoke) but must be implemented and verified (see §4.2).
- **Recommendation:** **Accept as technical baseline** (no separate owner approval needed); treat the FFI surface as frozen at M0 and test it heavily.
- **Explicit owner approval required?** **No separate approval** (technical baseline; can be overridden by the owner).

### O-11 — iOS future

- **Exact proposed decision:** **No iOS.** Android-only personal app; no Swift/VPN extension work, no cross-platform abstraction, no UniFFI rationale. C ABI is for host testability and JNI isolation, not iOS.
- **Plain-language explanation:** AetherDNS is only for Android; no iPhone version is planned and no extra cross-platform layers are carried.
- **Why it matters:** Avoids building abstractions for a platform that does not exist and keeps scope small. Adding iOS later would be a new project/decision.
- **Practical consequences:** No iOS targets, signing, CI, or Swift code; fewer abstractions; the C ABI remains useful for host tests and JNI separation.
- **Reversibility:** **Reversible only as a new project**; effectively fixed.
- **Risks / concerns:** None near-term; if an iPhone is ever added, this decision must be revisited as new scope.
- **Recommendation:** **Record as fixed constraint.** No action needed.
- **Explicit owner approval required?** **No** (fixed constraint).

### O-12 — Test devices / emulators / cloud testing

- **Exact proposed decision:** **Owner's API 33 Galaxy A22 only** for on-device testing; CI runs Rust/Kotlin unit tests and builds the APK. No emulator matrix, no cloud test devices, no separate API 34–36 hardware budget. Instrumentation tests are optional and not a CI gate.
- **Plain-language explanation:** The only real phone used for VPN/lifecycle testing is the owner's Android 13 Galaxy A22. CI runs host/JVM tests and builds APKs, but no emulator or cloud device farm is used.
- **Why it matters:** Defines the physical verification boundary and the residual risk for newer Android versions and other OEMs. It also means UI/VPN lifecycle correctness depends heavily on the manual checklist and diagnostics.
- **Practical consequences:** Fast, cheap CI; no automated emulator/VPN end-to-end gate; Android 14–16 behavior remains code-reviewed/static-only; if the phone OS upgrades or the device is replaced, risks/gates should be revisited; owner runs the physical checklist and installs CI artifacts manually; no remote crash visibility.
- **Reversibility:** **Reversible** (add emulator/physical devices later if needed).
- **Risks / concerns:** Hardware-only defects could be missed (OEM VPN/battery/autostart, FGS/background policy, notification behavior, Private DNS); lack of instrumentation makes UI regressions depend on manual checks; soak/time budget falls on owner. These are accepted residual risks, not fully eliminable under the constraint.
- **Recommendation:** **Accept constraint and explicitly record the residual risk** (Android 14–16 untested; A22/One UI only). Revisit O-12 if the owner's phone/OS changes or if a concrete defect justifies adding a device/emulator.
- **Explicit owner approval required?** **No separate approval** (constraint-driven), but owner should acknowledge the residual risk; if the owner's phone is upgraded from API 33, revisit this decision.

### O-13 — Upstream relationship, naming, attribution

- **Exact proposed decision:** **Independent new repository `aetherdns`, no code fork.** Use the reference only as product/audit input; do **not** copy its source. If any text/data is reused, include attribution under its license (MIT for reference content, after verifying license text; provider data curated independently). Name: **AetherDNS**. Report upstream issues only if the owner chooses.
- **Plain-language explanation:** AetherDNS is a clean new project with its own name and repository; it is not a fork of DNS Changer and does not copy its code. The owner manually re-enters a few resolvers from the old app. If anything from the reference is reused, attribution is handled properly.
- **Why it matters:** Clean ownership, identity, and legal posture; avoids inheriting the reference's defects, corrupted license, and maintenance obligations. Naming/identity becomes public once the repository/releases are published.
- **Practical consequences:** No upstream code compatibility or dead features; no cross-app storage migration or legacy import adapter (manual re-entry); provider data curated independently; reuse triggers verified attribution; no obligation to report upstream; name/repo `aetherdns` / AetherDNS becomes public.
- **Reversibility:** **Reversible before publication** (contribution/attribution can be adjusted); naming/identity becomes public once released; coupled with O-1 (application ID) and O-6 (license/attribution).
- **Risks / concerns:** Accidental copying of reference source/text/data without attribution; reference LICENSE is corrupted and must not be copied; name/trademark/domain/package namespace conflict not checked; provider names/logos; upstream relationship misrepresentation; owner expectation of migration. The application namespace `app.aetherdns` is not verified against domain ownership, though that is not a technical blocker for a personal app.
- **Recommendation:** **Approve O-13 as proposed** (independent repo, name AetherDNS, no fork/no code copy, manual re-entry), and explicitly confirm whether any reference text/data is reused. If reused, include verified attribution before publication; if not, record clean-room/no-reuse.
- **Explicit owner approval required?** **YES — REQUIRED before M0** (naming/attribution/publication).

### Owner-decision summary table

| ID | Proposed decision (short) | Approval flag | Review recommendation |
|---|---|---|---|
| O-1 | `app.aetherdns` + new release keystore | **REQUIRED** | Approve with ADR-008 signing clarifications; accept fresh install |
| O-2 | GitHub Releases only; repo private/public choice | **REQUIRED** | Choose visibility/account/org; default private; protect release environment |
| O-3 | Virtual-DNS-only DNS-only split tunnel (v2.1) | Confirm (M0 gate) | Re-confirm revised text; accept bounded coverage/Private DNS/TCP/MTU limits |
| O-4 | UDP + DoT + DoH POST only | Confirm (M0) | Confirm; accept no DoQ/DoH3/GET and no DNSSEC validation |
| O-5 | Local presets + custom resolvers; no curated route asset | Confirm (M0/M1 gate) | Re-confirm revised text; review T-4 presets at M1 |
| O-6 | Canonical MIT + attribution for any reuse | **REQUIRED** | Approve after supplying copyright-holder line/year and reuse answer |
| O-7 | minSdk 33 / compile+target 36 | Confirm (M0) | Confirm 36; resolve ADR-007 35 fallback explicitly |
| O-8 | English + Persian (RTL) only | Confirm (M0/M1) | Confirm; add string-parity/RTL/accessibility tests |
| O-9 | No telemetry/ads/accounts/cloud; local diagnostics | No approval (fixed) | Record as decided; enforce SI-14 |
| O-10 | C ABI + thin JNI shim, 7 functions/3 callbacks | No approval (technical) | Accept baseline; freeze/test FFI at M0/M2 |
| O-11 | No iOS | No approval (fixed) | Record as decided |
| O-12 | A22 API 33 hardware only; CI unit/builds | No approval (constraint) | Accept residual risk; revisit if phone/OS changes |
| O-13 | Independent `aetherdns`, no fork, AetherDNS name | **REQUIRED** | Approve; confirm no/unreused reference content and attribution plan |

---

## 3. Architecture Decision Records — ADR-001..ADR-018

### 3.1 Classification table

| ADR | Topic | Classification | Consequences / dependencies | Contradictions with owner decisions or clarifications needed |
|---|---|---|---|---|
| **001** | DNS-only split-tunnel mode; no `STRICT` full-tunnel | **Approve with conditions** | Establishes bounded DNS-only scope, no userspace TCP/IP stack, honest system-resolver-only copy. Depends on O-3 confirmation. The v2.0 routing detail (resolver/curated routes) is preserved only as history and is superseded by ADR-018. | **No contradiction if read with ADR-018**, but ADR-001 alone contains stale v2.0 route details that conflict with revised O-3/O-5 and SI-17. Condition: treat ADR-018 as authoritative; do not implement from the historical paragraph. |
| **002** | Rust data plane + Kotlin platform; 3-crate workspace | **Approve** | Fixes memory-safe/testable core vs Android-owned lifecycle; 3 crates (`aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit`); `#![forbid(unsafe_code)]` in core; callbacks limited to 3. Depends on O-10 technical baseline. | Consistent with O-10/O-11 and security invariants. No owner-decision contradiction. |
| **003** | C ABI + thin JNI shim; no UniFFI | **Approve** | 7 JNI functions, 3 callbacks, JSON config/stats, panic containment, handle generations; host-testable C ABI. Depends on O-10. | Consistent with O-10; no contradiction. |
| **004** | Per-engine Tokio runtime, TUN threads, bounded shutdown, validated restore | **Approve** | One runtime per engine, 2 workers, dedicated poll-based TUN reader/writer, ≤2 s shutdown, borrowed fd never closed by Rust; `START_STICKY` with validated restore/`reconcile`. Depends on ADR-018 TUN semantics. | No contradiction with owner decisions. Implementation details (poll/eventfd, restore) need M2/M4 tests; `START_STICKY`/boot delivery on One UI is `[OPEN]`, not a contradiction. |
| **005** | In-memory cache + coalescing; `lru` | **Approve** | Per-engine cache cleared on stop/network change; key includes DO/CD; 8192 entries/8 MiB; TTL/negative rules; coalescing; no persistent cache. Depends on M3 scope/limits. | Consistent with O-3/O-4 and privacy posture. No contradiction. |
| **006** | Local owner-controlled resolvers + static presets; no remote/signed catalog | **Approve with conditions** | Only `presets.json` + local `resolvers.json`; no runtime fetch/signature/keys; T-4 initial presets at M1. v2.1 clarification removes `curated-routes.json` and resolver-route capture. | **Aligned with revised O-5, but O-5 re-confirmation is pending.** Condition: confirm v2.1 O-5 and owner-review T-4; do not reintroduce route assets. |
| **007** | `minSdk 33`, `compileSdk`/`targetSdk 36` | **Needs clarification** | Directly sets Gradle config/SDK and code-path scope; T-1 exact AGP/SDK/build-tools pins at M0. Consequences: Android 13+ only; Android 14–16 untested hardware. | **Contradiction/ambiguity with O-7:** O-7 states compile/target 36, but ADR-007/T-1 allows fallback to "newest stable 35/36" if SDK 36 tooling is unavailable. Clarify whether 35 fallback is pre-authorized or requires owner amendment. Also resolve T-1 availability in adoption. |
| **008** | Application ID `app.aetherdns` + new release keystore | **Needs clarification** (and blocked on O-1) | New identity/key, PKCS12 RSA4096 alias `aetherdns-release` validity 10000 days, phone-generated, backups ×2, GitHub secrets + `AETHERDNS_CERT_SHA256`, fingerprint gate, no debug release. Depends on O-1/O-2. | **O-1 explicitly pending and REQUIRED**; status "Recommended" is correct until owner approves. Clarify PKCS12 `KEYSTORE_PASSWORD`/`KEY_PASSWORD` semantics, backup restore verification at M0, protected release environment/tag rules, fingerprint normalization, and secret size/upload handling. No contradiction once clarified. |
| **009** | Dual-stack IPv4/IPv6 with `ipv6` toggle | **Approve with conditions** | v2.1 addresses/constants/routes; `ipv6=false` omits IPv6 TUN/DNS/route/upstream attempts, calls `allowFamily(AF_INET6)`, requires ≥1 IPv4 address per resolver; bounded extension-header parsing; no IPv6 app-traffic protection claim. Depends on O-3/O-7 and A22 tests. | **Aligned with revised O-3.** Conditions: A22 verification of `allowFamily`, IPv6-only/NAT64 behavior, and constant collision; `[UNVERIFIED]` behavior must be treated as a gate for claims, not a contradiction. |
| **010** | Protocols `PLAIN_UDP`, `DOT`, `DOH` (POST only); UDP→DoT/DoH order | **Approve with conditions** | Decides transport set, build order, fail-closed encrypted behavior, HTTP/2-only DoH, bootstrap IPs; T-2/T-3/T-5 implementation items. Depends on O-4 confirmation. | **Aligned with O-4, but O-4 confirmation pending.** Conditions: confirm O-4; accept HTTP/1.1-only DoH limitation, no DoQ/DoH3/GET, no DNSSEC validation, and T-2/T-3 validation. |
| **011** | TLS: rustls + bundled roots + strict hostname verification, fail-closed | **Approve** | Rustls 0.23.49 + webpki-roots 1.0.12, TLS 1.2+, strict SAN/SNI, no user CAs, no SPKI pins in v1, no plaintext fallback, bootstrap IP only. Consequences: enterprise TLS interception won't work for encrypted DNS; roots update only with app. | No owner-decision contradiction; consistent with O-4 security posture. T-2 `ring` vs `aws-lc-rs` is dependency-only and must be resolved at M0/M3. |
| **012** | Two Gradle modules + manual `AppContainer` DI | **Approve** | `:app` + `:core`, no Android imports in `:core`, no Hilt/KSP/Koin; simpler CI and test boundary; `AppContainer` grows. | No contradiction with any owner decision. |
| **013** | App-private storage, atomic JSON, Keystore secrets, backup disabled | **Approve** | DataStore settings, atomic `resolvers.json` ≤64, private `service_state`, Keystore AES-256-GCM `secrets.bin`, SAF import/export redaction, `allowBackup=false`; no route asset; no legacy adapter. | Aligned with O-5/O-6/O-9/O-13. No contradiction. Implementation must prove secret redaction and backup exclusion. |
| **014** | FGS `specialUse` + `vpn` subtype, guarded notification | **Approve with conditions** | Manifest service/receiver/permission allow-list; guarded `startForeground` within 5 s; private notification; no radio permissions; better Android 14+ compliance. Depends on A22/API 33 validation and code review for 14–16. | No contradiction with O-2/O-7/O-12. Condition: physical/static validation of `specialUse`/notification/permission behavior; Android 14–16 remains untested on hardware (accepted residual risk). |
| **015** | Phone-first Termux + GitHub Actions build/release, arm64 only | **Approve with conditions** | Phone cannot build Kotlin/NDK; CI-only build/sign/release; Gradle/Kotlin/Rust/NDK pins T-1; arm64-v8a only; release verification/checksums/manifest. Depends on O-2, O-7, O-12 and ADR-008. | **Aligned with O-2/O-12, but O-2 visibility/account and Actions minutes unset; T-1 toolchain pins unknown.** Conditions: resolve T-1, verify CI/Google Maven access, pin actions, protect release environment/secrets, accept phone-only constraints and lack of local Android builds. |
| **016** | No client-side TCP/53 listener; internal TCP fallback only | **Approve with conditions** | Upstream UDP `TC=1` retried over protected internal TCP/53; client TCP/53 to virtual DNS dropped without RST/ICMP and times out; responses truncated at 1472/1452 B; T-5 details at M3. | **Aligned with revised O-3/O-4 and ADR-018.** Conditions: accept client TCP/53 timeout limitation (and likely higher retry rate at 1472/1452 caps), measure frequency on A22 (R9d), and keep upstream fallback tested separately. |
| **017** | Personal-use scope and explicit non-goals | **Approve with conditions** | Excludes STRICT/full-tunnel, client TCP/53, DoQ/DoH3/GET, remote/signed catalog, profiles/auto-select/probes, pinning, telemetry, iOS/UniFFI, stores/SBOM/emulators, Russian, legacy import, etc.; additions require new ADR/roadmap. | **Consistent with fixed constraints O-9/O-11/O-12**, but its exclusions depend on owner confirming O-3/O-4/O-5. If owner expands scope, this ADR and roadmap must be re-baselined; no hidden placeholders. |
| **018** | Virtual-DNS-only routing (Alternative A); explicit IPv6/MTU/TCP/Private DNS/TUN semantics | **Approve with conditions** | Supersedes routing portion of ADR-001; local `10.111.222.1/.3`, `fd00::2/::3`; only virtual-DNS `/32`/`/128` routes; no resolver/curated/default/allowBypass; MTU 1500 caps 1472/1452; client TCP/53 drop/timeout; upstream TCP fallback; Private DNS guidance; non-blocking TUN poll/eventfd; SI-17. | **Aligned with revised O-3/O-5 text, but both require owner re-confirmation before M0.** Conditions: record confirmations; treat all A22-specific behaviors as M2/M4 verification gates; status is design-baseline "Accepted", not owner-approved. No contradiction in current v2.1 text once O-3/O-5 are re-confirmed. |

### 3.2 Cross-cutting contradictions, gaps, and clarifications

1. **O-7 vs ADR-007/T-1 (SDK 36 vs 35 fallback):** clear precedence issue. Either remove the 35 fallback or state that a fallback requires a recorded owner-approved amendment to O-7 before pinning. Do not let M0 silently choose 35.
2. **O-6 copyright-holder line is unspecified:** `OWNER_DECISIONS.md` §3 requires it but O-6's decision text only names canonical MIT. Supply the exact holder/year before creating LICENSE.
3. **Approval gate wording differs across documents:** O-1/O-2/O-6/O-13 are explicitly REQUIRED; O-3/O-5 are flagged "Confirm" yet `ROADMAP.md` M0 and `TESTING.md` §11 treat their re-confirmation as an M0 gate. Resolve by recording them before M0 (recommended), rather than weakening the M0 gate.
4. **ADR-008 signing details:** `BUILD_AND_CI.md` §9 uses a PKCS12 keystore and separately names `KEYSTORE_PASSWORD`/`KEY_PASSWORD`; Java PKCS12 commonly requires key and store passwords to be the same in practice. Clarify the password scheme and test in M0. Also make the backup-restore verification timing explicit (at M0 after backup, before relying on GitHub secrets) and protect the `release` environment with tag/branch restrictions.
5. **ADR-001 historical text:** its preserved v2.0 routing paragraph is intentionally superseded but still contains old route/address constants. Ensure implementation/readers use ADR-018 and the v2.1 docs only; do not copy the historical detail into M0 contracts.
6. **Minor documentation cleanup (non-blocking):** `ARCHITECTURE.md` §9 contains an editing artifact ("four bottom destinations? **Three** bottom destinations...") that should be cleaned up after approval; it does not change the decision. No stale `curated-routes.json` asset or routing implementation is intended in v2.1.

---

## 4. Technical risk review

### 4.1 Pre-decision risks (owner should acknowledge before approving/confirming)

These are not just coding bugs; they affect the scope/expectations or depend on unverified environment/device behavior. They should be explicitly accepted or made gates before M0.

| Risk | Assessment | Affects | Required acknowledgment/gate |
|---|---|---|---|
| **Android Private DNS behavior** | Android controls Private DNS per network and offers no app API to read/set it. Automatic/Opportunistic may attempt DoT (TCP/853) to the virtual DNS address, which AetherDNS drops as non-UDP; fallback/delay/failure is platform-dependent. Strict hostname mode is not intercepted and may bypass/fail system DNS capture. A22/One UI behavior is `[UNVERIFIED]`; best-effort `Settings.Global` warning may be restricted. | O-3 leak-protection promise, M2/M4/M5 support claims, UI guidance | Owner must accept "system-resolver capture subject to Private DNS" and guidance to use Off/tested mode; do not promise DoT/DoH interception. M2/M4 device matrix must record actual behavior before claims are published. |
| **IPv6 behavior / `allowFamily(AF_INET6)`** | `ipv6=true` intercepts IPv6 DNS only via the virtual address; `ipv6=false` omits IPv6 TUN/DNS/route and calls `allowFamily(AF_INET6)` to avoid blocking IPv6 app traffic. A22/One UI behavior, IPv6-only/NAT64 networks, and config requirement (`≥1 IPv4 address` per resolver) are unverified on hardware. | O-3/O-7/O-12, networking tests, user expectations | Owner must accept that `ipv6=false` loses IPv6 DNS interception and never claims IPv6 app-traffic protection; keep device tests as M2/M4 gates; document residual risk. |
| **MTU/EDNS and client TCP/53 limitations** | MTU 1500 with no IP fragmentation means client UDP DNS caps are 1472 B IPv4 / 1452 B IPv6 with minimal headers (less with options); EDNS is clamped and responses truncate at an RR boundary with `TC=1`. Real clients retrying over TCP/53 to the virtual DNS address will timeout (packets dropped without RST/ICMP), and truncation likely makes retries more frequent than under the v2.0 impossible 4096 claim. Upstream UDP `TC=1` is recovered internally (M3), but client TCP/53 is not served. Frequency on real queries is unknown. | O-3/O-4, reliability/UX, M2/M3/M5, ADR-016 | Owner should accept this explicit limitation; M2/M3/M4 must test large TXT/DNSSEC/SVCB responses, record real-client TCP/53 timeout behavior, and keep UI/help/release notes honest. If this is unacceptable, client TCP/53 becomes a major new ADR/scope item. |
| **Virtual DNS/local TUN address collisions** | Constants `10.111.222.1/.3` and `fd00::2/::3` are design choices intended to reduce collisions, but no device/LAN verification has occurred. If a LAN/phone interface uses the same subnet/address or OEM rejects `addAddress`/`addRoute`/`allowFamily`, DNS may not reach TUN or VPN establishment may fail. | O-3/O-9? (routing), M2/M4, contracts | Treat as an M2/M4 collision test and contract-change gate. Owner need not choose constants now, but should accept that constants may need adjustment (with Kotlin/Rust/TESTING contract updates) if collision is observed. |
| **Phone-only development constraints** | Phone has no JDK/Gradle/SDK/NDK/Rust/keytool initially; ~2 GB free RAM; builds/signing/release depend entirely on GitHub Actions. Exact AGP/Compose/AndroidX/build-tools/NDK/Rust-stable pins are unresolved (T-1) because Google Maven was unreachable at design time; Actions minutes/access for private repo and Google Maven availability are unverified. Debugging relies on CI artifacts, local diagnostics, optional wireless adb, and unstripped symbols; no local Android build fallback. | O-1/O-2/O-7/O-12, M0 and all milestones | Owner should accept the CI-only workflow and phone-as-editor/test device model, and the possibility that T-1 requires an M0 iteration or an O-7 fallback decision. Verify GitHub Actions access/Maven reachability and toolchain pins early in M0; do not assume exact versions now. |
| **Signing key management** | New release key will be generated on the phone; loss blocks updates; theft allows malicious updates; backups and passwords are not yet created/verified; GitHub Actions secrets must be protected against untrusted workflow edits/forks; no Play App Signing. `KEYSTORE_PASSWORD` vs `KEY_PASSWORD` semantics need clarification. | O-1/O-2/O-6, M0 signing gate, every release | Owner must accept custody responsibility and complete two off-device backups, restore verification, protected release environment/tag rules, and fail-closed fingerprint verification before a real release. See §5. |
| **TLS policy/protocol limitations** | Bundled Mozilla roots exclude user-installed CAs (enterprise TLS inspection breaks encrypted DNS); no SPKI pins; no OCSP/CRL/CT; no DNSSEC validation; DoH is HTTP/2 POST only, requires bootstrap IPs, and rejects HTTP/1.1-only servers/redirects; UDP remains spoofable; DoT/DoH may be blocked on some networks. Presets can go stale (O-5). | O-4/O-5, user expectations, resolver choices | Owner should accept the protocol/trust set and choose resolvers compatible with it; document these limits in UI/help/release notes. If enterprise MITM/user CA support or HTTP/1.1 DoH is needed, that is a new security/scope decision before M3. |
| **Android 14–16 untested on hardware** | Only API 33 A22 is available (O-12). Target 36/FGS/background/permission behavior on newer OS versions is code-reviewed/static-only; OEM battery/autostart behavior can also differ. | O-7/O-12, FGS/lifecycle, future phone OS upgrade | Owner should accept residual risk and revisit O-12/static checks if the phone is upgraded or replaced. M0/M4 design should avoid relying on unverified newer-OS behavior. |

### 4.2 Implementation-resolvable risks (design controls exist; must be proven in M0–M5)

These are primarily correctness/engineering risks with defined design mitigations and test gates. They are not reasons to reject the baseline, but they must not be waved away as "the design says so": each requires implementation evidence before its milestone exit.

| Risk | Why it is implementation-resolvable | Design controls / evidence required |
|---|---|---|
| **TUN polling / eventfd / fd lifetime** | The design explicitly uses a non-blocking borrowed TUN fd, poll/eventfd reader, writer poll on `EAGAIN`, and never closes the borrowed fd; bugs would be ordinary concurrency/OS-API defects testable with fake/poll harness, fault injection and on-device stop/join timing. | Rust reader blocks in poll (never blocking read), handles `EAGAIN`/`EINTR` without spin, wakes on stop/eventfd; writer retries `EAGAIN`; ≤2 s shutdown; timeout path logs and leaves fd untouched; Kotlin closes PFD only after `nativeStop`. Required: poll/eventfd unit/integration tests, borrowed-fd ownership checks, no-callback-after-destroy, A22 idle CPU/stop timing (TESTING M2/M4, R15). |
| **Rust/JNI/FFI safety** | Unsafe/JNI is confined to one small crate; handle generations, panic containment, thread attachment, copied strings, and forbidden unsafe in core are concrete implementation rules; defects are testable/fuzzable and device-smokeable. | `#![forbid(unsafe_code)]` in core/testkit; `catch_unwind` at every C ABI/JNI entry; handle table with generations; no `static mut`; `JNIEnv` not stored in `Send`; `GlobalRef` deleted after threads join; no callbacks after destroy; string copy/free discipline; config ≤64 KiB strict JSON; stats ≤16 KiB; TODO test: FFI handle/stale/panic/null/oversize tests, property/fuzz, R8 keep-rule verification, A22 smoke. Residual: manual JNI review gaps; keep unsafe minimal and reviewed. |
| **TLS bootstrap / socket protection** | Protect-before-connect, bootstrap-IP-only connections, fail-closed TLS, strict hostname verification, bundled roots and no plaintext fallback are enforced by construction in `ProtectedSocketFactory`/transport code and testable with recording protector/fixtures. | Factory creates socket → obtain fd → `protect(fd)` must return true before connect; false aborts `PROTECT_FAILED`; no system resolution path; DoH connects to configured bootstrap IP with SNI/host verification; strict SAN/SNI; TLS failure → SERVFAIL/UPSTREAM_TLS with zero UDP to encrypted resolver; network-change pool flush. Required: recording-protector ordering tests for UDP/TCP/DoT/DoH, bootstrap/no-system-DNS tests, wrong-host/expired/untrusted tests, network handover tests (TESTING L3/M3). |
| **MTU/EDNS shaping/truncation** | 1472/1452 caps and RR-boundary truncation are pure codec/shaping rules with clear fixtures; no fragmentation can be validated deterministically at boundaries, though real-client retry behavior is a separate pre-decision limitation. | Enforce family caps with headers/options; clamp client EDNS; `TC=1` truncation at RR boundary; reject over-cap/fragmented input; never write >1500; upstream EDNS 1232/4096 receive; tests at 1472/1473 and 1452/1453, large TXT/DNSSEC fixtures, property/fuzz on proto/tun. |
| **Client TCP/53 drop semantics & upstream TCP fallback** | Dropping non-UDP/no-RST-no-ICMP and implementing protected internal TCP/53 for upstream `TC=1` are testable packet/transport behaviors. The limitation is accepted in O-3; implementation must ensure it behaves as documented. | Packet parser drops non-UDP/non-53/non-virtual and counts; no forwarding/RST/ICMP; internal TCP fallback length-prefix, one query per connection, protected, same deadline, fallback failure returns TC without hang; tests + A22 observed timeout/UX (T-5, R9d). |
| **Private DNS warning/guidance implementation** | The app cannot control Private DNS, but its warning/guidance and non-interference (no setting modification) are Kotlin/UI checks testable statically/device. | Best-effort `Settings.Global` read, explicit Off/Automatic/strict guidance, no write to system settings, no crash if read restricted; record A22 behavior; update copy based on evidence. |
| **Virtual-address collision handling** | Once the constants are chosen, collision is detected by contract tests + A22 route/`addAddress`/`addRoute` checks; changing constants is a controlled Kotlin/Rust/config test update, not an architectural blocker. | Builder contract tests assert exact only-virtual-DNS routes and distinct local/DNS addresses; A22 LAN/collision test; counter evidence that DNS reaches TUN; M2/M4 gate before claims. |
| **Secret/token leakage via DoH path/config/logs** | Rust receives decrypted `dohPath` only in memory; encryption at rest and redaction are Kotlin/FFI rules testable with file scans and fixtures. | Keystore AES-GCM `secrets.bin`; no plaintext token in DataStore/JSON/logs/exports by default; decrypt only at service start; config/error/log tests ensure path/token never emitted; explicit include-secrets export only with warning; no qname logging by default (SI-06/SI-08). |
| **Release/CI packaging correctness** | Signature/fingerprint fail-closed, 16 KB alignment, R8/JNI keep rules, manifest/ABI assertions, checksums and release manifest are script/workflow checks with deterministic gates; main risk is weak secret handling, addressed in §5. | M0 CI/release skeleton; fail on missing/empty secrets; `apksigner verify --print-certs` vs `AETHERDNS_CERT_SHA256`; reject debug signing; `zipalign -c -P 16`; `llvm-readelf` 0x4000 LOAD alignment; manifest/ABI/version checks; release dry run `v0.0.x` with real key; secret cleanup in `always()`; protected `release` environment. |
| **Kotlin/Android lifecycle & UI correctness** | State machine, FGS guards, restore, revoke, notifications, network changes are concrete app behaviors covered by JVM tests, static checks, and the A22 checklist; Android 14–16 residual is accepted pre-decision risk. | `Connected` only after TUN+Ready; guarded `startForeground` within 5 s; non-exported service/BootReceiver; explicit immutable PendingIntents; validated restore never defaults; `onRevoke` teardown; no dead controls; Android 14–16 code review only; physical checklist passes before milestone exits. |

**Residual-risk boundary:** Even with all implementation controls, the app is not a leak-proof full VPN (O-3/ADR-017), does not serve client TCP/53 (ADR-016), cannot prevent app-embedded/hardcoded DNS bypass or Private DNS strict behavior, and has no hardware verification on Android 14–16. Those are acceptance/expectation risks, not fixable by coding alone.

---

## 5. Signing strategy evaluation (O-1 / ADR-008)

### 5.1 Assessment

**Verdict: sound strategy with procedural gaps that should be closed before key creation.**

**Strengths:**
- Correctly rejects reusing `com.dnschanger.app` or the unavailable reference `CN=dns` key; uses a fresh identity `app.aetherdns` and a dedicated release key.
- Chooses a modern PKCS12 keystore with RSA 4096, alias `aetherdns-release`, validity 10000 days (~27 years) and records the need for two off-repo backups.
- Keeps signing only in GitHub Actions with encrypted secrets; release builds fail if secrets are absent/empty; no debug-signing fallback; release verification compares `apksigner verify --print-certs` against `AETHERDNS_CERT_SHA256`; checks debug flags/manifest/ABI/alignment; produces checksums and a release manifest.
- Plans a signed `v0.0.x` prerelease dry run with the **real** release key (never debug) and a backup restore drill before v1.
- Documents key compromise: no Play App Signing, so rotation means new application ID + reinstall.

**Gaps/clarifications to close:**
1. **PKCS12 password semantics:** `BUILD_AND_CI.md` §9 exposes both `KEYSTORE_PASSWORD` and `KEY_PASSWORD`, but PKCS12/Java tooling commonly uses the same password for key and store (or warns/ignores a distinct key password). Decide and document: use one strong password for both secrets (set both to the same value), or verify an alternative supported configuration. Do not discover this during the M0 release failure.
2. **Backup verification timing:** the docs place the `v0.0.x` dry run at M0 and the backup restore drill at M5 (release checklist says "backup verified at least once before v1.0.0"; `SECURITY.md` §15 question 4 suggests yes at M5). A backup should be verified by restoring and comparing the certificate fingerprint **immediately after creation at M0**, before relying on the keystore and deleting temporary files. A full restore-and-sign drill can still occur before v1.
3. **Protected release environment / tag rules:** `release.yml` uses `environment: release` but required reviewers are "optional for one owner". Since anyone who can push a tag/change a workflow could access signing secrets, protect the `release` environment and release tags/branch, restrict who can deploy/trigger releases, and keep secret access limited to the signing/release job. Prefer manual approval even for a single owner.
4. **Fingerprint format and source of truth:** specify canonical normalization (e.g., colonless lowercase SHA-256 of the signer certificate), extract it with `keytool -list -v` at creation and with `apksigner verify --print-certs` in CI, and compare after normalization. `AETHERDNS_CERT_SHA256` is a repository variable (non-secret) and can be changed by someone with repo write; protection of the environment/tag is therefore essential. Record the fingerprint in `BUILD_AND_CI.md` §9 and in the release manifest.
5. **Backup independence/custody:** "two secure places" should mean two failure-independent off-device locations (not two copies on the same phone). The keystore and passwords can be separated (e.g., encrypted keystore backups in two locations with password/passphrase in a password manager or separate secure custody), while still being recoverable by the owner. GitHub Actions secrets are **not** a backup because secret values cannot be retrieved through the UI/API.
6. **Secret size/encoding:** use `base64` without line wrapping for `ANDROID_KEYSTORE_BASE64`; ensure the encoded PKCS12 fits GitHub's secret size limit; upload via the phone UI/`gh secret set` without echoing; fail on empty/malformed base64. `KEY_ALIAS` (`aetherdns-release`) is not sensitive and could be a variable/constant, though treating it as a secret is harmless.
7. **Treat `v0.0.x` as real identity once installed:** the dry run uses the real key. If the owner installs the prerelease APK, do not treat later key changes as cost-free; keep the backing key stable. If an abandoned M0 dry run has not been installed/published, it can be discarded, but the published asset/release record should be handled deliberately.

### 5.2 Why signing identity must be preserved

Android verifies updates using the package name plus the signing certificate. A new APK with the same application ID must be signed with the same key (or a valid rotation/lineage scheme; not planned here). Therefore:
- The first installed release fixes the practical identity of the app on that phone and on any future installed phones.
- Losing the private key means future APKs cannot be installed as updates over the existing app; recovery requires a new application ID and key plus uninstall/reinstall, losing app-private data (which is already backup-excluded).
- Compromise of the private key allows an attacker to produce an APK accepted as an update on installed phones; key custody is a security control, not paperwork.
- No Play App Signing is in scope (O-2), so there is no store-held recovery/rotation service. APK Signature Scheme v3 rotation is not planned for v1.
- O-1 is explicitly irreversible after release; ADR-008 and `SECURITY.md` §10/§14 must be read together.

### 5.3 Secure private-key backup

- Generate the keystore on the phone in a private directory with restrictive permissions; generate while not needing network exposure if practical; avoid putting passwords on command lines or in shell history (let `keytool` prompt or use safe secure input); do not place keystore/password in the repo, project files, clipboard-synced notes, or chat/email.
- Record the alias, certificate SHA-256 and creation date; verify the key algorithm/size/validity/certificate subject.
- Make two secure off-device backups in separate failure domains; store password(s) separately from or encrypted with the keystore; do not rely solely on GitHub secrets or the phone.
- **Verify each backup by restoring it to a temporary location and comparing `keytool -list -v` alias/certificate SHA-256** to the original. A backup that has not been restored and checked is not proven. Delete temporary copies afterward.
- Keep the original/recoverable copy until at least one verified backup exists; never commit `*.p12`, `*.jks`, `*.b64`, or keystore properties. Enforce `.gitignore` and scan CI for accidental keystore material.
- Before v1.0.0, perform the documented full restore-from-backup + sign-a-test-tag drill; record evidence without exposing secrets.
- Incident procedure: if key is lost/compromised, stop using it; if compromised, notify any users if shared, switch to a new application ID/key, and reinstall; do not attempt to sign over an installed app with an attacker-known key.

### 5.4 Fingerprint verification and avoiding a wrong-key release

Required CI/release controls:
1. **Fail fast on missing/empty secrets** (`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), before Gradle runs.
2. Decode base64 to `$RUNNER_TEMP` only (never inside workspace/repo), restrict permissions, export Gradle signing environment variables only for the signing/build steps, and delete temporary key material in an `always()` step. Never print secrets; rely on GitHub masking as defense-in-depth only.
3. **Release build only:** run `assembleRelease` with no fallback to debug signing; Gradle signing config must throw if any signing input is absent/empty. Never publish a debug APK as a release asset.
4. **Verify the built APK's signer** with `apksigner verify --verbose --print-certs` (require exit code success), then compare the normalized signer certificate SHA-256 to the recorded `AETHERDNS_CERT_SHA256`; fail on mismatch. Also reject debug certificates (e.g., debug subject/fingerprint), multiple signers, and unexpected alias/certificate subject if not matching the recorded release certificate. Compare to the expected certificate recorded at M0, not merely "some valid signature".
5. Verify `debuggable=false`, `allowBackup=false`, `usesCleartextTraffic=false`, expected versionName/versionCode from the tag, only `arm64-v8a`/`libaetherdns_core.so`, approved permissions/services/receivers, and `zipalign -c -P 16 -v 4`.
6. Record `certSha256` in `release-manifest.json` and publish `SHA256SUMS`; verify published artifacts match.
7. **Trigger/authorization controls:** only run signing in `release.yml` on reviewed commits/tags from `main` under a protected `release` environment; no `pull_request_target`; no secrets available to fork PRs; minimize workflow permissions; pin Actions by full commit SHA; protect tags and branch; enable 2FA on the GitHub account. Any repository-write actor who can modify workflows/tags could otherwise exfiltrate the key or publish a wrong-signed release.
8. **Dry run first:** exercise the full path on a `v0.0.x` prerelease using the real release key and verify the published asset's signature/fingerprint. Treat a wrong-signature or debug-signed result as a release failure. The M0 gate must also prove the missing-secrets failure case.

### 5.5 GitHub Actions secret access: evaluation

- GitHub encrypted secrets are write-only from the owner's perspective (values cannot be read back) and are exposed to workflows that reference them; therefore **workflow/tag/branch protection is the real access control**, not just secret encryption.
- Secrets are not provided to `pull_request` workflows from forks; keep that property and never use `pull_request_target` with signing secrets. Avoid running untrusted PR code in a context with secrets.
- Use `environment: release` with deployment branch/tag restrictions and required manual approval/reviewers if available; scope secrets to the release environment rather than repository-wide where practical; limit `contents: write` to the publish job; set `persist-credentials: false`; pin all actions to commit SHAs.
- The fingerprint `AETHERDNS_CERT_SHA256` is a repository variable, not a secret, and is visible/editable by repo writers. It detects accidental wrong-key signing and many CI mistakes, but it is not a defense against a compromised repo/workflow; rely on environment/tag protection and owner account security.
- Because the owner is phone-only, configure secrets via GitHub UI or `gh secret set` over a secure connection; do not paste secrets into chats/logs; delete temporary `.p12`/`.b64` files after upload. GitHub secret values cannot be recovered later—verified off-device backups are mandatory.
- `KEY_ALIAS` is non-secret; `KEYSTORE_PASSWORD`/`KEY_PASSWORD`/`ANDROID_KEYSTORE_BASE64` are secret. Consider limiting access to the release environment and reviewing workflow changes before tags.

### 5.6 Recommended order for key generation, backup verification, and CI configuration

*(Not performed in this review. Execute only after O-1/O-2/O-6/O-13 approvals and authorization to start M0.)*

1. **Record approvals and clarifications:** O-1 approved (`app.aetherdns`, new key, fresh-install consequence accepted); O-2 visibility/account chosen; ADR-008 password scheme/protected environment/fingerprint format clarified; O-13/naming confirmed.
2. **Generate the keystore on the phone** in a private directory (offline/airplane mode where practical), using the approved PKCS12/RSA 4096/alias/validity parameters. Use a strong random password; let `keytool` prompt; confirm whether store/key passwords are the same per the clarified scheme; do not put password in shell history/args.
3. **Inspect and record the certificate fingerprint:** `keytool -list -v` → note alias, key/cert algorithm/size, validity, issuer/subject, SHA-256. Normalize the fingerprint into the chosen canonical format. Do not publish the key material.
4. **Create two independent off-device backups:** keystore + password/custody material stored safely in two failure-independent places (not both on the phone; not only GitHub). Record where/that they exist without recording the secret itself in the repository/design docs.
5. **Verify backups before CI upload:** restore each backup to a temporary location, compare alias/certificate SHA-256 and key usability with `keytool` (and optionally a throwaway test signature); delete temporary copies. Only after verification, upload the keystore/passwords to GitHub.
6. **Configure GitHub securely:** enable 2FA; restrict repository/tag write; protect `main`; create/verify the `release` environment with deployment/tag restrictions and manual approval; add secrets `ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` and variable `AETHERDNS_CERT_SHA256`; ensure `KEY_ALIAS`/password values match the generated keystore. Delete temporary phone `.p12`/`.b64` files after upload; keep only verified secure backups.
7. **Add/enable the CI release gate (M0):** fail-fast secret check; decode to `$RUNNER_TEMP`; build `assembleRelease`; `apksigner` fingerprint check against recorded variable; reject debug cert; `zipalign -P 16`; manifest/ABI/version checks; generate checksums + manifest; cleanup in `always()`. Verify the missing-secrets test fails clearly and that no debug signing fallback exists.
8. **Run the `v0.0.x` prerelease dry run** with the real release key; verify published APK signature/fingerprint, manifest/checksums, and that no secret/temp files leak. Record the fingerprint in `BUILD_AND_CI.md` §9 and the decision record. Do not tag v1 until later milestone gates and the full restore/sign drill before v1.0.0.

---

## 6. M0 entry checklist

**Status: none of these are satisfied by this review.** Items marked **(in-M0)** are first M0 tasks that must complete before the M0 dry-run exit gate; they must not begin before the mandatory approvals. Do not create any artifact until the owner explicitly authorizes M0.

### 6.1 Mandatory owner approvals (required before any M0 repository/keystore/license work)

- [ ] **O-1 approved and recorded** in `OWNER_DECISIONS.md` §5: `app.aetherdns` + new PKCS12 RSA 4096 keystore alias `aetherdns-release` validity 10000 days, generated on phone, backups ×2, no reuse of `com.dnschanger.app`/reference key, fresh install/no migration accepted. Include owner name/handle/date and accepted consequences.
- [ ] **O-2 approved and recorded:** GitHub Releases only (signed arm64 APK + `SHA256SUMS` + `release-manifest.json`), no stores; explicit **private vs public** choice; named GitHub account/org; acceptance of Actions minutes/cost or public source exposure.
- [ ] **O-6 approved and recorded:** canonical MIT license; **exact copyright-holder line and year supplied**; decision whether any reference text/data is reused; if reused, attribution plan after verifying license; corrupted reference LICENSE not copied.
- [ ] **O-13 approved and recorded:** independent new repository `aetherdns`, no code fork, reference only product/audit input, AetherDNS name, no code copying, manual resolver re-entry, attribution approach if any reuse; upstream-issue reporting choice if desired.
- [ ] All four recorded in the canonical decision log/`OWNER_DECISIONS.md` with date, choice, owner approval, and notes/consequences accepted. Do not mark approved without explicit owner input.

### 6.2 Recommended confirmations (record before M0 per roadmap/test gate; do not silently treat defaults as approval)

- [ ] **O-3 confirmed (revised v2.1):** virtual-DNS-only routes, distinct local/virtual constants, no resolver/fallback/curated/default routes, no `allowBypass`/`STRICT`, IPv6-off semantics with `allowFamily(AF_INET6)`, MTU 1472/1452 caps, client TCP/53 timeout limitation, Private DNS limits, system-resolver-only copy. (M0 gate in `ROADMAP.md`/`TESTING.md` §11.)
- [ ] **O-5 confirmed (revised v2.1):** local `presets.json` + custom `resolvers.json`, no remote/signed catalog/Ed25519/runtime fetch, no `curated-routes.json` or route asset; T-4 initial presets deferred to M1 owner review.
- [ ] **O-4 confirmed:** `PLAIN_UDP`, `DOT`, `DOH` HTTP/2 POST only; UDP→DoT/DoH order; no DoQ/DoH3/DoH GET; fail-closed encrypted; upstream TC internal TCP fallback included; limitations (no DNSSEC validation, HTTP/1.1-only DoH unsupported) accepted.
- [ ] **O-7 confirmed and clarified:** minSdk 33 / compileSdk 36 / targetSdk 36; **explicit decision on ADR-007/T-1's 35 fallback** (either require 36 or pre-authorize a 35 fallback with consequences).
- [ ] **O-8 confirmed:** English + Persian (RTL) only, in-app switcher, no Russian.
- [ ] Record O-9 (no telemetry/ads/accounts/cloud; local diagnostics only), O-11 (no iOS) as fixed constraints; record acceptance of O-10 (C ABI/JNI technical baseline) and O-12 (A22 API 33 hardware only, Android 14–16 untested residual risk). If O-7/O-12 residual or any pre-decision risk in §4.1 is not accepted, resolve before M0.
- [ ] If any confirmation rejects/expands scope (e.g., STRICT, DoQ, full-tunnel, resolver-route capture, remote catalog), **re-baseline `ROADMAP.md` and dependent docs/ADRs before M0/M2**.

### 6.3 Technical prerequisites

*(Plan/verify at M0 entry; implementation and CI creation must wait until approval. Items marked in-M0 are executed as the first M0 bootstrap and must pass its gate.)*

- [ ] GitHub account access, SSH key/authentication on Termux, and repository permission ready; exact private/public choice and repo/account name available; Actions availability and Google Maven/Maven Central reachability confirmed (to be tested in-M0; design environment could not reach Google Maven).
- [ ] Exact toolchain pins T-1 selected from live registries during M0 bootstrap (AGP, Compose BOM, AndroidX, build-tools, NDK patch, Rust stable, cargo-ndk invocation) and recorded in `libs.versions.toml`, `rust-toolchain.toml`, `gradle-wrapper.properties`/release manifest; Gradle 9.9.4 + `distributionSha256Sum`, Kotlin 2.5.0, JDK 17; repositories `google()` then `mavenCentral()` only; no dynamic versions. No guessing from memory.
- [ ] Independent repository `aetherdns` created only after approvals, with `docs/architecture/` populated, canonical `LICENSE` (O-6) and `README.md`; not a fork; no reference source, reference keystore, WebView/Capacitor files, `local.properties`, third-party Maven mirror, or catalog signing/dependency code.
- [ ] Repository skeleton: 2 Gradle modules (`:app`, `:core`), 3 Rust crates (`aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit`), `Cargo.lock`, `.gitignore` covering keystores/keystore props/local.properties/build dirs; no Hilt/KSP/Koin/UniFFI/JNA.
- [ ] CI skeleton (in-M0): `ci.yml` with Rust fmt/clippy/test locked, arm64 native build + 16 KB alignment check, Gradle lint/unit tests/debug APK; `release.yml` with tag/dispatch validation, reuse CI, signed release build, verification, checksums/manifest; Actions pinned to full commit SHAs; least-privilege permissions; no PR secrets; no third-party build scripts.
- [ ] Frozen contracts frozen at M0: config JSON schema 1 (`schema/ipv6/primary/fallbacks[]`, resolver fields, unknown fields rejected, `ipv6=false` requires ≥1 IPv4 address); stats JSON schema 1 including `engineVersion` and routing/drop counters (`drop_unexpected_destination`, `drop_ip_family_disabled`, `drop_non_udp`, `drop_oversize_udp`, `client_tcp_unsupported`); shared TUN constants (`10.111.222.1`/`.3`, `fd00::2`/`::3`); C ABI `aether_engine_*` + `aether_free_string`; 7 JNI functions; 3 callbacks; native result codes 0..9; engine states 0..5; `AetherErrorCode` mapping.
- [ ] Static assets structure: `presets.json` placeholder validated by JVM tests; assertion that no `curated-routes.json`/route-list asset exists; no catalog crate/signature tooling.
- [ ] Build/verification scripts prepared (in-M0): 16 KB alignment assertion (`llvm-readelf -l` expects `0x4000` LOAD alignment), version/tag/manifest validation, signer verification, checksums/manifest generation; R8 keep-rule plan for NativeBridge/serializers.
- [ ] FFI smoke plan (in-M0): `NativeBridge` loads `.so` on A22; `nativeCreate` → `nativeGetStats` returns `engineVersion` → `nativeDestroy`; bad config → `INVALID_CONFIG`; `UnsatisfiedLinkError` not swallowed.
- [ ] T-2 crypto provider (`ring` vs `aws-lc-rs`) spike attempted in M0/M2; T-3 codec spike planned M2/M3; T-5 internal TCP details at M3; T-4 presets at M1; T-1 resolved/documented deviation (subject to O-7 clarification).
- [ ] Debug APK artifact downloadable/installable on A22; signed `v0.0.x` prerelease dry run executed only after security prerequisites (below) and verified; no emulator/cloud requirement.
- [ ] No changes to reference repository (`dnschanger-mobile` remains clean @ `74d7aa1`); no reference source/key copied.

### 6.4 Security prerequisites

*(Must be in place before M0 signing/release activity; none exist yet and none may be created before approvals.)*

- [ ] Canonical MIT LICENSE text + copyright holder line/year + attribution decision complete (O-6/O-13); no corrupted reference LICENSE copied; if reference text/data reused, verified attribution included.
- [ ] Release keystore generated on phone per approved O-1 (PKCS12, RSA 4096, alias `aetherdns-release`, validity 10000 days); strong password/custody scheme confirmed; ADR-008 password semantics resolved; not stored in repo.
- [ ] Two independent secure backups created and restore/fingerprint verified at M0; no backup solely on phone/GitHub; full restore-and-sign drill planned before v1.0.0; no secrets in docs/chat/logs.
- [ ] Certificate SHA-256 recorded in `BUILD_AND_CI.md` §9, `SECURITY.md`, release manifest, and `AETHERDNS_CERT_SHA256` variable; canonical comparison format documented; no `PENDING` fingerprint remaining by the M0 dry-run exit.
- [ ] GitHub Actions encrypted secrets configured (`ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) and non-secret variable `AETHERDNS_CERT_SHA256`; release environment `release` protected with deployment/tag restrictions and manual approval/reviewer; branch/tag protections and 2FA; secrets only accessible to release/signing job; no `pull_request_target`; Actions pinned; least permission; `persist-credentials: false`.
- [ ] Release gate proven: missing/empty/malformed secrets fail fast with clear error; decode only to `$RUNNER_TEMP`; temporary keystore/password material deleted in `always()`; no secrets echoed; `assembleRelease` cannot fall back to debug signing; `apksigner verify --verbose --print-certs` exit status checked; signer SHA-256 equals expected; debug cert/multiple signers rejected; `zipalign -c -P 16`; manifest/ABI/version/debuggable/allowBackup/cleartext checks; checksums + release manifest; no secret leakage in artifacts/logs.
- [ ] Signed `v0.0.x` prerelease dry run produced with the **real release key** (never debug-signed, never v1); published/verified fingerprint matches recorded value; treat as real identity if installed/published.
- [ ] Supply-chain/privacy controls: committed `Cargo.lock`, Gradle wrapper checksum, pinned action SHAs, no third-party Maven mirrors, optional cargo-deny/verification metadata if cheap, dependency license review, no telemetry/crash SDKs, manifest/backup/FGS assertions, no reference key/source; tests for missing secrets and signer mismatch.
- [ ] Security invariants SI-01..SI-17 mapped to tests/gates; at M0 at least the skeleton/itemized checks (assets/no route asset, FFI smoke, secret-failure/signer gate, alignment) are green; no claim that untested A22 behavior is verified.

### 6.5 Actions that must wait until approval

- [ ] **Do not create the `aetherdns` repository** (public or private), GitHub organization/repo, branches, or releases.
- [ ] **Do not create or copy any project files** (source, README, LICENSE, docs/architecture copy, `.gitignore`, scripts, manifests, assets, configs, workflows). Do not create a fork.
- [ ] **Do not generate, export, back up, or upload signing keys**, and do not create/change GitHub secrets, variables, environments, or fingerprint records. Do not request or handle secrets. Do not record a fingerprint before a real key exists.
- [ ] **Do not create CI/release workflows, tags, `v0.0.x` dry run, APK builds, installs, or publication**; do not build an APK.
- [ ] **Do not install dependencies/toolchains** (Android SDK/NDK, Gradle, Kotlin, Rust, keytool/openjdk, etc.) for implementation; do not implement code or start M0/M1/M2.
- [ ] **Do not modify existing design documents, `NETWORK_ROUTING_REVIEW.md`, the audit report, or the reference repository**; do not start modifying the reference repo, copying reference source, or deleting anything.
- [ ] **Do not start M0** until the owner has recorded the mandatory approvals/confirmations and explicitly authorized M0; do not treat this review, the default plan, or the "recommended" labels as approval.

---

## 7. Final verdict, blockers, and recommended owner action

### 7.1 Overall verdict

**Recommend conditional approval of the v2.1 baseline after the clarifications below; do not approve unconditionally and do not start M0 yet.**

The architecture is well-developed and the v2.1 routing correction is the right direction. The remaining blockers are mostly **decision/process gaps**, not a need to redesign the system. The most important reader takeaway is that AetherDNS is intentionally a bounded system-resolver DNS capture tool, not a leak-proof VPN: O-3/O-5 and the limitations in §4.1 must be accepted with that understanding. The strongest parts are the protect-before-connect/TLS/bootstrap controls, bounded parser/resource rules, explicit FFI safety boundaries, honest limitations copy, and the fail-closed signing/fingerprint strategy. The weakest parts before M0 are the unresolved owner decisions, the ADR-007 SDK-35 escape hatch, the missing O-6 copyright-holder line, and the signing procedure details that must be tightened before generating a key.

### 7.2 Blockers

1. **Owner approvals:** O-1, O-2, O-6 and O-13 are not recorded; O-2 visibility/account/org and O-6 copyright-holder line are unspecified.
2. **Owner confirmations:** revised v2.1 O-3 and O-5, plus O-4, O-7 and O-8, are not recorded; O-3/O-5 are M0-entry gates under the roadmap/testing plan.
3. **Document clarifications:** ADR-007/T-1's 35 fallback conflicts with O-7's 36 requirement; ADR-008's PKCS12 password handling, backup-verification timing, protected release environment/tag rules and fingerprint normalization need to be fixed before M0 key generation.
4. **Pre-decision risks not yet acknowledged:** Android Private DNS behavior, IPv6 `allowFamily`/IPv6-only behavior, client TCP/53 timeout and MTU truncation impact, virtual-address collision, phone-only/T-1 toolchain constraints, signing-key custody, and Android 14–16 untested hardware.
5. **M0 prerequisites absent:** no key/fingerprint/verified backups/GitHub secrets/protected environment/CI gate/release dry run; T-1 toolchain pins and T-2/T-3 spikes unresolved.
6. **No implementation evidence:** by design no code exists, no APK is built, no device tests have been run. All `[OPEN]`/`[ASSUMPTION]`/`[UNVERIFIED]` items remain open; they are not silently resolved by this review.

### 7.3 M0-readiness statement

**M0 is NOT ready to start.** The v2.1 design baseline is conditionally sound, but M0 must not create the repository, keystore, license, secrets, workflows, or dry-run release until the four mandatory approvals and the required confirmations are recorded, the ADR-007/ADR-008 and O-6 clarifications are resolved, and the owner explicitly authorizes M0. Once those are recorded and the M0 entry checklist is satisfied, M0 can proceed under the documented gates.

### 7.4 Recommended next action

1. Owner reads this review and the canonical `OWNER_DECISIONS.md` / `DECISIONS.md` sections, then records explicit choices in `OWNER_DECISIONS.md` §5 (or the new repo's decision log after creation):
   - **O-1:** approve or amend `app.aetherdns` + new release key; accept fresh install/no migration; confirm key-custody plan.
   - **O-2:** choose private vs public, account/org, GitHub Releases-only; accept Actions cost/exposure.
   - **O-6:** approve canonical MIT and provide exact copyright-holder line/year plus reuse/no-reuse answer.
   - **O-13:** approve independent `aetherdns`, no fork/no code copy, AetherDNS name, manual resolver re-entry, attribution approach.
   - **O-3/O-5:** re-confirm revised v2.1 text with the bounded-coverage limitations accepted.
   - **O-4/O-7/O-8:** confirm; resolve whether SDK 35 fallback is allowed; acknowledge O-9/O-11 fixed constraints, O-10/O-12 technical defaults and residual risks.
2. Clarify ADR-007 (36 vs 35) and ADR-008 (password scheme, backup verification at M0, protected release environment/tag rules, fingerprint normalization) before M0; record amendments/clarifications per the decision protocol.
3. Explicitly acknowledge the pre-decision risks in §4.1 (or request a scope change/re-baseline if any is unacceptable, especially full-tunnel/STRICT, DoQ, or client TCP/53).
4. Only then explicitly authorize M0 and execute the signing/key/CI order in §5.6 and the M0 gate checklist in §6. Until then, take **no M0 action** and create no repository, source, license, key, secret, workflow, or artifact.

---

**Review conclusion:** The v2.1 design baseline is ready for owner decision, not for implementation. No owner approval has been given here, no existing document or repository was modified, and no M0 work was started.
