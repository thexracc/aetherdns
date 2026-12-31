#!/usr/bin/env bash
# Verify every ELF LOAD segment in the arm64-v8a native library is 16 KB aligned
# (Align 0x4000), as required by Android 15+ 16 KB page-size devices.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
lib="${1:-$repo_root/android/app/src/main/jniLibs/arm64-v8a/libaetherdns_core.so}"

if [[ ! -f "$lib" ]]; then
    echo "error: native library not found: $lib" >&2
    exit 1
fi

readelf=""
search_roots=(
    "${ANDROID_NDK_HOME:-}"
    "${ANDROID_NDK_ROOT:-}"
    "${ANDROID_HOME:-}"
    "${ANDROID_SDK_ROOT:-}"
    "/usr/local/lib/android/sdk"
)

for root in "${search_roots[@]}"; do
    [[ -z "$root" ]] && continue
    while IFS= read -r candidate; do
        if [[ -x "$candidate" ]]; then
            readelf="$candidate"
            break 2
        fi
    done < <(find "$root" -path '*/toolchains/llvm/prebuilt/*/bin/llvm-readelf' -type f 2>/dev/null | sort -V | tail -5)
done

if [[ -z "$readelf" ]]; then
    if command -v llvm-readelf >/dev/null 2>&1; then
        readelf="$(command -v llvm-readelf)"
    elif command -v readelf >/dev/null 2>&1; then
        readelf="$(command -v readelf)"
    else
        echo "error: llvm-readelf/readelf not found" >&2
        exit 1
    fi
fi

echo "Inspecting $lib with $readelf"
program_headers="$("$readelf" -lW "$lib")"
loads="$(printf '%s\n' "$program_headers" | awk '$1 == "LOAD" { print }')"
if [[ -z "$loads" ]]; then
    echo "error: no LOAD segments found in $lib" >&2
    exit 1
fi

failed=0
printf '%s\n' "$loads" | while IFS= read -r line; do
    align="$(printf '%s\n' "$line" | awk '{ print $NF }')"
    if [[ "$align" != "0x4000" ]]; then
        echo "error: LOAD segment is not 16 KB aligned (Align=$align): $line" >&2
        exit 1
    fi
    echo "OK: $line"
done

if ! printf '%s\n' "$loads" | awk '{ if ($NF != "0x4000") exit 1 }'; then
    failed=1
fi
if [[ "$failed" -ne 0 ]]; then
    echo "error: one or more LOAD segments are not aligned to 0x4000" >&2
    exit 1
fi

echo "OK: all LOAD segments are aligned to 0x4000"
