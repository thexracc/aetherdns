#!/usr/bin/env bash
# Build the arm64-v8a Rust core library and place it in the Android jniLibs
# directory. Requires Rust (pinned by rust/rust-toolchain.toml), the
# aarch64-linux-android target, cargo-ndk, and Android NDK 28.2.13676358.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
rust_dir="$repo_root/rust"
out_dir="${AETHERDNS_JNI_OUT:-$repo_root/android/app/src/main/jniLibs}"

if ! cargo ndk --version >/dev/null 2>&1; then
    echo "error: cargo-ndk is required (pinned version 4.1.2)" >&2
    exit 1
fi

if [[ -z "${ANDROID_NDK_HOME:-}" && -n "${ANDROID_NDK_ROOT:-}" ]]; then
    export ANDROID_NDK_HOME="$ANDROID_NDK_ROOT"
fi

if [[ -z "${ANDROID_NDK_HOME:-}" && -n "${ANDROID_HOME:-}" ]]; then
    latest_ndk="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1 || true)"
    if [[ -n "$latest_ndk" ]]; then
        export ANDROID_NDK_HOME="$latest_ndk"
    fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    echo "error: ANDROID_NDK_HOME/ANDROID_NDK_ROOT/ANDROID_HOME NDK not found" >&2
    exit 1
fi

if [[ ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "error: Android NDK directory does not exist: $ANDROID_NDK_HOME" >&2
    exit 1
fi

mkdir -p "$out_dir"
cd "$rust_dir"

export SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-$(git log -1 --format=%ct 2>/dev/null || date +%s)}"

cargo ndk -t arm64-v8a --platform 33 \
    -o "$out_dir" \
    build --release --locked -p aetherdns-ffi

lib="$out_dir/arm64-v8a/libaetherdns_core.so"
if [[ ! -f "$lib" ]]; then
    echo "error: expected native library was not produced: $lib" >&2
    exit 1
fi

# Optional unstripped-symbol build for CI artifact retention (never packaged).
if [[ -n "${AETHERDNS_SYMBOLS_OUT:-}" ]]; then
    mkdir -p "$AETHERDNS_SYMBOLS_OUT"
    CARGO_PROFILE_RELEASE_STRIP=none CARGO_PROFILE_RELEASE_DEBUG=line-tables-only \
        cargo ndk -t arm64-v8a --platform 33 \
        -o "$AETHERDNS_SYMBOLS_OUT" \
        build --release --locked -p aetherdns-ffi
    symbols_lib="$AETHERDNS_SYMBOLS_OUT/arm64-v8a/libaetherdns_core.so"
    if [[ ! -f "$symbols_lib" ]]; then
        echo "error: unstripped native library was not produced: $symbols_lib" >&2
        exit 1
    fi
fi

echo "Built $lib"
