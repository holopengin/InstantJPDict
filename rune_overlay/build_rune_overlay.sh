#!/usr/bin/env bash
set -euo pipefail
# Build the Rune overlay cdylib for Android and copy the stripped .so into jniLibs.
#
# Usage: build_rune_overlay.sh [arm64|x86_64|all]   (default: arm64)
#
# The stripped libraries are committed (like libnav_graph_core.so); this script
# is how they are reproduced. The normal Gradle build does not run this, so a
# checkout without a Rust toolchain still assembles. Run it after changing
# lib.rs, its dependencies or the Rune pin, and commit the resulting
# app/src/main/jniLibs/<abi>/librune_overlay.so.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

PINNED_NDK="28.2.13676358"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    sdk_roots=()
    if [ -n "${ANDROID_HOME:-}" ]; then sdk_roots+=("$ANDROID_HOME"); fi
    if [ -n "${ANDROID_SDK_ROOT:-}" ]; then sdk_roots+=("$ANDROID_SDK_ROOT"); fi
    if [ -f "$PROJECT_DIR/local.properties" ]; then
        sdk_dir=$(sed -n 's/^sdk\.dir=//p' "$PROJECT_DIR/local.properties" | head -1)
        if [ -n "$sdk_dir" ]; then sdk_roots+=("$sdk_dir"); fi
    fi
    sdk_roots+=("$HOME/android-sdk" "$HOME/Android/Sdk")
    for root in "${sdk_roots[@]}"; do
        if [ -d "$root/ndk/$PINNED_NDK" ]; then
            ANDROID_NDK_HOME="$root/ndk/$PINNED_NDK"
            break
        fi
    done
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
    echo "ERROR: Android NDK $PINNED_NDK not found (set ANDROID_NDK_HOME)." >&2
    exit 1
fi
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"

build_abi() {
    local abi="$1"
    local target="$2"
    local cc_prefix="$3"
    local jnilibs="$PROJECT_DIR/app/src/main/jniLibs/$abi"
    local so="$SCRIPT_DIR/target/$target/release/librune_overlay.so"

    export PATH="$TOOLCHAIN/bin:$PATH"
    export "CC_${target//-/_}=${cc_prefix}21-clang"
    export "CXX_${target//-/_}=${cc_prefix}21-clang++"
    export "AR_${target//-/_}=llvm-ar"
    export "CARGO_TARGET_$(echo "$target" | tr 'a-z-' 'A-Z_')_LINKER=$TOOLCHAIN/bin/${cc_prefix}21-clang"

    (cd "$SCRIPT_DIR" && cargo build --release --target "$target")

    # 16 KB page alignment: same requirement as libnav_graph_core.so (#86/F1).
    while IFS= read -r align; do
        case "$align" in
            0x*) ;;
            *) echo "ERROR: cannot read a LOAD alignment from llvm-readelf" >&2; exit 1 ;;
        esac
        if [ "$((align))" -lt 16384 ]; then
            echo "ERROR: librune_overlay.so ($abi) has a LOAD segment at $align bytes; 0x4000 is required." >&2
            exit 1
        fi
    done < <("$TOOLCHAIN/bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }')

    mkdir -p "$jnilibs"
    cp "$so" "$jnilibs/librune_overlay.so"
    "$TOOLCHAIN/bin/llvm-strip" --strip-unneeded "$jnilibs/librune_overlay.so"
    ls -lh "$jnilibs/librune_overlay.so"
    echo "Copied and stripped librune_overlay.so ($abi) to $jnilibs"
}

case "${1:-arm64}" in
    arm64)
        build_abi arm64-v8a aarch64-linux-android aarch64-linux-android
        ;;
    x86_64)
        build_abi x86_64 x86_64-linux-android x86_64-linux-android
        ;;
    all)
        build_abi arm64-v8a aarch64-linux-android aarch64-linux-android
        build_abi x86_64 x86_64-linux-android x86_64-linux-android
        ;;
    *)
        echo "Usage: $0 [arm64|x86_64|all]" >&2
        exit 2
        ;;
esac
