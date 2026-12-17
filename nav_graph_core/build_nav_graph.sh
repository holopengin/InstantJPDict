#!/usr/bin/env bash
set -euo pipefail
# Build nav_graph_core Rust library for an Android ABI and (for arm64) generate
# Kotlin bindings.
#
# Usage: build_nav_graph.sh [arm64|x86_64|all]   (default: arm64)
#
# x86_64 is the emulator/local ABI and its jniLibs output is gitignored; the
# release APK ships arm64 only. x86_64 also needs an x86_64 libncnn.a prefix:
# pass NCNN_PC_DIR=/path/to/prefix (lib/libncnn.a + include/ncnn), or place it
# under target/ncnn-android-x86_64/.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
CARGO_DIR="$SCRIPT_DIR"
JAVA_SRC_DIR="$PROJECT_DIR/app/src/main/java"

# 1. Determine Android NDK path (pinned 28.2.13676358 per app/build.gradle.kts ndkVersion).
PINNED_NDK="28.2.13676358"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    sdk_roots=()
    if [ -n "${ANDROID_HOME:-}" ]; then sdk_roots+=("$ANDROID_HOME"); fi
    if [ -n "${ANDROID_SDK_ROOT:-}" ]; then sdk_roots+=("$ANDROID_SDK_ROOT"); fi
    sdk_dir=$(sed -n 's/^sdk\.dir=//p' "$PROJECT_DIR/local.properties" 2>/dev/null | head -1)
    if [ -n "$sdk_dir" ]; then sdk_roots+=("$sdk_dir"); fi
    sdk_roots+=("$HOME/Android/Sdk" "$HOME/.local/share/android-sdk" "/opt/android-sdk")
    for root in "${sdk_roots[@]}"; do
        if [ -d "$root/ndk/$PINNED_NDK" ]; then
            ANDROID_NDK_HOME="$root/ndk/$PINNED_NDK"
            break
        fi
    done
    if [ -z "${ANDROID_NDK_HOME:-}" ]; then
        for root in "${sdk_roots[@]}"; do
            if [ -d "$root/ndk" ]; then
                newest=$(ls "$root/ndk" 2>/dev/null | sort -V | tail -1)
                if [ -n "$newest" ]; then ANDROID_NDK_HOME="$root/ndk/$newest"; break; fi
            fi
        done
    fi
fi
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    echo "ERROR: ANDROID_NDK_HOME not set. Install Android NDK $PINNED_NDK via Android Studio SDK Manager." >&2
    exit 1
fi
echo "NDK: $ANDROID_NDK_HOME"

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
export PATH="$TOOLCHAIN/bin:$PATH"

# Only an explicitly supplied NCNN_PC_DIR is external; build_abi overwrites
# NCNN_PC_DIR per ABI, so x86_64 must not inherit the arm64 prefix exported by
# an earlier arm64 build in the same run.
EXTERNAL_NCNN_PC_DIR="${NCNN_PC_DIR:-}"

prepare_ncnn_arm64() {
    # jpdict-core's build.rs expects an install prefix (`lib/libncnn.a` +
    # `include/ncnn`). The Android app vendors exactly that prebuilt fork for
    # arm64; expose it under the layout the shared crate reads.
    local prefix="$CARGO_DIR/target/ncnn-android"
    local vendored="$PROJECT_DIR/app/src/main/cpp/ncnn"
    mkdir -p "$prefix/lib" "$prefix/include"
    ln -sfn "$vendored/lib/arm64-v8a/libncnn.a" "$prefix/lib/libncnn.a"
    ln -sfn "$vendored/include/ncnn" "$prefix/include/ncnn"
    echo "$prefix"
}

prepare_ncnn_x86_64() {
    if [ -n "${EXTERNAL_NCNN_PC_DIR:-}" ]; then
        echo "$EXTERNAL_NCNN_PC_DIR"
        return
    fi
    local prefix="$CARGO_DIR/target/ncnn-android-x86_64"
    if [ -f "$prefix/lib/libncnn.a" ] && [ -d "$prefix/include/ncnn" ]; then
        echo "$prefix"
        return
    fi
    echo "ERROR: x86_64 build needs an x86_64 libncnn.a prefix." >&2
    echo "       Set NCNN_PC_DIR with lib/libncnn.a and include/ncnn (or create" >&2
    echo "       nav_graph_core/target/ncnn-android-x86_64/{lib,include})." >&2
    exit 1
}

