# AetherDNS

A straightforward, fully open-source Android DNS changer built with Kotlin, Jetpack Compose, and a Rust networking core. It routes DNS sent through Android's system resolver to a resolver you control — plain UDP, DNS-over-TLS, or DNS-over-HTTPS — with virtual-DNS-only split-tunnel routing, TLS verification, and protected upstream sockets.

**Status:** M0 (repository bootstrap, frozen contracts, and signed release-workflow dry run) in progress; remaining device-only FFI smoke pending. This repository does not yet implement the VPN data path; see the roadmap below. No release is published yet.

- **License:** [MIT](LICENSE) — `Copyright (c) 2026 AetherDNS contributors`
- **Platform:** Android 13+ (API 33), `arm64-v8a`
- **Languages:** English and Persian (فارسی, RTL)
- **Distribution:** public signed APK releases via GitHub Releases only
- **Privacy:** no telemetry, ads, accounts, cloud sync, or analytics

## Honest limitations (v1 design)

- AetherDNS captures **only DNS sent through Android's system resolver** while the VPN is connected and the engine is running.
- Apps that hardcode their own resolver IP or use app-embedded DoH/DoT/DoQ bypass the VPN.
- Android Private DNS (Automatic/Opportunistic or strict modes) can interfere with or bypass the virtual DNS address; only user guidance and a best-effort warning are provided.
- Client TCP/53 replies are not served: a client retrying a truncated answer over TCP/53 will time out.
- Replies are capped at the MTU-1500 limits (1472 B IPv4 / 1452 B IPv6, less with packet options); oversized answers are truncated with `TC=1`.
- There is no DNSSEC validation; DO/AD are forwarded.
- Without OS always-on VPN + "Block connections without VPN", DNS falls back to the network when the VPN stops.
- Android 14–16 behavior is code-reviewed and compiled, but only Android 13 on the primary Galaxy A22 is physically tested.

Full architecture, security invariants, limits, and roadmap are in [`docs/architecture/`](docs/architecture/README.md).

## Repository layout

| Path | Contents |
|---|---|
| `android/` | Gradle project: `:app` (Compose app) and `:core` (pure Kotlin/JVM domain contracts) |
| `rust/` | Cargo workspace: `aetherdns-core`, `aetherdns-ffi` (C ABI + thin JNI shim), `aetherdns-testkit` |
| `contracts/` | Frozen M0 JSON contracts (config/stats schema 1) and TUN constants |
| `scripts/` | Native build helper, 16 KB alignment check, release/signing verification helpers |
| `docs/architecture/` | Approved v2.2 design baseline, ADRs, owner decisions, roadmap, testing/security docs |
| `.github/workflows/` | `ci.yml` (Rust checks, arm64 native build, Gradle lint/tests/debug APK) and `release.yml` (signed release) |

## Development

The primary device (Samsung Galaxy A22, Android 13, arm64) is the editor/git client and physical test device; **GitHub Actions is the only build/sign/release environment**. No desktop or local Android SDK/NDK is required.

Local optional Rust checks on Termux:

```sh
cd rust
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
```

Build/release workflow:

1. Push a branch/PR; CI runs Rust checks, cross-compiles `libaetherdns_core.so` for `arm64-v8a`, checks 16 KB `LOAD` alignment, runs Gradle `lintDebug`, `testDebugUnitTest`, `assembleDebug`, and uploads the debug APK artifact.
2. Apply the milestone's physical-device checklist on the A22.
3. Tag `vMAJOR.MINOR.PATCH` on `main` to run `release.yml`; it reuses CI, signs with the release keystore from the protected `release` environment, verifies the certificate SHA-256 against `AETHERDNS_CERT_SHA256`, checks alignment/manifest/ABI, writes `SHA256SUMS` + `release-manifest.json`, and publishes a GitHub Release.

Signing procedure, toolchain pins, contracts, and milestone gates are documented in:
[`BUILD_AND_CI.md`](docs/architecture/BUILD_AND_CI.md), [`OWNER_DECISIONS.md`](docs/architecture/OWNER_DECISIONS.md), [`ROADMAP.md`](docs/architecture/ROADMAP.md), and [`ARCHITECTURE.md`](docs/architecture/ARCHITECTURE.md).

## Milestones

- **M0** — repository bootstrap, frozen contracts, CI skeleton, signing key setup, signed `v0.0.x` dry-run prerelease
- **M1** — Compose shell, settings, presets/custom resolvers, import/export, English/Persian
- **M2** — Rust UDP DNS core + virtual-DNS-only VPN
- **M3** — DoT, DoH, cache/coalescing, internal TCP fallback
- **M4** — lifecycle/recovery hardening, diagnostics, network transitions
- **M5** — UI polish, full test/device checklist, `v1.0.0` release

## License

MIT. Copyright (c) 2026 AetherDNS contributors. This is an independent clean-room implementation; no source, assets, or license text from any reference project is reused.
