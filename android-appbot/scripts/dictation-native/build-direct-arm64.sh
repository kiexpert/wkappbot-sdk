#!/usr/bin/env bash
set -euo pipefail
if (( $# == 0 )); then echo 'Usage: build-direct-arm64.sh ANDROID_NDK OUTPUT_JNI_DIR'; exit 0; fi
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
# Run the model-free host buffer regression before compiling either Android
# variant. Preserve the script's stdout-only digest contract.
"${WK_HOST_CXX:-c++}" -O3 -std=c++17 -Wall -Wextra -Werror \
  "$(dirname "$0")/HostVadScratchProof.cpp" -o "$w/host-vad-scratch-proof" >&2
"$w/host-vad-scratch-proof" >&2
# v1.9.6 resolves to 96ec4d9823e9d0211944172da35f9f29134af990. Verify archive before extraction.
curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error --max-time 120   https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o "$w/source.tgz"
printf '%s  %s\n' 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$w/source.tgz" | sha256sum --check --status
mkdir "$w/source"
tar xzf "$w/source.tgz" --strip-components=1 -C "$w/source"
cmp "$w/source/LICENSE" "$src/../../../offlineDictation/assets/dictation-notices/whisper.cpp-LICENSE"
# Two builds of the same sources: baseline arm64, and armv8.2 dot-product + fp16 (loaded only when every core has them).
mkdir -p "$w/stage/arm64-v8a"
for kind in baseline dotprod; do
extra=(); name=libwk_dictation_whisper.so
if [[ $kind == dotprod ]]; then extra=(-D GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16); name=libwk_dictation_whisper_dotprod.so; fi
"$cmake_bin" -G Ninja -S "$src" -B "$w/build-$kind" -D "CMAKE_MAKE_PROGRAM=$(command -v "$ninja_bin")"   -D "CMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" -D "WK_WHISPER_SOURCE=$w/source"   -D CMAKE_BUILD_TYPE=Release "${extra[@]}" -D ANDROID_PLATFORM=android-26 -D ANDROID_ABI=arm64-v8a -D ANDROID_STL=c++_static >&2
"$cmake_bin" --build "$w/build-$kind" --parallel "${WK_BUILD_JOBS:-3}" --target wk_dictation_whisper >&2
lib="$w/build-$kind/libwk_dictation_whisper.so"
header="$(LC_ALL=C readelf -h "$lib")"; grep -q 'Machine:.*AArch64' <<< "$header"
LC_ALL=C readelf -lW "$lib" | awk '$1=="LOAD" { n++; if ($NF != "0x4000") bad=1 } END { exit(n<1 || bad) }'
symbols="$(LC_ALL=C readelf --dyn-syms --wide "$lib")"
for sym in open decode decodeLivePrefix decodeWithLexicalProbabilities passCounts cancel close openVad probability resetVad closeVad; do
  grep -Eq "GLOBAL.*DEFAULT[[:space:]]+[0-9]+[[:space:]]+Java_kr_kivilab_appbot_ui_WhisperPcmBridge_${sym}$" <<< "$symbols"
done
install -m 644 "$lib" "$w/stage/arm64-v8a/$name"
done
mv -T --no-clobber "$w/stage" "$out"; [[ ! -e "$w/stage" ]]
# One line: baseline digest, then dot-product digest.
echo "$(sha256sum "$out/arm64-v8a/libwk_dictation_whisper.so" | cut -d ' ' -f1) $(sha256sum "$out/arm64-v8a/libwk_dictation_whisper_dotprod.so" | cut -d ' ' -f1)"
