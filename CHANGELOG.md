# Changelog

All notable changes to AetherDNS are recorded here. Versions follow Semantic Versioning; release tags use `vMAJOR.MINOR.PATCH[-prerelease]`.

## [Unreleased]

### Added
- M0 repository bootstrap: MIT license, approved v2.2 architecture docs, Gradle (`:app`, `:core`) and Cargo (`aetherdns-core`, `aetherdns-ffi`, `aetherdns-testkit`) skeletons.
- Frozen config/stats JSON schema 1 contracts and shared TUN routing constants (`10.111.222.1`/`.3`, `fd00::2`/`::3`).
- C ABI `aether_engine_*` + `aether_free_string` and 7-function JNI shim with 3 callbacks.
- CI and signed release workflow skeleton with certificate fingerprint, 16 KB alignment, manifest/ABI, and checksum verification.

### Security
- Release signing fails closed when secrets are missing/empty/unequal; signer certificate SHA-256 must match `AETHERDNS_CERT_SHA256`.
