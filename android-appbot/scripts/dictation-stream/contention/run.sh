#!/usr/bin/env bash
# Usage: run.sh build WORKDIR      (needs ANDROID_NDK_HOME): x86_64 binary plus pinned engines, models and public wavs.
#        run.sh device WORKDIR     pushes them to the running emulator and prints the numbers, three rounds each way.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../fetch.sh"
if [ $# -ne 2 ]; then pins_ok; echo "self-check ok: usage: run.sh build|device WORKDIR"; exit 0; fi
W="$2"; D=/data/local/tmp/wk-contention
M=https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/84fd200583460a3adb7f68b8dd6a740359a775ff
if [ "$1" = build ]; then
  NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}"
  mkdir -p "$W/push" "$W/whisper" "$W/android"
  fetch "$ANDROID_URL" "$ANDROID_SHA" "$W/android.tar.bz2"
  fetch "$CORE_WHEEL_URL" "$CORE_WHEEL_SHA" "$W/core.whl"
  unzip -qo "$W/core.whl" 'sherpa_onnx/include/*' -d "$W/wheel"
  tar -xjf "$W/android.tar.bz2" -C "$W/android"
  cp "$W"/android/jniLibs/x86_64/lib{onnxruntime,sherpa-onnx-c-api}.so "$W/push/"
  fetch https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$W/source.tgz"
  tar xzf "$W/source.tgz" --strip-components=1 -C "$W/whisper"
  cmake -G Ninja -S "$W/whisper" -B "$W/wb" -DCMAKE_BUILD_TYPE=Release -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=x86_64 -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static -DBUILD_SHARED_LIBS=OFF -DGGML_OPENMP=OFF \
    -DGGML_NATIVE=OFF -DGGML_AVX=ON -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF
  cmake --build "$W/wb" --target whisper
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android26-clang++" -std=c++17 -O2 -static-libstdc++ \
    -I "$W/wheel/sherpa_onnx/include" -I "$W/whisper/include" -I "$W/whisper/ggml/include" "$HERE/contention.cpp" \
    "$W/wb/src/libwhisper.a" "$W/wb/ggml/src/libggml.a" "$W/wb/ggml/src/libggml-cpu.a" "$W/wb/ggml/src/libggml-base.a" \
    -L "$W/push" -lsherpa-onnx-c-api -lonnxruntime -ldl -lm -o "$W/push/contention"
  fetch https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb "$W/push/asr.bin"
  fetch "$M/encoder-epoch-99-avg-1.int8.onnx" 8d0b1aa24fbedd4e3948564ab7facd151b8ce9b0c48fc987c541de2de3af5697 "$W/push/encoder.onnx"
  fetch "$M/decoder-epoch-99-avg-1.int8.onnx" 68ea197936aabd249f38b53a87c775422bca64428ad4427d0e6e8092593e71fb "$W/push/decoder.onnx"
  fetch "$M/joiner-epoch-99-avg-1.int8.onnx" 128b80a66a1f718488af8560f9d15895109b99ff3e573f0a0130e03774ef1ced "$W/push/joiner.onnx"
  fetch "$M/tokens.txt" 016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668 "$W/push/tokens.txt"
  for i in 0 1 2 3; do curl -sSfL --retry 6 --retry-delay 30 --retry-all-errors -o "$W/push/$i.wav" "$M/test_wavs/$i.wav"; done
else
  adb shell "rm -rf $D && mkdir -p $D"
  adb push "$W/push/." "$D/" >/dev/null
  # 2.wav (6.6 s) is last: it is also the sentence whose final keeps decoding.
  adb shell "cd $D && chmod 755 contention && nproc && LD_LIBRARY_PATH=$D ./contention $D $D/asr.bin 3 0.wav 1.wav 3.wav 2.wav" | tee "$W/contention.log"
  grep -q '^with_final:' "$W/contention.log"
fi
