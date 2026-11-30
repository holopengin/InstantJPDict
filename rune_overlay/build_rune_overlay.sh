#!/usr/bin/env bash
set -euo pipefail
# Build the Rune overlay cdylib for Android aarch64 and copy it into jniLibs.
#
# The stripped .so is committed (like libnav_graph_core.so); this script is how
# it is reproduced. The normal Gradle build does not run this, so a checkout
# without a Rust toolchain still assembles. Run it after changing lib.rs or the
# Rune pin, and commit the resulting app/src/main/jniLibs/arm64-v8a/librune_overlay.so.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
JNILIBS_DIR="$PROJECT_DIR/app/src/main/jniLibs/arm64-v8a"
SO="$SCRIPT_DIR/target/aarch64-linux-android/release/librune_overlay.so"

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

export PATH="$TOOLCHAIN/bin:$PATH"
export CC_aarch64_linux_android=aarch64-linux-android21-clang
export CXX_aarch64_linux_android=aarch64-linux-android21-clang++
export AR_aarch64_linux_android=llvm-ar
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/bin/aarch64-linux-android21-clang"

cd "$SCRIPT_DIR"
cargo build --release --target aarch64-linux-android

# 16 KB page alignment: same requirement as libnav_graph_core.so (#86/F1).
while IFS= read -r align; do
    case "$align" in
        0x*) ;;
        *) echo "ERROR: cannot read a LOAD alignment from llvm-readelf" >&2; exit 1 ;;
    esac
    if [ "$((align))" -lt 16384 ]; then
        echo "ERROR: librune_overlay.so has a LOAD segment at $align bytes; 0x4000 is required." >&2
        exit 1
    fi
done < <("$TOOLCHAIN/bin/llvm-readelf" -lW "$SO" | awk '$1 == "LOAD" { print $NF }')

mkdir -p "$JNILIBS_DIR"
cp "$SO" "$JNILIBS_DIR/librune_overlay.so"
"$TOOLCHAIN/bin/llvm-strip" --strip-unneeded "$JNILIBS_DIR/librune_overlay.so"
ls -lh "$JNILIBS_DIR/librune_overlay.so"
echo "Copied and stripped librune_overlay.so to $JNILIBS_DIR"
