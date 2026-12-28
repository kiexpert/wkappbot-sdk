#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
base="$(cd .. && pwd)"
[[ "$(git -C "$base/src" rev-parse HEAD)" == faeed6a467eb1053ba832203d338df4c3afd59a4 ]]
[[ -z "$(git -C "$base/src" status --porcelain)" ]]
echo "7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445  $base/whisper.tar.gz" | sha256sum -c
mkdir -p build
# Use exact pinned archive bytes rather than any mutable extracted source copy.
tar xOzf "$base/whisper.tar.gz" whisper.cpp-1.9.6/src/whisper.cpp > build/whisper-original.cpp
cmp build/whisper-original.cpp "$base/whisper-source/src/whisper.cpp"
python - <<'PY'
from pathlib import Path
s=Path('build/whisper-original.cpp').read_text()
needle='struct whisper_context {'
assert s.count(needle)==1
# Test-only context setter, not included in product or candidate JNI libraries.
s=s.replace(needle,'''extern "C" void wk_research_set_audio_ctx(whisper_state *s, int n) { s->exp_n_audio_ctx = n; }

'''+needle)
Path('build/whisper-lid.cpp').write_text(s)
PY
up="$base/whisper-source"
c++ -O3 -DNDEBUG -std=gnu++17 -fPIC -DGGML_USE_CPU '-DWHISPER_VERSION="1.9.6-dev"' -I"$up/src" -I"$up/include" -I"$up/ggml/include" -c build/whisper-lid.cpp -o build/whisper-lid.o
c++ -O3 -DNDEBUG -std=gnu++17 -I"$up/include" -I"$up/ggml/include" lid_probe.cpp build/whisper-lid.o \
 "$base/build/upstream/src/libwhisper.a" "$base/build/upstream/ggml/src/libggml.a" -ldl \
 "$base/build/upstream/ggml/src/libggml-cpu.a" "$base/build/upstream/ggml/src/libggml-base.a" -lm -o build/lid_probe
sha256sum build/whisper-lid.cpp build/lid_probe
