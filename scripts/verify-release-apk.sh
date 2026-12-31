#!/usr/bin/env bash
# Verify a signed release APK before publishing.
#
# Usage: scripts/verify-release-apk.sh <apk> <expected-version-name> <expected-version-code>
# Required env: AETHERDNS_CERT_SHA256 (canonical 64-char lowercase hex)
# Required tools: apksigner, zipalign, aapt2, unzip
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <apk> <expected-version-name> <expected-version-code>" >&2
    exit 2
fi

apk="$1"
expected_version_name="$2"
expected_version_code="$3"

for tool in apksigner zipalign aapt2 unzip; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "error: required tool not found on PATH: $tool" >&2
        exit 1
    fi
done

if [[ ! -f "$apk" ]]; then
    echo "error: APK not found: $apk" >&2
    exit 1
fi

normalize_hex() {
    printf '%s' "$1" | tr '[:upper:]' '[:lower:]' | tr -d ':[:space:]'
}

expected_sha="$(normalize_hex "${AETHERDNS_CERT_SHA256:-}")"
if [[ ! "$expected_sha" =~ ^[0-9a-f]{64}$ ]]; then
    echo "error: AETHERDNS_CERT_SHA256 must normalize to 64 hex characters" >&2
    exit 1
fi

apksigner_output="$(apksigner verify --verbose --print-certs "$apk")"
signer_count="$(printf '%s\n' "$apksigner_output" | grep -c 'certificate SHA-256 digest:' || true)"
if [[ "$signer_count" -ne 1 ]]; then
    echo "error: expected exactly one signer certificate, found $signer_count" >&2
    printf '%s\n' "$apksigner_output" >&2
    exit 1
fi

actual_sha="$(printf '%s\n' "$apksigner_output" | awk '/Signer #1 certificate SHA-256 digest:/ { print $NF }' | head -1)"
actual_sha="$(normalize_hex "$actual_sha")"
if [[ "$actual_sha" != "$expected_sha" ]]; then
    echo "error: signer certificate SHA-256 mismatch" >&2
    echo "  expected: $expected_sha" >&2
    echo "  actual:   $actual_sha" >&2
    exit 1
fi
echo "OK: signer certificate SHA-256 matches AETHERDNS_CERT_SHA256"

if ! zipalign -c -P 16 -v 4 "$apk" >/dev/null; then
    echo "error: APK failed zipalign -c -P 16 -v 4" >&2
    zipalign -c -P 16 -v 4 "$apk" >&2 || true
    exit 1
fi
echo "OK: APK is 16 KB zipaligned"

badging="$(aapt2 dump badging "$apk")"
package_line="$(printf '%s\n' "$badging" | grep -m1 '^package:')"
actual_package="$(printf '%s\n' "$package_line" | sed -E "s/^package: name='([^']+)'.*/\1/")"
actual_code="$(printf '%s\n' "$package_line" | sed -E "s/.*versionCode='([^']+)'.*/\1/")"
actual_name="$(printf '%s\n' "$package_line" | sed -E "s/.*versionName='([^']+)'.*/\1/")"

if [[ "$actual_package" != "app.aetherdns" ]]; then
    echo "error: unexpected package name: $actual_package" >&2
    exit 1
fi
if [[ "$actual_code" != "$expected_version_code" ]]; then
    echo "error: versionCode mismatch: expected $expected_version_code, got $actual_code" >&2
    exit 1
fi
if [[ "$actual_name" != "$expected_version_name" ]]; then
    echo "error: versionName mismatch: expected $expected_version_name, got $actual_name" >&2
    exit 1
fi
if printf '%s\n' "$badging" | grep -q 'application-debuggable'; then
    echo "error: APK is debuggable" >&2
    exit 1
fi
echo "OK: package app.aetherdns versionName=$actual_name versionCode=$actual_code is not debuggable"

manifest_tree="$(aapt2 dump xmltree --file AndroidManifest.xml "$apk")"

# aapt2 output may qualify attributes with the android prefix or namespace URI,
# and build-tools versions differ in boolean rendering (`=false` vs
# `=(type 0x12)0x0`, optionally followed by a raw representation).
manifest_bool_matches() {
    local attr="$1" text_value="$2" typed_value="$3"
    printf '%s\n' "$manifest_tree" \
        | grep -Eq "${attr}\([^)]*\)=(\(type 0x12\)${typed_value}|${text_value})([[:space:]]|$)"
}
check_bool_attr() {
    local attr="$1" text_value="$2" typed_value="$3" description="$4"
    if ! manifest_bool_matches "$attr" "$text_value" "$typed_value"; then
        echo "error: AndroidManifest.xml must set ${description}" >&2
        echo "actual ${attr} line(s):" >&2
        printf '%s\n' "$manifest_tree" | grep -E "$attr" >&2 || echo "  (none found)" >&2
        exit 1
    fi
}
check_bool_attr allowBackup false 0x0 "android:allowBackup=false"
check_bool_attr usesCleartextTraffic false 0x0 "android:usesCleartextTraffic=false"
if manifest_bool_matches debuggable true 0xffffffff; then
    echo "error: AndroidManifest.xml sets android:debuggable=true" >&2
    exit 1
fi

# M0 manifest allow-list: no permissions, services, receivers, or providers.
for forbidden in 'E: uses-permission' 'E: permission' 'E: service' 'E: receiver' 'E: provider'; do
    if printf '%s\n' "$manifest_tree" | grep -q "$forbidden"; then
        echo "error: manifest contains forbidden element for M0 allow-list: $forbidden" >&2
        exit 1
    fi
done
echo "OK: manifest backup/cleartext/debug and M0 allow-list checks passed"

lib_entries="$(unzip -Z1 "$apk" | grep '^lib/' | sort || true)"
expected_libs=$'lib/arm64-v8a/libaetherdns_core.so\nlib/arm64-v8a/libandroidx.graphics.path.so\nlib/arm64-v8a/libdatastore_shared_counter.so'
if [[ "$lib_entries" != "$expected_libs" ]]; then
    echo "error: unexpected native libraries in APK" >&2
    echo "expected:" >&2
    printf '%s\n' "$expected_libs" >&2
    echo "actual:" >&2
    printf '%s\n' "$lib_entries" >&2
    exit 1
fi
echo "OK: APK native libraries are arm64-v8a-only and match the pinned allow-list"

echo "Release APK verification passed."
