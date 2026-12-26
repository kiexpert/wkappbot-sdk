#!/usr/bin/env bash
# Usage: build-whisper-x86_64.sh OUTDIR (no argument: offline self-check). Emulator proof only: the offline Whisper bridge for
# x86_64 from the same pinned whisper.cpp v1.9.6 sources as dictation-native/build-direct-arm64.sh. Writes OUTDIR/x86_64/.
# Needs ANDROID_NDK_HOME (or ANDROID_NDK_LATEST_HOME), cmake and ninja. The result needs AVX2 and FMA in the guest CPU.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SHA=7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445
if [ $# -eq 0 ]; then [[ "$SHA" =~ ^[a-f0-9]{64}$ ]]; echo "self-check ok: usage: build-whisper-x86_64.sh OUTDIR"; exit 0; fi
OUT="$1"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:?set ANDROID_NDK_HOME}}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
curl --proto '=https' --proto-redir '=https' -sSfL --retry 4 -m 300 https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o "$W/source.tgz"
echo "$SHA  $W/source.tgz" | sha256sum -c - >/dev/null
mkdir "$W/source"; tar xzf "$W/source.tgz" --strip-components=1 -C "$W/source"
cmake -G Ninja -S "$HERE/../../../app/src/main/cpp/dictation" -B "$W/build" -D "CMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake" \
  -D "WK_WHISPER_SOURCE=$W/source" -D CMAKE_BUILD_TYPE=Release -D ANDROID_PLATFORM=android-26 -D ANDROID_ABI=x86_64 -D ANDROID_STL=c++_static \
  -D GGML_SSE42=ON -D GGML_AVX=ON -D GGML_AVX2=ON -D GGML_FMA=ON -D GGML_F16C=ON
cmake --build "$W/build" --parallel "$(nproc)" --target wk_dictation_whisper
mkdir -p "$OUT/x86_64"
cp "$W/build/libwk_dictation_whisper.so" "$OUT/x86_64/"
ls -l "$OUT/x86_64"
