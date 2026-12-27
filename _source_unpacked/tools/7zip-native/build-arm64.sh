#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="${RUNNER_TEMP:-/tmp}/videostego-7zip-26.06-jni"
SOURCE_URL="https://github.com/ip7z/7zip/archive/refs/tags/26.06.tar.gz"
SOURCE_ARCHIVE="$WORK/7zip-26.06.tar.gz"
SOURCE_DIR="$WORK/7zip-26.06"

: "${ANDROID_NDK_HOME:=$ANDROID_HOME/ndk/27.2.12479018}"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
SYSROOT="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
CC="$TOOLCHAIN/aarch64-linux-android29-clang"
CXX="$TOOLCHAIN/aarch64-linux-android29-clang++"
JNI_INCLUDE="$SYSROOT/usr/include"

test -x "$CC"
test -x "$CXX"
test -f "$JNI_INCLUDE/jni.h"
mkdir -p "$WORK"
curl --fail --location --retry 3 "$SOURCE_URL" --output "$SOURCE_ARCHIVE"
tar -xzf "$SOURCE_ARCHIVE" -C "$WORK"
test -f "$SOURCE_DIR/CPP/7zip/Bundles/Alone2/makefile.gcc"
grep -q 'MY_VER_MAJOR 26' "$SOURCE_DIR/C/7zVersion.h"
grep -q 'MY_VER_MINOR 6' "$SOURCE_DIR/C/7zVersion.h"

# Build the upstream console engine as a shared object and call its entry point
# from JNI. Android 10+ forbids execve() of binaries copied into writable app data.
BUNDLE="$SOURCE_DIR/CPP/7zip/Bundles/Alone2"
cp "$ROOT/tools/7zip-native/NativeBridge.cpp" "$BUNDLE/NativeBridge.cpp"
python3 - "$BUNDLE/makefile.gcc" <<'PY'
import pathlib, sys
path = pathlib.Path(sys.argv[1])
text = path.read_text()
marker = "include ../../7zip_gcc.mak"
if text.count(marker) != 1:
    raise SystemExit("expected one 7zip_gcc.mak include")
text = text.replace(marker, "OBJS += $O/NativeBridge.o\nOBJS := $(filter-out $O/MainAr.o,$(OBJS))\n\n" + marker)
text += "\n$O/NativeBridge.o: NativeBridge.cpp\n\t$(CXX) $(CXXFLAGS) $<\n"
path.write_text(text)
PY

make --directory="$BUNDLE" --file=makefile.gcc \
  --jobs="${BUILD_JOBS:-2}" \
  O=_o_jni PROG=libvideostego_7zip DEF_FILE=android-jni.def \
  CC="$CC" CXX="$CXX" \
  MY_ARCH="-march=armv8-a" \
  CFLAGS_BASE2="-DANDROID -D_FILE_OFFSET_BITS=64" \
  CXXFLAGS_BASE2="-DANDROID -D_FILE_OFFSET_BITS=64" \
  CXXFLAGS_EXTRA="-I$JNI_INCLUDE" \
  LIB2="-ldl" \
  DISABLE_RAR=1 DISABLE_RAR_COMPRESS=1

LIBRARY="$BUNDLE/_o_jni/libvideostego_7zip.so"
test -s "$LIBRARY"
ELF_HEADER="$("$TOOLCHAIN/llvm-readelf" -h "$LIBRARY")"
printf '%s\n' "$ELF_HEADER" | grep -q 'AArch64'
printf '%s\n' "$ELF_HEADER" | grep -q 'DYN'
DEST="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST"
DYNAMIC_INFO="$("$TOOLCHAIN/llvm-readelf" -d "$LIBRARY")"
printf '%s\n' "$DYNAMIC_INFO"
if [[ "$DYNAMIC_INFO" == *"libc++_shared.so"* ]]; then
  CXX_SHARED=""
  while IFS= read -r candidate; do
    case "$candidate" in
      *aarch64-linux-android*) CXX_SHARED="$candidate"; break ;;
    esac
  done < <(find "$ANDROID_NDK_HOME" -type f -name libc++_shared.so -print)
  test -n "$CXX_SHARED"
  test -s "$CXX_SHARED"
  install -m 0644 "$CXX_SHARED" "$DEST/libc++_shared.so"
fi
DYNAMIC_SYMBOLS="$("$TOOLCHAIN/llvm-readelf" --dyn-syms "$LIBRARY")"
if [[ "$DYNAMIC_SYMBOLS" != *"Java_com_example_videostego_archive_NativeSevenZipBridge_nativeRun"* ]]; then
  echo "JNI nativeRun symbol missing from shared library" >&2
  exit 1
fi
install -m 0644 "$LIBRARY" "$DEST/libvideostego_7zip.so"
"$TOOLCHAIN/llvm-size" "$DEST/libvideostego_7zip.so"
sha256sum "$DEST/libvideostego_7zip.so" "$DEST/libc++_shared.so" 2>/dev/null || sha256sum "$DEST/libvideostego_7zip.so"
