#!/usr/bin/env bash
set -euo pipefail
[[ $# == 2 ]] || exit 2
w=$1; model=$2; mkdir -p "$w/src"
curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error --retry 2 --max-time 120 https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o "$w/source.tgz"
printf '%s  %s\n' 7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445 "$w/source.tgz" | sha256sum -c -
tar xzf "$w/source.tgz" --strip-components=1 -C "$w/src"
cmake -S "$w/src" -B "$w/build" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF
cmake --build "$w/build" --target whisper -j4
g++ -std=c++17 -O3 -I"$w/src/include" -I"$w/src/ggml/include" stt_pipe.cpp "$w/build/src/libwhisper.a" "$w/build/ggml/src/libggml.a" "$w/build/ggml/src/libggml-cpu.a" "$w/build/ggml/src/libggml-base.a" -ldl -lm -pthread -o "$w/stt-pipe"
case "$model" in
 small) url=https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin; hash=ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb;;
 turbo) url=https://huggingface.co/ggerganov/whisper.cpp/resolve/98aa99a0a9db05ae2342309f5096248665f7cba3/ggml-large-v3-turbo-q5_0.bin; hash=394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2;;
 *) exit 2;;
esac
curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error --retry 2 --max-time 300 "$url" -o "$w/$model.bin"
printf '%s  %s\n' "$hash" "$w/$model.bin" | sha256sum -c -
