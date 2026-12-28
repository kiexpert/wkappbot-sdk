#!/usr/bin/env bash
# Host research-only: preserve official bridge/production library; change one literal per binary.
set -euo pipefail
cd "$(dirname "$0")"
base="$(cd .. && pwd)"
[[ "$(git -C "$base/src" rev-parse HEAD)" == faeed6a467eb1053ba832203d338df4c3afd59a4 ]]
[[ -z "$(git -C "$base/src" status --porcelain)" ]]
echo "ff356d8417780d160dc33b97322ee2cdc4695c065ba19e972ae5423acb7979a5  $base/build/libwk_dictation_whisper.so" | sha256sum -c
src="$base/src/android-appbot/app/src/main/cpp/dictation"
up="$base/whisper-source"
for mode in en auto; do
    mkdir -p "$mode"
    python - "$src/bridge.cpp" "$mode/bridge.cpp" "$mode" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]);s=p.read_text();old='p.language="ko"';assert s.count(old)==1
m=sys.argv[3];assert m in ('en','auto')
Path(sys.argv[2]).write_text(s.replace(old,f'p.language="{m}"'))
PY
    c++ -O3 -DNDEBUG -fPIC -DGGML_USE_CPU -Dwk_dictation_whisper_EXPORTS \
        -I"$base/jni-headers" -I"$src" -I"$up/src" -I"$up/include" -I"$up/ggml/include" \
        -c "$mode/bridge.cpp" -o "$mode/bridge.o"
    c++ -fPIC -O3 -DNDEBUG -Wl,--exclude-libs,ALL -shared -Wl,-soname,libwk_dictation_whisper.so \
        -o "$mode/libwk_dictation_whisper.so" "$mode/bridge.o" \
        "$base/build/upstream/src/libwhisper.a" "$base/build/upstream/ggml/src/libggml.a" -ldl \
        "$base/build/upstream/ggml/src/libggml-cpu.a" "$base/build/upstream/ggml/src/libggml-base.a" -lm
    sha256sum "$mode/bridge.cpp" "$mode/libwk_dictation_whisper.so"
done
