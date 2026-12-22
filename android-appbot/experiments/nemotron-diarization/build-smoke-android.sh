#!/usr/bin/env bash
# No downloads, no install, no ADB; all derived files under caller's fresh build dir.
set -euo pipefail
if [[ $# = 0 || ${1:-} = --help || ${1:-} = -h ]]; then
    echo 'usage: build-smoke-android.sh arm64-v8a|x86_64 PINNED_NEMO_SOURCE PINNED_SENTENCEPIECE_SOURCE FRESH_BUILD_DIR'; exit 0
fi
[[ $# = 4 ]] || { echo 'usage: build-smoke-android.sh arm64-v8a|x86_64 PINNED_NEMO_SOURCE PINNED_SENTENCEPIECE_SOURCE BUILD_DIR' >&2; exit 2; }
abi=$1;root=$(realpath "$2");spm=$(realpath "$3");out=$(realpath -m "$4")
case "$abi" in arm64-v8a) target=aarch64-linux-android;; x86_64) target=x86_64-linux-android;; *) exit 2;; esac
: "${ANDROID_NDK_HOME:?set NDK r27d path}"; ndk=$(realpath "$ANDROID_NDK_HOME")
script_dir=$(cd "$(dirname "$0")" && pwd); host="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
cmake=${CMAKE_BIN:-cmake};ninja=${NINJA_BIN:-ninja};jobs=${JOBS:-4}
[[ "$jobs" =~ ^[1-9][0-9]?$ ]] && (( jobs <= 8 )) || exit 2
[[ -f "$spm/CMakeLists.txt" && -f "$root/src/asr/CMakeLists.txt" && -f "$ndk/build/cmake/android.toolchain.cmake" ]]
[[ $(git -C "$root" rev-parse HEAD) = abb0523d8c9cd47737ebf0f6cbe389e5537ff0f8 ]]
[[ $(git -C "$root/llama.cpp" rev-parse HEAD) = bd4f514db14d87fded667787a7a963bfbaa98e89 ]]
git -C "$root" diff --cached --quiet
[[ $(git -C "$root" diff --name-only) = src/asr/CMakeLists.txt ]]
git -C "$root" apply --reverse --check "$script_dir/android-port.patch"
[[ $(git -C "$root" status --porcelain --untracked-files=all) = " M src/asr/CMakeLists.txt" ]]
[[ -z $(git -C "$root/llama.cpp" status --porcelain --untracked-files=all) ]]
diff <(git -C "$root" diff --abbrev=7 --no-color --no-ext-diff -- src/asr/CMakeLists.txt) "$script_dir/android-port.patch"
[[ -x "$host/bin/${target}29-clang" && -x "$host/bin/llvm-strip" ]]
[[ "$out" != "$root" && "$out" != "$spm" && "$out" != "$ndk" && "$out" != / ]]
# Never write into the source/NDK trees or overwrite a prior build.
for parent in "$root" "$spm" "$ndk"; do
    case "$out/" in "$parent/"*) echo 'build dir must be outside source and NDK trees' >&2; exit 2;; esac
done
[[ ! -e "$out" || ( -d "$out" && -z $(find "$out" -mindepth 1 -maxdepth 1 -print -quit) ) ]] || { echo 'fresh empty build directory required' >&2; exit 2; }
mkdir -p "$out"
common=(-G Ninja -DCMAKE_MAKE_PROGRAM="$ninja" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_shared -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON)
"$cmake" -S "$spm" -B "$out/spm" "${common[@]}" -DSPM_BUILD_TEST=OFF -DSPM_ENABLE_SHARED=OFF -DSPM_ENABLE_TCMALLOC=OFF
"$cmake" --build "$out/spm" --target sentencepiece-static -j "$jobs"
"$cmake" -S "$root" -B "$out/nemo" "${common[@]}" -DNEMO_SPEECH_BUILD_ASR=OFF -DNEMO_SPEECH_BUILD_DIAR=ON -DNEMO_SPEECH_BUILD_TTS=OFF -DNEMO_SPEECH_BUILD_NMT=OFF -DNEMO_SPEECH_BUILD_S2S=OFF -DNEMO_SPEECH_BUILD_SPEECHLM=OFF -DNEMO_SPEECH_BUILD_CLI=OFF -DNEMO_SPEECH_BUILD_MIC_CAPTURE=OFF -DNEMO_SPEECH_BUILD_HTTP=OFF -DNEMO_SPEECH_BUILD_GRPC=OFF -DNEMO_SPEECH_BUILD_TESTS=OFF -DBUILD_TESTING=OFF -DNEMO_SPEECH_BUILD_EXAMPLES=OFF -DGGML_CUDA=OFF -DGGML_VULKAN=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF -DGGML_CPU_KLEIDIAI=OFF -DGGML_LLAMAFILE=OFF -DGGML_AVX=OFF -DGGML_AVX2=OFF -DGGML_F16C=OFF -DGGML_FMA=OFF -DGGML_BMI2=OFF -DGGML_SSE42=OFF -DSENTENCEPIECE_STATIC_LIB="$out/spm/src/libsentencepiece.a" -DSENTENCEPIECE_INCLUDE_DIR="$spm/src"
"$cmake" --build "$out/nemo" --target nemo_speech_asr_c -j "$jobs"
lib="$out/device"; mkdir -p "$lib"
for f in libggml-base.so libggml-cpu.so libggml.so libnemo_speech_asr.so libnemo_speech_asr_c.so; do
    "$host/bin/llvm-strip" --strip-debug -o "$lib/$f" "$out/nemo/bin/$f"
done
cp "$host/sysroot/usr/lib/$target/libc++_shared.so" "$lib/"
"$host/bin/${target}29-clang" -std=c11 -O2 -Wall -Wextra -Werror -Wl,-z,max-page-size=16384 -I "$root/include" "$script_dir/diar-smoke.c" -L "$lib" -Wl,-rpath-link,"$lib" -lnemo_speech_asr_c -lm -o "$lib/diar-smoke"
for p in "$lib/"*.so "$lib/diar-smoke"; do
    "$host/bin/llvm-readelf" -h "$p" | grep -E 'Class:|Machine:'
    "$host/bin/llvm-readelf" -d "$p" | grep -E 'NEEDED|SONAME'
    if "$host/bin/llvm-readelf" -V "$p" | grep 'GLIBC_' >/dev/null; then echo "unexpected glibc version: $p" >&2; exit 1; fi
done
"$host/bin/llvm-readelf" -l "$lib/diar-smoke" | grep linker64
