#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
base="$(cd .. && pwd)"
[[ "$(git -C "$base/src" rev-parse HEAD)" == faeed6a467eb1053ba832203d338df4c3afd59a4 ]]
[[ -z "$(git -C "$base/src" status --porcelain)" ]]
echo "825116a59011a9285ba40526cfd63f79f09b430ff6e0ba69ab99bee5ad9e3458  $base/early-lid-sector/build/whisper-lid.cpp" | sha256sum -c
# Reuse the exact tested early-LID object and pinned native static libs.
mkdir -p build
up="$base/whisper-source"
c++ -O3 -DNDEBUG -std=gnu++17 -I"$up/include" -I"$up/ggml/include" second_prefix.cpp "$base/early-lid-sector/build/whisper-lid.o" \
 "$base/build/upstream/src/libwhisper.a" "$base/build/upstream/ggml/src/libggml.a" -ldl \
 "$base/build/upstream/ggml/src/libggml-cpu.a" "$base/build/upstream/ggml/src/libggml-base.a" -lm -o build/second_prefix
build/second_prefix --self-test
sha256sum build/second_prefix
