#!/usr/bin/env bash
# Builds the negs engine (spektrafilm-native) for arm64 Android on Linux or macOS and copies it
# into app/src/main/jniLibs/arm64-v8a/libnegs.so.
#
# Requirements:
#   - Rust toolchain (1.89+) with the aarch64-linux-android target (`rustup target add aarch64-linux-android`)
#   - Android NDK via ANDROID_NDK_HOME / ANDROID_NDK_ROOT / ANDROID_HOME / ANDROID_SDK_ROOT / local.properties
#
# Usage: tools/build/build_engine.sh [android|android-dev|release]
set -euo pipefail

PROFILE="${1:-android}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
API=29
TARGET="aarch64-linux-android"

find_ndk() {
  for var in ANDROID_NDK_HOME ANDROID_NDK_ROOT; do
    if [[ -n "${!var:-}" && -d "${!var}/toolchains/llvm" ]]; then
      printf '%s\n' "${!var}"
      return 0
    fi
  done

  local sdk=""
  for var in ANDROID_HOME ANDROID_SDK_ROOT; do
    if [[ -n "${!var:-}" && -d "${!var}" ]]; then
      sdk="${!var}"
      break
    fi
  done

  if [[ -z "$sdk" && -f "$ROOT/local.properties" ]]; then
    sdk="$(grep '^sdk\.dir=' "$ROOT/local.properties" | head -n 1 | cut -d= -f2- | sed 's/\\:/:/g; s/\\\\/\//g' | tr -d '\r')"
  fi

  if [[ -n "$sdk" && -d "$sdk/ndk" ]]; then
    local latest
    latest="$(ls -1 "$sdk/ndk" | sort -V | tail -n 1)"
    if [[ -n "$latest" && -d "$sdk/ndk/$latest/toolchains/llvm" ]]; then
      printf '%s\n' "$sdk/ndk/$latest"
      return 0
    fi
  fi

  echo "Error: Android NDK not found. Set ANDROID_NDK_HOME or install an NDK via Android SDK Manager." >&2
  exit 1
}

NDK="$(find_ndk)"
case "$(uname -s)" in
  Linux*)  HOST_TAG="linux-x86_64" ;;
  Darwin*)
    if [[ -d "$NDK/toolchains/llvm/prebuilt/darwin-arm64" ]]; then
      HOST_TAG="darwin-arm64"
    else
      HOST_TAG="darwin-x86_64"
    fi
    ;;
  *)
    echo "Error: Unsupported host OS '$(uname -s)'. Use tools/build/build_engine.ps1 on Windows." >&2
    exit 1
    ;;
esac

BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CLANG="$BIN/clang"
if [[ ! -x "$CLANG" ]]; then
  echo "Error: NDK clang not found at $CLANG" >&2
  exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=--target=${TARGET}${API} -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
export CC_aarch64_linux_android="$BIN/${TARGET}${API}-clang"
export CXX_aarch64_linux_android="$BIN/${TARGET}${API}-clang++"
export AR_aarch64_linux_android="$BIN/llvm-ar"

CARGO="${CARGO:-cargo}"
if ! command -v "$CARGO" >/dev/null 2>&1 && [[ -x "$HOME/.cargo/bin/cargo" ]]; then
  CARGO="$HOME/.cargo/bin/cargo"
fi

MANIFEST="$ROOT/third_party/negs/Cargo.toml"
"$CARGO" build --manifest-path "$MANIFEST" -p spektrafilm-native --target "$TARGET" --profile "$PROFILE"

DIR="$PROFILE"
if [[ "$PROFILE" == "dev" ]]; then
  DIR="debug"
fi

BUILT="$ROOT/third_party/negs/target/$TARGET/$DIR/spektrafilm-native"
OUT_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT_DIR"
cp -f "$BUILT" "$OUT_DIR/libnegs.so"

SIZE_MB="$(awk "BEGIN { printf \"%.1f\", $(wc -c < "$OUT_DIR/libnegs.so") / 1048576 }")"
echo "engine -> app/src/main/jniLibs/arm64-v8a/libnegs.so (${SIZE_MB} MB)"
