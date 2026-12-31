#!/usr/bin/env bash
# Self-test for the signing preflight: verifies each failure mode exits
# non-zero with a clear message. Uses only dummy values; no real secrets.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
script="$repo_root/scripts/validate-signing-env.sh"

run_expect_fail() {
    local expected="$1"
    shift
    local output
    if output="$(env -i PATH="$PATH" "$@" bash "$script" 2>&1)"; then
        echo "error: expected failure but script succeeded: $output" >&2
        exit 1
    fi
    if [[ "$output" != *"$expected"* ]]; then
        echo "error: expected message containing '$expected', got: $output" >&2
        exit 1
    fi
}

run_expect_fail "missing or empty secret/variable" \
    ANDROID_KEYSTORE_BASE64= KEYSTORE_PASSWORD= KEY_ALIAS= KEY_PASSWORD= AETHERDNS_CERT_SHA256=

run_expect_fail "must be aetherdns-release" \
    ANDROID_KEYSTORE_BASE64=ZHVtbXk= KEYSTORE_PASSWORD=pass KEY_ALIAS=wrong KEY_PASSWORD=pass \
    AETHERDNS_CERT_SHA256="$(printf 'a%.0s' {1..64})"

run_expect_fail "must match" \
    ANDROID_KEYSTORE_BASE64=ZHVtbXk= KEYSTORE_PASSWORD=pass KEY_ALIAS=aetherdns-release KEY_PASSWORD=other \
    AETHERDNS_CERT_SHA256="$(printf 'a%.0s' {1..64})"

run_expect_fail "64 lowercase hex" \
    ANDROID_KEYSTORE_BASE64=ZHVtbXk= KEYSTORE_PASSWORD=pass KEY_ALIAS=aetherdns-release KEY_PASSWORD=pass \
    AETHERDNS_CERT_SHA256=ABC

run_expect_fail "single valid base64 line" \
    "ANDROID_KEYSTORE_BASE64=ZHU=bW15" KEYSTORE_PASSWORD=pass KEY_ALIAS=aetherdns-release KEY_PASSWORD=pass \
    AETHERDNS_CERT_SHA256="$(printf 'a%.0s' {1..64})"

# Valid shape should pass.
env -i PATH="$PATH" \
    ANDROID_KEYSTORE_BASE64=ZHVtbXk= \
    KEYSTORE_PASSWORD=pass \
    KEY_ALIAS=aetherdns-release \
    KEY_PASSWORD=pass \
    AETHERDNS_CERT_SHA256="$(printf 'a%.0s' {1..64})" \
    bash "$script" >/dev/null

echo "Signing guard self-tests passed."
