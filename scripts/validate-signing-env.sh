#!/usr/bin/env bash
# Fail-closed preflight for release signing credentials. Never prints secret
# values; only names and the expected certificate fingerprint on mismatch.
set -euo pipefail

missing=()
for name in ANDROID_KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD AETHERDNS_CERT_SHA256; do
    if [[ -z "${!name:-}" ]]; then
        missing+=("$name")
    fi
done

if (( ${#missing[@]} > 0 )); then
    echo "Release signing refused: missing or empty secret/variable(s): ${missing[*]}" >&2
    exit 1
fi

if [[ "${KEY_ALIAS}" != "aetherdns-release" ]]; then
    echo "Release signing refused: KEY_ALIAS must be aetherdns-release" >&2
    exit 1
fi

if [[ "${KEYSTORE_PASSWORD}" != "${KEY_PASSWORD}" ]]; then
    echo "Release signing refused: KEYSTORE_PASSWORD and KEY_PASSWORD must match (PKCS12 single-password)" >&2
    exit 1
fi

if [[ ! "${AETHERDNS_CERT_SHA256}" =~ ^[0-9a-f]{64}$ ]]; then
    echo "Release signing refused: AETHERDNS_CERT_SHA256 must be 64 lowercase hex characters" >&2
    exit 1
fi

if [[ "${ANDROID_KEYSTORE_BASE64}" =~ [[:space:]] ]] || \
    [[ ! "${ANDROID_KEYSTORE_BASE64}" =~ ^[A-Za-z0-9+/]+={0,2}$ ]] || \
    (( ${#ANDROID_KEYSTORE_BASE64} % 4 != 0 )); then
    echo "Release signing refused: ANDROID_KEYSTORE_BASE64 must be a single valid base64 line without whitespace" >&2
    exit 1
fi

echo "Signing credential shape OK (values not displayed)."
