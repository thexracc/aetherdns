# AetherDNS — Owner Decision Register (Personal Use)

**Status:** APPROVED / CONFIRMED — owner sign-off recorded 2026-12-31 · **Version:** 2.2 · **Date:** 2026-12-31
**Scope:** One owner, one primary device (Samsung Galaxy A22, Android 13 / API 33, arm64), phone-only Termux development, GitHub Actions builds, public GitHub repository and public APK releases.
**Role:** Canonical register of the thirteen owner decisions (O-1..O-13). `DECISIONS.md` summarizes these and holds ADRs; if this file and another document disagree about an owner decision, this file wins. Technical decisions T-1..T-5 remain in `DECISIONS.md`.
**v2.2 sign-off:** The owner confirmed the project direction and recorded the remaining decisions on 2026-12-31: AetherDNS is a straightforward, fully open-source Android DNS changer under the MIT License, primarily for personal use; public GitHub repository `aetherdns`; public APK releases through GitHub Releases; Kotlin + Jetpack Compose + Rust; English and Persian; no telemetry/ads/accounts/cloud/analytics; primary device Galaxy A22 Android 13 arm64; workflow Android + Termux + OpenCode + GitHub Actions. The owner directed resolution of the `compileSdk/targetSdk` 35-vs-36 ambiguity, finalization of the MIT header/attribution approach, clarification of the signing procedure, and authorization of M0. The approved v2.1 technical baseline (virtual-DNS-only routing, UDP/DoT/DoH, local resolvers, cache/coalescing, TLS verification, protected sockets, VPN lifecycle) is preserved.
**v2.1 revision history:** O-3 and O-5 were revised to incorporate `NETWORK_ROUTING_REVIEW.md` (virtual-DNS-only routing; no resolver/curated route capture). Both revisions are confirmed in v2.2.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. How to read and approve

