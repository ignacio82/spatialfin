#!/usr/bin/env bash
set -euo pipefail

JNI_ONLY=false
NDK_PATH=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --jni-only)
            JNI_ONLY=true
            shift
            ;;
        *)
            if [[ -z "$NDK_PATH" ]]; then
                NDK_PATH="$1"
            else
                echo "Usage: $0 [--jni-only] <NDK_PATH>" >&2
                exit 1
            fi
            shift
            ;;
    esac
done

if [[ -z "$NDK_PATH" ]]; then
    echo "Usage: $0 [--jni-only] <NDK_PATH>" >&2
    echo "Example: $0 /path/to/android-ndk" >&2
    exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ABIS="arm64-v8a armeabi-v7a"
MIN_SDK=31

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
TOOLCHAIN="$NDK_PATH/toolchains/llvm/prebuilt/$HOST_OS-x86_64"

BUILD_DIR="$REPO_ROOT/build_native_work"
JNI_SRC="$REPO_ROOT/player/core/src/main/cpp/libass_jni.c"
OUT_DIR="$REPO_ROOT/player/core/src/main/jniLibs"
LINKER_PAGE_SIZE_FLAGS=(
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
mkdir -p "$BUILD_DIR"
cd "$BUILD_DIR"

meson_setup() {
    local build_dir="$1"
    local source_dir="$2"
    shift 2

    if [ -d "$build_dir" ]; then
        meson setup --wipe "$build_dir" "$source_dir" "$@"
    else
        meson setup "$build_dir" "$source_dir" "$@"
    fi
}

prepare_source() {
    local dir="$1"
    local version="$2"
    local archive_dir="$3"
    local url="$4"
    local expected_sha256="$5"
    local marker="$dir/.spatialfin-version"

    if [ -f "$marker" ] && [ "$(cat "$marker")" = "$version" ]; then
        return
    fi

    rm -rf "$dir" "$archive_dir"
    local tarball="${archive_dir}.tar.xz"
    wget -qO "$tarball" "$url"
    if [[ -n "$expected_sha256" ]]; then
        echo "${expected_sha256}  ${tarball}" | sha256sum -c -
    fi
    tar xJf "$tarball"
    rm -f "$tarball"
    mv "$archive_dir" "$dir"
    echo "$version" > "$marker"
}

FREETYPE_VER="2.14.3"
FREETYPE_SHA256="36bc4f1cc413335368ee656c42afca65c5a3987e8768cc28cf11ba775e785a5f"
FRIBIDI_VER="1.0.16"
FRIBIDI_SHA256="1b1cde5b235d40479e91be2f0e88a309e3214c8ab470ec8a2744d82a5a9ea05c"
HARFBUZZ_VER="14.1.0"
HARFBUZZ_SHA256="84673652222382b621652605f37e27d60f47b831602a69538f3474759d20389d"
LIBASS_VER="0.17.4"
LIBASS_SHA256="78f1179b838d025e9c26e8fef33f8092f65611444ffa1bfc0cfac6a33511a05a"

if [[ "$JNI_ONLY" != "true" ]]; then
    prepare_source \
        freetype \
        "$FREETYPE_VER" \
        "freetype-$FREETYPE_VER" \
        "https://download.savannah.gnu.org/releases/freetype/freetype-${FREETYPE_VER}.tar.xz" \
        "$FREETYPE_SHA256"
    prepare_source \
        fribidi \
        "$FRIBIDI_VER" \
        "fribidi-$FRIBIDI_VER" \
        "https://github.com/fribidi/fribidi/releases/download/v${FRIBIDI_VER}/fribidi-${FRIBIDI_VER}.tar.xz" \
        "$FRIBIDI_SHA256"
    prepare_source \
        harfbuzz \
        "$HARFBUZZ_VER" \
        "harfbuzz-$HARFBUZZ_VER" \
        "https://github.com/harfbuzz/harfbuzz/releases/download/${HARFBUZZ_VER}/harfbuzz-${HARFBUZZ_VER}.tar.xz" \
        "$HARFBUZZ_SHA256"
    prepare_source \
        libass \
        "$LIBASS_VER" \
        "libass-$LIBASS_VER" \
        "https://github.com/libass/libass/releases/download/${LIBASS_VER}/libass-${LIBASS_VER}.tar.xz" \
        "$LIBASS_SHA256"
fi

for ABI in $ABIS; do
    echo "Building for $ABI (jni_only=$JNI_ONLY)..."

    case "$ABI" in
        arm64-v8a)
            TARGET="aarch64-linux-android"
            CPU_FAMILY="aarch64"
            CPU="armv8-a"
            ;;
        armeabi-v7a)
            TARGET="armv7a-linux-androideabi"
            CPU_FAMILY="arm"
            CPU="armv7-a"
            ;;
        *)
            echo "Unsupported ABI: $ABI" >&2
            exit 1
            ;;
    esac

    PREFIX="$BUILD_DIR/prefix_$ABI"
    mkdir -p "$PREFIX"

    if [[ "$JNI_ONLY" != "true" ]]; then
        cat > "cross_file_$ABI.txt" <<EOF
