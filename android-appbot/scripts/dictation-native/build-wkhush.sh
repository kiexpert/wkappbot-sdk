#!/usr/bin/env bash
# Builds the existing source-controlled JNI target; emits only the digest on stdout.
# With no arguments: self-test, no NDK needed.
set -euo pipefail
if [[ $# == 0 ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  root="$(cd "$(dirname "$0")/../../.." && pwd)"
  if bash "$0" "$tmp" "$tmp/out" mips >/dev/null 2>&1; then echo 'FAIL: a wrong ABI was accepted'; exit 1; fi
  if bash "$0" "$tmp/no-ndk" "$tmp/out" arm64-v8a >/dev/null 2>&1; then echo 'FAIL: a missing NDK folder was accepted'; exit 1; fi
  [[ ! -e "$tmp/out" ]] || { echo 'FAIL: a refused call made the staging folder'; exit 1; }
  grep -Eq 'add_library\(wk_shorthand_jni [^)]*wk_resonance_jni\.cpp' "$root/experiments/wk-shorthand-cpp/CMakeLists.txt" ||
    { echo 'FAIL: wk_shorthand_jni does not list wk_resonance_jni.cpp'; exit 1; }
  echo 'PASS: wrong ABI and missing NDK refused, the JNI target lists its resonance source'
  exit 0
fi
[[ $# == 3 ]] || { echo 'Usage: build-wkhush.sh NDK STAGING ABI' >&2; exit 2; }
ndk="$(cd "$1" && pwd)"
case "$3" in arm64-v8a|x86_64) ;; *) exit 2;; esac
root="$(cd "$(dirname "$0")/../../.." && pwd)"
mkdir -p "$2/$3"
out="$(cd "$2/$3" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cmake -S "$root/experiments/wk-shorthand-cpp" -B "$tmp" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$3" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release >&2
cmake --build "$tmp" --target wk_shorthand_jni -j 4 >&2
cp "$tmp/libwk_shorthand_jni.so" "$out/"
sha256sum "$out/libwk_shorthand_jni.so" | cut -d' ' -f1
