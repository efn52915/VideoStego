#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
WORK="${RUNNER_TEMP:-/tmp}/videostego-7zip-26.06"
SOURCE_URL="https://github.com/ip7z/7zip/archive/refs/tags/26.06.tar.gz"
SOURCE_ARCHIVE="$WORK/7zip-26.06.tar.gz"
SOURCE_DIR="$WORK/7zip-26.06"

: "${ANDROID_NDK_HOME:=$ANDROID_HOME/ndk/27.2.12479018}"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/aarch64-linux-android29-clang"
CXX="$TOOLCHAIN/aarch64-linux-android29-clang++"

test -x "$CC"
test -x "$CXX"
mkdir -p "$WORK"
curl --fail --location --retry 3 "$SOURCE_URL" --output "$SOURCE_ARCHIVE"
tar -xzf "$SOURCE_ARCHIVE" -C "$WORK"
test -f "$SOURCE_DIR/CPP/7zip/Bundles/Alone2/makefile.gcc"
grep -q 'MY_VER_MAJOR 26' "$SOURCE_DIR/C/7zVersion.h"
grep -q 'MY_VER_MINOR 06' "$SOURCE_DIR/C/7zVersion.h"

# Build the upstream standalone 7zz engine for Android arm64-v8a.
# This is a native executable, deliberately kept separate from JNI integration:
# the next integration change will add the app-owned process/stream adapter.
make --directory="$SOURCE_DIR/CPP/7zip/Bundles/Alone2" \
  --file=makefile.gcc --jobs="${BUILD_JOBS:-2}" \
  CC="$CC" CXX="$CXX" \
  MY_ARCH="-march=armv8-a" \
  CFLAGS_BASE2="-DANDROID -D_FILE_OFFSET_BITS=64" \
  CXXFLAGS_EXTRA="-static-libstdc++" \
  LIB2="-ldl" \
  DISABLE_RAR=1 DISABLE_RAR_COMPRESS=1

BINARY="$SOURCE_DIR/CPP/7zip/Bundles/Alone2/_o/7zz"
test -s "$BINARY"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$BINARY" | grep -q 'AArch64'
DEST="$ROOT/app/src/main/assets/native/arm64-v8a"
mkdir -p "$DEST"
install -m 0755 "$BINARY" "$DEST/7zz"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-size" "$DEST/7zz"
sha256sum "$DEST/7zz"