[binaries]
c = '$TOOLCHAIN/bin/${TARGET}${MIN_SDK}-clang'
cpp = '$TOOLCHAIN/bin/${TARGET}${MIN_SDK}-clang++'
ar = '$TOOLCHAIN/bin/llvm-ar'
strip = '$TOOLCHAIN/bin/llvm-strip'
pkg-config = 'pkg-config'

[host_machine]
system = 'android'
cpu_family = '$CPU_FAMILY'
cpu = '$CPU'
endian = 'little'

[built-in options]
c_args = ['--sysroot=$TOOLCHAIN/sysroot']
cpp_args = ['--sysroot=$TOOLCHAIN/sysroot']
c_link_args = ['--sysroot=$TOOLCHAIN/sysroot', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']
cpp_link_args = ['--sysroot=$TOOLCHAIN/sysroot', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']

[properties]
pkg_config_libdir = '$PREFIX/lib/pkgconfig'
EOF

        # FreeType
        meson_setup "freetype/build_$ABI" freetype --cross-file "cross_file_$ABI.txt" --prefix="$PREFIX" -Ddefault_library=static -Dzlib=disabled -Dpng=disabled -Dharfbuzz=disabled -Dbrotli=disabled -Dbzip2=disabled
        ninja -C "freetype/build_$ABI" install

        # FriBidi
        meson_setup "fribidi/build_$ABI" fribidi --cross-file "cross_file_$ABI.txt" --prefix="$PREFIX" -Ddefault_library=static -Ddocs=false -Dtests=false
        ninja -C "fribidi/build_$ABI" install

        # HarfBuzz
        meson_setup "harfbuzz/build_$ABI" harfbuzz --cross-file "cross_file_$ABI.txt" --prefix="$PREFIX" -Ddefault_library=static -Dfreetype=enabled -Dglib=disabled -Dgobject=disabled -Dcairo=disabled -Dicu=disabled -Dtests=disabled -Ddocs=disabled --pkg-config-path="$PREFIX/lib/pkgconfig"
        ninja -C "harfbuzz/build_$ABI" install

        # Libass
        meson_setup "libass/build_$ABI" libass --cross-file "cross_file_$ABI.txt" --prefix="$PREFIX" -Ddefault_library=static -Dfontconfig=disabled -Dasm=auto -Drequire-system-font-provider=false --pkg-config-path="$PREFIX/lib/pkgconfig"
        ninja -C "libass/build_$ABI" install
    fi

    # Compile libass_jni.so
    mkdir -p "$OUT_DIR/$ABI"
    "$TOOLCHAIN/bin/${TARGET}${MIN_SDK}-clang" \
        -shared -fPIC -O3 -Wall -Wextra \
        "-I$PREFIX/include" \
        "-L$PREFIX/lib" \
        "${LINKER_PAGE_SIZE_FLAGS[@]}" \
        "$JNI_SRC" \
        -lass -lharfbuzz -lfribidi -lfreetype \
        -ljnigraphics -landroid -llog -lm -lz \
        -o "$OUT_DIR/$ABI/libass_jni.so"
    "$TOOLCHAIN/bin/llvm-strip" "$OUT_DIR/$ABI/libass_jni.so"
done

echo "Done."
