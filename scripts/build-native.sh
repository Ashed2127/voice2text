#!/usr/bin/env bash
# Builds the pinned TinyASR commit as a Rust staticlib for Android ABIs.
#
# Requirements: git, cargo (stable), rustup Android targets, Android NDK.
# Env:
#   ANDROID_NDK_HOME / ANDROID_NDK_ROOT : NDK location (else newest under $ANDROID_HOME/ndk or ~/Android/Sdk/ndk)
#   ANDROID_HOME / ANDROID_SDK_ROOT     : SDK location (default ~/Android/Sdk)
#   ABIS                                 : space-separated Gradle ABI names (default: arm64-v8a)
#   TINYASR_DIR                          : override native/tinyasr location
#   MIN_API                              : Android API level for the linker (default: 23)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
UPSTREAM_REPOSITORY="https://github.com/dkaraush/tinyasr"
TINYASR_COMMIT="c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
TINYASR_DIR="${TINYASR_DIR:-$ROOT/native/tinyasr}"
MIN_API="${MIN_API:-23}"
ABIS="${ABIS:-arm64-v8a}"

need() { command -v "$1" >/dev/null 2>&1 || { echo "error: '$1' is required" >&2; exit 1; }; }
need git; need cargo; need rustc

# ---- locate NDK ----
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ]; then
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
    if [ -d "$SDK/ndk" ]; then
        NDK="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1)"
        NDK="${NDK%/}"
    fi
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
    echo "error: Android NDK not found. Set ANDROID_NDK_HOME or install an NDK under \$ANDROID_HOME/ndk" >&2
    exit 1
fi
echo "NDK: $NDK"

# ---- fetch pinned TinyASR (sparse: only what the build needs) ----
if [ ! -d "$TINYASR_DIR/.git" ]; then
    echo "== fetching TinyASR @ $TINYASR_COMMIT (sparse)"
    mkdir -p "$(dirname "$TINYASR_DIR")"
    TMP_CLONE="$(mktemp -d)/tinyasr"
    git clone --quiet --filter=blob:none --no-checkout "$UPSTREAM_REPOSITORY" "$TMP_CLONE"
    if [ -d "$TINYASR_DIR" ]; then
        # Directory already exists (e.g. a restored cargo target/ cache) but has
        # no .git — graft the clone's git dir into it instead of failing.
        mv "$TMP_CLONE/.git" "$TINYASR_DIR/.git"
        rm -rf "$TMP_CLONE"
    else
        mv "$TMP_CLONE" "$TINYASR_DIR"
    fi
fi
cd "$TINYASR_DIR"
# ensure the sparse checkout covers the crate + headers (idempotent)
git sparse-checkout init --no-cone 2>/dev/null || true
git sparse-checkout set '/Cargo.toml' '/LICENSE' '/README.md' '/src/**' '/include/**'
git fetch --quiet origin "$TINYASR_COMMIT" 2>/dev/null || git fetch --quiet origin
git checkout --quiet "$TINYASR_COMMIT"
HEAD="$(git rev-parse HEAD)"
if [ "$HEAD" != "$TINYASR_COMMIT" ]; then
    echo "error: TinyASR HEAD $HEAD != pinned $TINYASR_COMMIT" >&2
    exit 1
fi
echo "TinyASR: $HEAD"

# ---- build ----
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -d "$LLVM_BIN" ]; then
    # macOS hosts use darwin-x86_64 / darwin-arm64
    for host in darwin-x86_64 darwin-arm64 linux-x86_64; do
        [ -d "$NDK/toolchains/llvm/prebuilt/$host/bin" ] && LLVM_BIN="$NDK/toolchains/llvm/prebuilt/$host/bin" && break
    done
fi
if [ ! -d "$LLVM_BIN" ]; then
    echo "error: NDK LLVM toolchain bin dir not found under $NDK" >&2
    exit 1
fi

rust_target_for() {
    case "$1" in
        arm64-v8a)   echo aarch64-linux-android ;;
        armeabi-v7a) echo armv7-linux-androideabi ;;
        x86)         echo i686-linux-android ;;
        x86_64)      echo x86_64-linux-android ;;
        *) echo "" ;;
    esac
}
clang_for() { # rust triple -> NDK clang name prefix
    case "$1" in
        aarch64-linux-android)   echo aarch64-linux-android ;;
        armv7-linux-androideabi) echo armv7a-linux-androideabi ;;
        i686-linux-android)      echo i686-linux-android ;;
        x86_64-linux-android)    echo x86_64-linux-android ;;
    esac
}

for abi in $ABIS; do
    target="$(rust_target_for "$abi")"
    if [ -z "$target" ]; then
        echo "error: unsupported ABI '$abi'" >&2
        exit 1
    fi
    prefix="$(clang_for "$target")"
    # NDK provides <prefix><api>-clang for every supported API level.
    linker="$LLVM_BIN/${prefix}${MIN_API}-clang"
    if [ ! -x "$linker" ]; then
        # fall back to the unversioned clang wrapper name used by newer NDKs
        linker="$LLVM_BIN/${prefix}-clang"
    fi
    if [ ! -x "$linker" ]; then
        echo "error: linker not found: $linker" >&2
        exit 1
    fi
    echo "== building $abi ($target) with $linker"
    rustup target list --installed | grep -qx "$target" || {
        echo "   installing rust target $target"
        rustup target add "$target"
    }
    linker_env="CARGO_TARGET_$(echo "$target" | tr 'a-z-' 'A-Z_')_LINKER"
    (cd "$TINYASR_DIR" && \
        env "$linker_env=$linker" \
        cargo build --release --features c-api --target "$target")
done

echo "== done. Static libs:"
find "$TINYASR_DIR/target" -name 'libtinyasr.a' -path '*release*' | sort
