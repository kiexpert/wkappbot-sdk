#!/usr/bin/env bash
set -euo pipefail
if (( $# != 2 )); then echo 'Usage: build-direct-arm64.sh ANDROID_NDK OUTPUT_JNI_DIR' >&2; exit 2; fi
ndk="$(realpath "$1")"; out="$(realpath -m "$2")"
[[ -f "$ndk/build/cmake/android.toolchain.cmake" && ! -e "$out" ]]
grep -Eq '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ndk/source.properties"
cmake_bin="${WK_CMAKE:-cmake}"; ninja_bin="${WK_NINJA:-ninja}"
[[ "$("$cmake_bin" --version | sed -n '1p')" == 'cmake version 3.31.6' ]]
ninja_version="$("$ninja_bin" --version)"
[[ "$ninja_version" == '1.11.1' || "$ninja_version" == '1.11.1.git.kitware.jobserver-1' ]]
src="$(cd "$(dirname "$0")/../../app/src/main/cpp/dictation" && pwd)"
parent="$(dirname "$out")"; mkdir -p "$parent"
w="$(mktemp -d "$parent/.dictation-build.XXXXXX")"
trap 'rm -rf -- "$w"' EXIT
# v1.9.6 resolves to 96ec4d9823e9d0211944172da35f9f29134af990. Verify archive before extraction.
curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error --max-time 120   https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o "$w/source.tgz"
printf '%s  %s\n' 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$w/source.tgz" | sha256sum --check --status
mkdir "$w/source"
tar xzf "$w/source.tgz" --strip-components=1 -C "$w/source"
cmp "$w/source/LICENSE" "$src/../../../offlineDictation/assets/dictation-notices/whisper.cpp-LICENSE"
"$cmake_bin" -G Ninja -S "$src" -B "$w/build" -D "CMAKE_MAKE_PROGRAM=$(command -v "$ninja_bin")"   -D "CMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" -D "WK_WHISPER_SOURCE=$w/source"   -D CMAKE_BUILD_TYPE=Release -D ANDROID_PLATFORM=android-26 -D ANDROID_ABI=arm64-v8a -D ANDROID_STL=c++_static >&2
"$cmake_bin" --build "$w/build" --parallel "${WK_BUILD_JOBS:-3}" --target wk_dictation_whisper >&2
lib="$w/build/libwk_dictation_whisper.so"
header="$(LC_ALL=C readelf -h "$lib")"; grep -q 'Machine:.*AArch64' <<< "$header"
LC_ALL=C readelf -lW "$lib" | awk '$1=="LOAD" { n++; if ($NF != "0x4000") bad=1 } END { exit(n<1 || bad) }'
symbols="$(LC_ALL=C readelf --dyn-syms --wide "$lib")"
for sym in open decode cancel close openVad probability resetVad closeVad; do
  grep -Eq "GLOBAL.*DEFAULT[[:space:]]+[0-9]+[[:space:]]+Java_kr_kivilab_appbot_ui_WhisperPcmBridge_${sym}$" <<< "$symbols"
done
mkdir -p "$w/stage/arm64-v8a"
install -m 644 "$lib" "$w/stage/arm64-v8a/libwk_dictation_whisper.so"
mv -T --no-clobber "$w/stage" "$out"; [[ ! -e "$w/stage" ]]
sha256sum "$out/arm64-v8a/libwk_dictation_whisper.so" | cut -d ' ' -f1
