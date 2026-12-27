#!/usr/bin/env bash
# Usage: run.sh WORKDIR   builds the pinned engine for this Linux host and prints time, decoder steps and letter errors of the
# final sentence decode under four retry rules. Public wavs; the log holds numbers only.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../fetch.sh"
if [ $# -ne 1 ]; then pins_ok; echo "self-check ok: usage: run.sh WORKDIR"; exit 0; fi
W="$1"
mkdir -p "$W/whisper" "$W/wavs"
fetch https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$W/source.tgz"
tar xzf "$W/source.tgz" --strip-components=1 -C "$W/whisper"
cmake -G Ninja -S "$W/whisper" -B "$W/wb" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DGGML_OPENMP=OFF \
  -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF
cmake --build "$W/wb" --target whisper
g++ -std=c++17 -O2 -I "$W/whisper/include" -I "$W/whisper/ggml/include" "$HERE/retry.cpp" "$W/wb/src/libwhisper.a" \
  "$W/wb/ggml/src/libggml.a" "$W/wb/ggml/src/libggml-cpu.a" "$W/wb/ggml/src/libggml-base.a" -lpthread -ldl -lm -o "$W/retry"
fetch https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb "$W/asr.bin"
M=https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/84fd200583460a3adb7f68b8dd6a740359a775ff
for i in 0 1 2 3; do curl -sSfL --retry 6 --retry-delay 30 --retry-all-errors -o "$W/wavs/$i.wav" "$M/test_wavs/$i.wav"; done
"$W/retry" "$W/asr.bin" "$W/wavs" 0 2 > "$W/a.log" & a=$!
"$W/retry" "$W/asr.bin" "$W/wavs" 1 2 > "$W/b.log"
wait "$a"
cat "$W/a.log" "$W/b.log" | tee "$W/retry.log"
grep -q "^long " "$W/retry.log"
