#!/usr/bin/env bash
# Usage: prepare.sh OUTDIR ABI...   (arm64-v8a, x86_64). Writes OUTDIR/<abi>/ with the two pinned engine libraries and our bridge.
# Needs ANDROID_NDK_HOME (or ANDROID_NDK_LATEST_HOME). Pass OUTDIR to Gradle as -PwkDictationStreamLibDir=OUTDIR.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/fetch.sh"
if [ $# -eq 0 ]; then pins_ok; echo "self-check ok: usage: prepare.sh OUTDIR ABI..."; exit 0; fi
OUT="$1"; shift
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:?set ANDROID_NDK_HOME}}"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
fetch "$ANDROID_URL" "$ANDROID_SHA" "$WORK/android.tar.bz2"
fetch "$CORE_WHEEL_URL" "$CORE_WHEEL_SHA" "$WORK/core.whl"
unzip -q "$WORK/core.whl" 'sherpa_onnx/include/*' -d "$WORK/wheel"
mkdir -p "$WORK/android"; tar -xjf "$WORK/android.tar.bz2" -C "$WORK/android"
for abi in "$@"; do
  case "$abi" in
    arm64-v8a) triple=aarch64-linux-android26 ;;
    x86_64) triple=x86_64-linux-android26 ;;
    *) echo "unknown ABI $abi" >&2; exit 1 ;;
  esac
  mkdir -p "$OUT/$abi"
  cp "$WORK/android/jniLibs/$abi/libonnxruntime.so" "$WORK/android/jniLibs/$abi/libsherpa-onnx-c-api.so" "$OUT/$abi/"
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/$triple-clang++" -std=c++17 -shared -fPIC -O2 -static-libstdc++ \
    -Wl,-z,max-page-size=16384 -I "$WORK/wheel/sherpa_onnx/include" "$HERE"/../../app/src/main/cpp/dictation-stream/{bridge,speaker,window}.cpp \
    -L "$OUT/$abi" -lsherpa-onnx-c-api -o "$OUT/$abi/libwk_dictation_stream.so"
done
ls -l "$OUT"/*/
