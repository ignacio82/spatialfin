#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$REPO_ROOT"

# 1. Ensure legacy player/xr native binaries are removed (no duplicate packaging).
if find player/xr/src/main/jniLibs -name "libass_jni.so" 2>/dev/null | grep -q .; then
    echo "ERROR: Legacy player/xr/src/main/jniLibs/**/libass_jni.so still exists; delete it." >&2
    exit 1
fi

LIBASS_KT="player/core/src/main/java/dev/jdtech/jellyfin/player/core/subtitles/LibassRenderer.kt"
if [[ ! -f "$LIBASS_KT" ]]; then
    echo "ERROR: Expected $LIBASS_KT not found." >&2
    exit 1
fi

# Extract all external fun names from LibassRenderer.kt (camelCase without underscores).
mapfile -t NATIVE_METHODS < <(grep -oP 'external\s+fun\s+\K[A-Za-z0-9]+' "$LIBASS_KT" | sort -u)
if [[ "${#NATIVE_METHODS[@]}" -eq 0 ]]; then
    echo "ERROR: No external fun declarations found in $LIBASS_KT." >&2
    exit 1
fi

PREFIX="Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_"
ABIS=("arm64-v8a" "armeabi-v7a")

for ABI in "${ABIS[@]}"; do
    SO_PATH="player/core/src/main/jniLibs/${ABI}/libass_jni.so"
    if [[ ! -f "$SO_PATH" ]]; then
        echo "ERROR: Missing native binary $SO_PATH" >&2
        exit 1
    fi
    if head -c 40 "$SO_PATH" | grep -q '^version https://git-lfs\.github\.com/spec'; then
        echo "ERROR: $SO_PATH is a Git LFS pointer file, not an ELF binary. Run 'git lfs pull' (or set 'lfs: true' in actions/checkout)." >&2
        exit 1
    fi

    # 2. Verify 16 KB ELF LOAD segment alignment (Android 15+ / Play Store targetSdk 36).
    mapfile -t ALIGNS < <(readelf -lW "$SO_PATH" | awk '$1 == "LOAD" { print $NF }')
    if [[ "${#ALIGNS[@]}" -eq 0 ]]; then
        echo "ERROR: Could not read ELF LOAD segments from $SO_PATH" >&2
        exit 1
    fi
    for ALIGN in "${ALIGNS[@]}"; do
        ALIGN_DEC=$((ALIGN))
        if [[ "$ALIGN_DEC" -lt 16384 ]]; then
            echo "ERROR: $SO_PATH has LOAD alignment $ALIGN (< 0x4000 / 16 KB)" >&2
            exit 1
        fi
    done

    # 3. Verify every Kotlin external fun is exported in the .so.
    SYMBOLS="$(nm -D --defined-only "$SO_PATH")"
    for METHOD in "${NATIVE_METHODS[@]}"; do
        EXPECTED="${PREFIX}${METHOD}"
        if ! grep -qw "$EXPECTED" <<< "$SYMBOLS"; then
            echo "ERROR: Missing JNI symbol $EXPECTED in $SO_PATH" >&2
            exit 1
        fi
    done
    echo "OK: $SO_PATH verified (${#NATIVE_METHODS[@]} JNI symbols, >=16 KB LOAD alignment)"
done

# 4. Compile and run host-C RGBA pixel-blending contract test against ass_rgba_blend.h.
TMP_BIN="$(mktemp /tmp/ass_rgba_blend_test.XXXXXX)"
trap 'rm -f "$TMP_BIN"' EXIT
cc -std=c11 -Wall -Wextra -Werror \
    player/core/src/test/cpp/ass_rgba_blend_test.c \
    -o "$TMP_BIN"
"$TMP_BIN"