build_abi() {
    local abi="$1"          # arm64-v8a | x86_64
    local target="$2"       # aarch64-linux-android | x86_64-linux-android
    local cc_prefix="$3"    # aarch64-linux-android | x86_64-linux-android
    local bindgen="$4"      # true for arm64

    local jnilibs="$PROJECT_DIR/app/src/main/jniLibs/$abi"
    local env_suffix="${target//-/_}"
    export "CC_${env_suffix}=$TOOLCHAIN/bin/${cc_prefix}21-clang"
    export "CXX_${env_suffix}=$TOOLCHAIN/bin/${cc_prefix}21-clang++"
    export "AR_${env_suffix}=$TOOLCHAIN/bin/llvm-ar"
    local cargo_env="$(echo "$target" | tr 'a-z-' 'A-Z_')"
    export "CARGO_TARGET_${cargo_env}_LINKER=$TOOLCHAIN/bin/${cc_prefix}21-clang"

    local ncnn_prefix
    if [ "$abi" = "arm64-v8a" ]; then
        ncnn_prefix="$(prepare_ncnn_arm64)"
    else
        ncnn_prefix="$(prepare_ncnn_x86_64)"
    fi
    export NCNN_PC_DIR="$ncnn_prefix"

    echo "Building nav_graph_core for $target..."
    (cd "$CARGO_DIR" && cargo build --release --target "$target")

    local so="$CARGO_DIR/target/$target/release/libnav_graph_core.so"

    # 3b. Fail fast unless every LOAD segment is 16 KB-aligned (#86/F1).
    local load_count
    load_count=$("$TOOLCHAIN/bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD"' | wc -l)
    if [ "$load_count" -eq 0 ]; then
        echo "ERROR: no LOAD segments found in libnav_graph_core.so" >&2
        exit 1
    fi
    while IFS= read -r align; do
        case "$align" in
            0x*) ;;
            *) echo "ERROR: cannot read a LOAD alignment from llvm-readelf: '$align'" >&2; exit 1 ;;
        esac
        if [ "$((align))" -lt 16384 ]; then
            echo "ERROR: libnav_graph_core.so has a LOAD segment aligned at $align bytes;" >&2
            echo "       16 KB (0x4000) is required for Android 16 KB-page devices (#86/F1)." >&2
            echo "       Check nav_graph_core/.cargo/config.toml's rustflags and that RUSTFLAGS" >&2
            echo "       in the environment is not overriding them." >&2
            exit 1
        fi
    done < <("$TOOLCHAIN/bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }')
    echo "16 KB alignment ($abi): OK ($load_count LOAD segments checked)"

    mkdir -p "$jnilibs"
    cp "$so" "$jnilibs/"
    echo "Copied libnav_graph_core.so to $jnilibs"

    # The native OCR core links the NDK's shared libc++ and OpenMP runtimes.
    local cxx_shared="$TOOLCHAIN/sysroot/usr/lib/$cc_prefix/libc++_shared.so"
    if [ -f "$cxx_shared" ]; then
        cp "$cxx_shared" "$jnilibs/"
        local clang_arch
        case "$abi" in
            arm64-v8a) clang_arch="aarch64" ;;
            x86_64) clang_arch="x86_64" ;;
            *) clang_arch="$abi" ;;
        esac
        local omp_shared
        omp_shared=$(find "$TOOLCHAIN/lib/clang" -path "*/lib/linux/$clang_arch/libomp.so" | head -1)
        if [ -z "$omp_shared" ] || [ ! -f "$omp_shared" ]; then
            echo "ERROR: libomp.so for $abi not found under $TOOLCHAIN/lib/clang" >&2
            exit 1
        fi
        cp "$omp_shared" "$jnilibs/"
        "$TOOLCHAIN/bin/llvm-strip" --strip-unneeded \
            "$jnilibs/libnav_graph_core.so" "$jnilibs/libc++_shared.so" \
            "$jnilibs/libomp.so"
        echo "Copied and stripped libc++_shared.so / libomp.so to $jnilibs"
    else
        echo "ERROR: libc++_shared.so not found at $cxx_shared" >&2
        exit 1
    fi

    if [ "$bindgen" = "true" ]; then
        echo "Generating Kotlin bindings..."
        (cd "$CARGO_DIR" && cargo run --bin uniffi-bindgen generate --library \
            "$so" --language kotlin --out-dir "$JAVA_SRC_DIR" 2>/dev/null) || \
        (cd "$CARGO_DIR" && cargo run --features "uniffi/cli" --bin uniffi-bindgen generate --library \
            "$so" --language kotlin --out-dir "$JAVA_SRC_DIR")
        if command -v python3 >/dev/null 2>&1; then
            python3 "$PROJECT_DIR/tools/patch_uniffi_string_sanitise.py"
        fi
        echo "Done. .so in $jnilibs, bindings in $JAVA_SRC_DIR/uniffi/"
    fi
}

case "${1:-arm64}" in
    arm64)
        build_abi arm64-v8a aarch64-linux-android aarch64-linux-android true
        ;;
    x86_64)
        build_abi x86_64 x86_64-linux-android x86_64-linux-android false
        ;;
    all)
        build_abi arm64-v8a aarch64-linux-android aarch64-linux-android true
        build_abi x86_64 x86_64-linux-android x86_64-linux-android false
        ;;
    *)
        echo "Usage: $0 [arm64|x86_64|all]" >&2
        exit 2
        ;;
esac
