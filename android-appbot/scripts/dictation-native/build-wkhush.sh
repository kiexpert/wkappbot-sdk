#!/usr/bin/env bash
# Builds the existing source-controlled JNI target; emits only the digest on stdout.
# No arguments: self-test of the argument checks and the JNI source wiring, needs no NDK.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
if [[ $# == 0 ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  rc=0
  bash "$0" "$tmp" "$tmp/out" mips >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a wrong ABI returned $rc, expected 2"; exit 1; }
  rc=0
  bash "$0" "$tmp/no-ndk" "$tmp/out" arm64-v8a >/dev/null 2>&1 || rc=$?
  [[ $rc != 0 ]] || { echo 'FAIL: a missing NDK folder was accepted'; exit 1; }
  rc=0
  bash "$0" "$tmp" "$tmp/out" >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a call without an ABI returned $rc, expected 2"; exit 1; }
  [[ ! -e "$tmp/out" ]] || { echo 'FAIL: a refused call created the staging folder'; exit 1; }
  grep -Eq 'add_library\(wk_shorthand_jni SHARED [^)]*wk_resonance_jni\.cpp' "$root/experiments/wk-shorthand-cpp/CMakeLists.txt" ||
    { echo 'FAIL: wk_shorthand_jni does not list wk_resonance_jni.cpp'; exit 1; }
  echo 'PASS: wrong ABI and missing ABI exit 2, missing NDK folder refused, no staging folder created; wk_shorthand_jni lists wk_resonance_jni.cpp'
  exit 0
fi
[[ $# == 3 ]] || { echo 'Usage: build-wkhush.sh NDK STAGING ABI' >&2; exit 2; }
ndk="$(cd "$1" && pwd)"
case "$3" in arm64-v8a|x86_64) ;; *) exit 2;; esac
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
