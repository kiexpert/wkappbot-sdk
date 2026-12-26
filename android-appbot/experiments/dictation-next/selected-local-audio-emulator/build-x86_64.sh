#!/usr/bin/env bash
# Disposable emulator-only native library. Same pinned source, no release build.
set -euo pipefail
ndk="$(realpath "${1:?Pass Android NDK 30.0.16248370}")"
tarball="$(realpath "${2:?Pass local pinned whisper.cpp v1.9.6 tarball}")"
out="$(realpath -m "${3:?Pass new x86_64 JNI staging directory}")"
[[ ! -e "$out" && -f "$ndk/build/cmake/android.toolchain.cmake" ]]
grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ndk/source.properties"
echo "7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445  $tarball" | sha256sum --check --status
cmake_bin="${WK_CMAKE:-cmake}"; ninja_bin="${WK_NINJA:-ninja}"
[[ "$("$cmake_bin" --version | head -1)" == 'cmake version 3.31.6' ]]
version="$("$ninja_bin" --version)"
[[ "$version" == '1.11.1' || "$version" == '1.11.1.git.kitware.jobserver-1' ]]
src="$(cd "$(dirname "$0")/../../../app/src/main/cpp/dictation" && pwd)"
w="$(mktemp -d)"; trap 'rm -rf "$w"' EXIT
mkdir "$w/source"
tar xzf "$tarball" --strip-components=1 -C "$w/source"
cmp "$w/source/LICENSE" "$src/../../../offlineDictation/assets/dictation-notices/whisper.cpp-LICENSE"
"$cmake_bin" -G Ninja -S "$src" -B "$w/build" -D "CMAKE_MAKE_PROGRAM=$(command -v "$ninja_bin")" \
  -D "CMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" -D "WK_WHISPER_SOURCE=$w/source" \
  -D CMAKE_BUILD_TYPE=Release -D ANDROID_PLATFORM=android-26 -D ANDROID_ABI=x86_64 -D ANDROID_STL=c++_static \
  -D GGML_AVX=OFF -D GGML_AVX2=OFF -D GGML_AVX512=OFF -D GGML_FMA=OFF -D GGML_F16C=OFF -D GGML_BMI2=OFF >&2
"$cmake_bin" --build "$w/build" --parallel "${WK_BUILD_JOBS:-3}" --target wk_dictation_whisper >&2
lib="$w/build/libwk_dictation_whisper.so"
LC_ALL=C readelf -h "$lib" | grep -q 'Machine:.*X86-64'
symbols="$(LC_ALL=C readelf --dyn-syms --wide "$lib")"
for sym in open decode cancel close; do
  grep -Eq "GLOBAL.*DEFAULT[[:space:]]+[0-9]+[[:space:]]+Java_kr_kivilab_appbot_ui_WhisperPcmBridge_${sym}$" <<<"$symbols"
done
mkdir -p "$out/x86_64"
install -m644 "$lib" "$out/x86_64/libwk_dictation_whisper.so"
sha256sum "$out/x86_64/libwk_dictation_whisper.so" | cut -d' ' -f1
