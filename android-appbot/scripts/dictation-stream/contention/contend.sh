#!/usr/bin/env bash
# Usage: contend.sh WORKDIR   final decode time beside busy threads, by thread count, priority and barrier. "yield" gives the core
# away after a short spin at the engine's barrier. Public wav; the log holds numbers only.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../fetch.sh"
if [ $# -ne 1 ]; then pins_ok; echo "self-check ok: usage: contend.sh WORKDIR"; exit 0; fi
W="$1"
mkdir -p "$W"
fetch https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$W/source.tgz"
fetch https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb "$W/asr.bin"
curl -sSfL --retry 6 --retry-delay 30 --retry-all-errors -o "$W/0.wav" https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/84fd200583460a3adb7f68b8dd6a740359a775ff/test_wavs/0.wav
for b in spin yield; do
  mkdir -p "$W/$b"
  tar xzf "$W/source.tgz" --strip-components=1 -C "$W/$b"
  if [ "$b" = yield ]; then
    C="$W/$b/ggml/src/ggml-cpu/ggml-cpu.c"
    sed -i 's|^    while (atomic_load_explicit(&tp->n_barrier_passed, memory_order_relaxed) == n_passed) {|    int spins = 0;\n&\n        if (++spins > 2000) { sched_yield(); continue; }|' "$C"
    grep -c "sched_yield(); continue;" "$C"
  fi
  cmake -G Ninja -S "$W/$b" -B "$W/$b-b" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DGGML_OPENMP=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF
  cmake --build "$W/$b-b" --target whisper
  L="$W/$b-b/ggml/src"
  g++ -std=c++17 -O2 -I "$W/$b/include" -I "$W/$b/ggml/include" "$HERE/contend.cpp" "$W/$b-b/src/libwhisper.a" "$L/libggml.a" "$L/libggml-cpu.a" "$L/libggml-base.a" -lpthread -ldl -lm -o "$W/contend-$b"
done
for b in spin yield; do "$W/contend-$b" "$W/asr.bin" "$W/0.wav" "$b"; done | tee "$W/contend.log"
