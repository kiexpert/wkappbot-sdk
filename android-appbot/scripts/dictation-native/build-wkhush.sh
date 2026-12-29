#!/usr/bin/env bash
# Builds the existing source-controlled JNI target; emits only the digest on stdout.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
# The generic script self-test invokes scripts without arguments on hosts
# without an Android NDK. Check the source/build contract, not native execution.
if [[ $# == 0 ]]; then
  src="$root/experiments/wk-shorthand-cpp"
  bash -n "$0"
  target="$(grep -E '^[[:space:]]*add_library\(wk_shorthand_jni[[:space:]]+SHARED[[:space:]]' "$src/CMakeLists.txt")"
  for file in wk_shorthand_jni.cpp wk_resonance_jni.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp; do
    [[ " ${target%)} " == *" $file "* ]] || { echo "Unlinked JNI build source: $file" >&2; exit 1; }
    [[ -s "$src/$file" ]] || { echo "Missing JNI build source: $file" >&2; exit 1; }
  done
  echo 'WkHush JNI source contract PASS (native build requires NDK STAGING ABI)'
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
