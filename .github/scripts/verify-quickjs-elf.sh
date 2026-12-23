#!/usr/bin/env bash
# Verifies 16 KB ELF LOAD alignment (>= 0x4000) on packaged 64-bit QuickJS native libraries.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

ARTIFACT="${1:-}"
ENTRY_PREFIX=""

if [[ -z "$ARTIFACT" ]]; then
    if [[ -f "app/unified/build/outputs/bundle/libreRelease/spatialfin-libre-release.aab" ]]; then
        ARTIFACT="app/unified/build/outputs/bundle/libreRelease/spatialfin-libre-release.aab"
        ENTRY_PREFIX="base/lib/arm64-v8a/"
    elif [[ -f "app/unified/build/outputs/apk/libre/debug/spatialfin-libre-arm64-v8a-debug.apk" ]]; then
        ARTIFACT="app/unified/build/outputs/apk/libre/debug/spatialfin-libre-arm64-v8a-debug.apk"
        ENTRY_PREFIX="lib/arm64-v8a/"
    else
        echo "ERROR: No built libreRelease AAB or arm64-v8a libreDebug APK found." >&2
        exit 1
    fi
else
    if [[ "$ARTIFACT" == *.aab ]]; then
        ENTRY_PREFIX="base/lib/arm64-v8a/"
    else
        ENTRY_PREFIX="lib/arm64-v8a/"
    fi
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mapfile -t SO_ENTRIES < <(unzip -Z1 "$ARTIFACT" | grep -E "^${ENTRY_PREFIX}libquickjs.*\.so$" || true)
if [[ "${#SO_ENTRIES[@]}" -eq 0 ]]; then
    echo "ERROR: No ${ENTRY_PREFIX}libquickjs*.so binaries found inside $ARTIFACT" >&2
    exit 1
fi

for ENTRY in "${SO_ENTRIES[@]}"; do
    OUT_FILE="$TMP_DIR/$(basename "$ENTRY")"
    unzip -p "$ARTIFACT" "$ENTRY" > "$OUT_FILE"
    mapfile -t ALIGNS < <(readelf -lW "$OUT_FILE" | awk '$1 == "LOAD" { print $NF }')
    if [[ "${#ALIGNS[@]}" -eq 0 ]]; then
        echo "ERROR: Could not read ELF LOAD segments from $ENTRY" >&2
        exit 1
    fi
    for ALIGN in "${ALIGNS[@]}"; do
        ALIGN_DEC=$((ALIGN))
        if [[ "$ALIGN_DEC" -lt 16384 ]]; then
            echo "ERROR: $ENTRY has LOAD alignment $ALIGN (< 0x4000 / 16 KB)" >&2
            exit 1
        fi
    done
    echo "OK: $ENTRY verified (>= 16 KB LOAD alignment)"
done