- A **planning default** is not approval. Until the owner records a choice here (or in the new repository's decision log), the item stays pending.
- **Explicit approval REQUIRED** items are irreversible or hard to reverse once the first APK is installed/published or source is published: application identity/signing key (O-1), distribution/repository visibility (O-2), license (O-6), naming/upstream relationship and attribution (O-13). All four are **approved** below.
- Other items are **Confirm before dependent milestone** (reversible, but the design and roadmap assume them) or **No approval needed** (already fixed by the stated personal-use scope or purely technical baseline). All are **confirmed/accepted** below.
- These decisions assume the fixed constraints from the owner: Android only; primary device A22/API 33/arm64; no PC; no telemetry/analytics/ads/accounts/cloud; local owner-controlled resolver config; no public remote catalog; English + Persian only; independently designed, not a fork.

---

## 2. Decision table (O-1..O-13)

| ID | Decision | Approved / confirmed direction (personal use) | Practical consequences | Reversibility | Status (2026-12-31) |
|---|---|---|---|---|---|
| **O-1** | Application identity and signing key | New application ID **`app.aetherdns`** (namespace `app.aetherdns`) and a **new** release keystore (PKCS12, RSA 4096, alias `aetherdns-release`, validity 10000 days), generated on the phone, backed up in two secure places. Do **not** reuse `com.dnschanger.app` or the reference `CN=dns` key. | The app installs alongside the reference app; no in-place update from the reference. Losing the new key blocks future updates on that install; debug builds use `.debug` suffix and coexist with release. Changing ID/key after any release is destructive (requires uninstall/reinstall). | **Low** — identity/key cannot change after release without breaking upgrades; ID can theoretically change only before first install. | **APPROVED** (irreversible identity/key); ADR-008 signing procedure clarified in v2.2. |
| **O-2** | Distribution channel and repository visibility | **Public GitHub repository `aetherdns`** under the owner's GitHub account, fully open source under MIT. **GitHub Releases only** for public APK releases (signed arm64 APK, `SHA256SUMS`, `release-manifest.json`). No Google Play, Myket, CafeBazaar, or other store. | Owner and anyone else can view/fork the source and install APKs directly from GitHub Releases. No store review, AAB, Play App Signing, data-safety form, or store listing. Public source and published artifacts cannot be made private again after distribution/forking. | **Reversible in principle** for future distribution choices; public disclosure is effectively irreversible for copies already published. | **APPROVED** (public repository + GitHub Releases only). |
| **O-3** | Leak-protection scope | **DNS-only split-tunnel with virtual-DNS-only routes (Alternative A, v2.1 confirmed):** distinct synthetic local TUN addresses (`10.111.222.1/32`, `fd00::2/128`) and virtual DNS addresses (`10.111.222.3`, optional `fd00::3`); routes only the virtual DNS `/32`/`/128`. No active/fallback resolver IP routes, no curated resolver routes, no default route, no `allowBypass`, no full-tunnel/`STRICT` mode. `ipv6=false` means IPv4-only DNS interception with `allowFamily(AF_INET6)` so ordinary IPv6 application traffic is not blocked. Copy must say “intercepts DNS sent through Android's system resolver only”, never “blocks all DNS leaks” or “common resolvers”. | System-resolver DNS is captured while the VPN is healthy and the engine is running, subject to Private DNS, client TCP/53, and MTU limits. Apps hardcoding their own resolver IP or using app-embedded DoH/DoT/DoQ bypass the VPN. Upstream sockets use `protect(fd)`; resolver addresses are not routed. Without OS always-on VPN + “Block connections without VPN”, DNS falls back when the VPN stops. No userspace TCP/IP stack or client TCP/53. | **Reversible in principle** (a full-tunnel mode or hardcoded-resolver capture would require a new project-sized capability, a new ADR, and a roadmap re-baseline), but not scheduled. | **CONFIRMED** (bounded system-resolver-only coverage and limitations accepted). |
| **O-4** | Protocol scope | **`PLAIN_UDP`, `DOT`, `DOH` (HTTP/2 POST only)** built in that order: UDP first (M2), then DoT and DoH (M3). No DoQ, no DoH/3, no DoH GET. Internal TCP fallback for an upstream UDP `TC=1` response is included. Encrypted resolvers fail closed (no automatic plaintext fallback). | Practical modern DNS set; DoT/DoH verified with bundled roots and strict hostname checking. A server requiring HTTP/1.1 DoH or DoH endpoints unsupported by HTTP/2 is not usable. No QUIC dependencies or DoQ tests. | **Reversible/additive** (DoQ/DoH3 or GET can be added later via a new ADR; no config placeholders are kept now). | **CONFIRMED** (also no DNSSEC validation; DO/AD forwarded). |
| **O-5** | Resolver catalog ownership/trust | **Local, owner-controlled list only.** A small immutable presets file `presets.json` bundled in the APK (reviewed well-known UDP/DoT/DoH resolvers in the repo) plus owner-created/edited custom resolvers stored locally. **No public/remote catalog, no signed catalog, no Ed25519 infrastructure, no runtime fetch.** No curated resolver route asset; `presets.json` is the only bundled resolver asset. | Owner edits `presets.json` in the repo and rebuilds to change built-in presets; custom resolvers and settings stay on-device. Nothing fetches resolver lists at runtime. Preset accuracy/freshness is the owner's responsibility at release time; provider names used factually, no provider logos unless licensed. | **Reversible** (a signed remote catalog could be designed later, but is not planned; no trust infrastructure is kept). | **CONFIRMED** (initial preset list T-4 reviewed at M1). |
| **O-6** | License | **Canonical MIT License** for the new independent public repository. Copyright line: **`Copyright (c) 2026 AetherDNS contributors`**. **No reference code, text, data, or license file is reused/copied**; the independent implementation is a clean-room design based on the reference only as product/audit input. The reference's corrupted MIT file must not be copied. If any reference text/data is ever reused later, it must be recorded with verified attribution (and a `NOTICE`/third-party attribution entry) before publication. | Permissive use/reuse; must include copyright and license text. Source and APK releases are public under MIT. | **Hard to reverse for published versions** (a released license cannot be retracted for copies already distributed). | **APPROVED** (MIT; copyright line finalized; no reference content reuse). |
| **O-7** | Minimum Android API | **`minSdk 33` (Android 13)** — the owner's device — with **`compileSdk 36`** and **`targetSdk 36`**. **No 35 fallback**: if SDK 36 tooling cannot be obtained in M0, stop and report rather than silently lowering the target. No API 26–32 compatibility branches. | Removes legacy notification/FGS/locale paths; uses `POST_NOTIFICATIONS`, per-app locale, modern network APIs directly. App will not install on Android 12 or older (acceptable for one owner). Building at target 36 on an API 33 device means newer-OS behavior is untested on hardware unless the device changes. | **Reversible** (lowering minSdk later is possible but adds compatibility/testing work; raising later drops older devices). | **CONFIRMED** (minSdk 33; compileSdk/targetSdk 36 fixed; ADR-007/T-1 ambiguity resolved). |
| **O-8** | Languages | **English + Persian (fa, RTL)** only; in-app language switcher. Drop Russian and all other languages. | Two complete string sets; RTL layout QA on Dashboard/Resolvers/Settings/dialogs; per-app locale on API 33+. No Russian translation burden. | **Reversible/additive** (add a language later). | **CONFIRMED**. |
| **O-9** | Telemetry / crash reporting / ads / accounts / cloud | **None.** No analytics, ads, accounts, cloud sync, or automatic crash upload. Diagnostics are local only (in-memory ring, user-exported via SAF, no qnames by default). A local uncaught-exception hook may write a redacted record to the local ring, never upload. | Privacy-preserving by construction; no privacy policy/consent screens for data collection; owner must read diagnostics manually. No remote crash visibility; debugging relies on local diagnostic export and CI artifacts. | **Reversible only by explicit new decision/ADR** (adding telemetry later would change the privacy posture and require consent). | **RECORDED** (fixed constraint; enforce SI-14 from M0 onward). |
| **O-10** | FFI strategy | **Handwritten C ABI + thin JNI shim** in one `aetherdns-ffi` crate; 7 JNI functions, 3 callbacks, C ABI testable on host. No UniFFI. | Smallest unsafe/JNI surface; no generated bindings, JNA, or codegen toolchain; JSON config/stats boundary with schema validation and tests. Manual maintenance if the ABI changes (coordinated Kotlin+Rust release). | **Reversible inside design** (UniFFI could replace the shim later if the boundary grows), but changes the M2 boundary implementation. | **ACCEPTED** (contract frozen at M0). |
| **O-11** | iOS future | **No iOS.** Android-only personal app; no Swift/VPN extension work, no cross-platform abstraction, no UniFFI rationale. C ABI is chosen for host-testability, not for iOS. | No iOS targets, signing, or CI; less abstraction. If an iPhone is ever added, that is a new project/decision. | **Reversible only as a new project** (no iOS scaffolding kept). | **RECORDED** (fixed constraint). |
| **O-12** | Test devices / emulators / cloud testing | **Owner's API 33 A22 only** for on-device testing; CI runs Rust/Kotlin unit tests and builds the APK. No emulator matrix, no cloud test devices, no separate API 34–36 hardware budget. Instrumentation tests are optional and not a CI gate. | Fast, cheap CI; device checklist on the A22 is the physical gate. Android 14–16 runtime behavior remains untested on hardware (residual risk if the OS is upgraded or the phone is replaced); code still declares `specialUse` FGS and target 36 for forward compatibility. | **Reversible** (emulator/physical devices can be added later if needed). | **ACCEPTED** (residual risk acknowledged; revisit only if phone/OS changes or a concrete defect justifies). |
| **O-13** | Upstream relationship, naming, attribution | **Independent public repository `aetherdns`, no code fork.** Use the reference only as product/audit input; do **not** copy its source, assets, or license. AetherDNS is a clean-room implementation; provider/preset data will be curated independently. Name: **AetherDNS**. Report upstream issues only if the owner chooses. | Clean ownership and identity; no obligation to maintain upstream compatibility or its dead features. Manual re-entry of the owner's resolvers from the old app (no cross-app storage migration; legacy import adapter dropped). | **Reversible** before publication; naming/identity becomes public once released. | **APPROVED** (MIT/public repo; no reference content reuse; attribution approach finalized). |

---

## 3. Owner sign-off record (2026-12-31)

All blocking approvals and confirmations are **recorded** in the owner's M0 direction:

1. **O-1 — APPROVED:** `app.aetherdns` + new release keystore; no reference ID/key reuse.
2. **O-2 — APPROVED:** public GitHub repository `aetherdns`; GitHub Releases only for public APK releases.
3. **O-6 — APPROVED:** canonical MIT; copyright line `Copyright (c) 2026 AetherDNS contributors`; no reference content reused; corrupted reference LICENSE not copied.
4. **O-13 — APPROVED:** independent `aetherdns` repository, AetherDNS name, no fork, clean-room implementation, attribution approach finalized.
5. **O-3 — CONFIRMED:** virtual-DNS-only split tunnel, system-resolver-only copy, IPv6 `allowFamily` semantics, MTU/client TCP/53/Private DNS limitations accepted.
6. **O-4 — CONFIRMED:** UDP + DoT + DoH (HTTP/2 POST only); no DoQ/DoH3/GET; encrypted fail closed; no DNSSEC validation.
7. **O-5 — CONFIRMED:** local presets + custom resolvers only; no route asset; no remote/signed catalog.
8. **O-7 — CONFIRMED:** minSdk 33 / compileSdk 36 / targetSdk 36; no silent 35 fallback.
9. **O-8 — CONFIRMED:** English + Persian (RTL) only.
10. **O-9 — RECORDED:** no telemetry/ads/accounts/cloud; local diagnostics only.
11. **O-10 — ACCEPTED:** C ABI + thin JNI shim; contracts frozen at M0.
12. **O-11 — RECORDED:** no iOS.
13. **O-12 — ACCEPTED:** A22 API 33 physical testing only; Android 14–16 untested residual risk accepted.

**Signing procedure clarification (part of O-1 approval; authoritative details in `BUILD_AND_CI.md` §9 and ADR-008):**
- PKCS12 keystore uses one password for store and key; `KEYSTORE_PASSWORD` and `KEY_PASSWORD` hold that same value, both non-empty, and release CI fails if either is empty or they differ.
- Two secure off-device backups are created immediately after key generation; a **restore + certificate SHA-256 verification is performed at M0** before the signing secrets are relied on.
- GitHub `release` environment is protected (required reviewer + tag/branch policy restricted to `main` and `v*` tags); signing secrets/variable are scoped to the release job only.
- Canonical fingerprint format is **64 lowercase hex characters** (SHA-256 of the DER certificate, no colons/spaces); CI normalizes `apksigner`/`keytool` output to this form and fails on mismatch.
- Order: generate on phone → back up twice → verify restored copy/fingerprint → record fingerprint → set GitHub secrets/variable → enable protected release environment → signed `v0.0.x` dry run with the real key.

---

## 4. Change control

- These decisions are approved/confirmed as of 2026-12-31. Reopening O-1/O-2/O-6/O-13 after publication is destructive/irreversible; any change requires an explicit owner decision and, where architecture changes, a new/superseding ADR.
- If the owner overrides O-3 or O-4 in a scope-expanding way (for example `STRICT`/full-tunnel, resolver route capture, or DoQ), re-baseline `ROADMAP.md` and dependent docs before M2/M3.
- Record any future approval/amendment using the template below.

---

## 5. Decision record template (copy into the new repo's decision log)

```text
Date:
Decision ID: O-_
Choice:
Owner approval: <name/handle>
Notes / consequences accepted:
```

When an item is amended, update this file's status, `DECISIONS.md` §3.1, and any linked ADR in the same change (`DECISIONS.md` §5 amendment protocol). Record the keystore certificate SHA-256 in `BUILD_AND_CI.md` §9 after M0 generation.
