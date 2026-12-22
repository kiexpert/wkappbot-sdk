#!/usr/bin/env bash
# Linux arm64 bench of the dictation decode (CI only). Uses the pinned whisper.cpp source and compile flags of build-direct-arm64.sh.
set -euo pipefail
if (( $# != 1 )); then echo 'usage: run.sh WORKDIR (CI only)'; exit 0; fi
w="$1"; here="$(cd "$(dirname "$0")" && pwd)"; mkdir -p "$w"; cd "$w"
curl -fsSL https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o source.tgz
echo "7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445  source.tgz" | sha256sum -c -
mkdir -p source && tar xzf source.tgz --strip-components=1 -C source
rev=fb5ed9369c26eaf08392504d8446da431e0fffb9
curl -fsSL "https://huggingface.co/ggerganov/whisper.cpp/resolve/$rev/ggml-small-q5_1.bin" -o small.bin
curl -fsSL "https://huggingface.co/ggerganov/whisper.cpp/resolve/$rev/ggml-tiny.bin" -o tiny.bin
curl -fsSL "https://huggingface.co/ggerganov/whisper.cpp/resolve/$rev/ggml-base-q5_1.bin" -o base.bin
echo "base-q5_1 sha256 $(sha256sum base.bin)"
echo "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb  small.bin" | sha256sum -c -
echo "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21  tiny.bin" | sha256sum -c -
cat > CMakeLists.txt <<'C'
cmake_minimum_required(VERSION 3.22)
project(bench LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
add_subdirectory("${WK_WHISPER_SOURCE}" upstream EXCLUDE_FROM_ALL)
add_executable(bench "${WK_BENCH}")
target_link_libraries(bench PRIVATE whisper)
C
for kind in base dotprod; do
  arch=(); [[ $kind == dotprod ]] && arch=(-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16)
  cmake -S . -B "build-$kind" -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++ \
    -DWK_WHISPER_SOURCE="$w/source" -DWK_BENCH="$here/bench.cpp" "${arch[@]}" >/dev/null
  cmake --build "build-$kind" -j 4 --target bench >/dev/null
done
# One synthesized Korean passage (no private audio), cut to 3 / 8 / 18 s.
python3 -m venv tts && tts/bin/pip install -q gTTS==2.5.4
tts/bin/python - <<'PY'
from gtts import gTTS
gTTS("오늘은 날씨가 맑아서 점심을 먹고 공원을 산책했습니다. 내일 오전 아홉 시에는 회의가 있으니 자료를 미리 준비해 주세요. "
     "돌아오는 길에 도서관에 들러 책 두 권을 빌렸고, 저녁에는 가족과 함께 따뜻한 국수를 먹었습니다.", lang="ko").save("speech.mp3")
PY
for s in 3 8 18; do ffmpeg -loglevel error -y -i speech.mp3 -af apad -t $s -ar 16000 -ac 1 -c:a pcm_s16le -bitexact -map_metadata -1 c$s.wav; done
echo "CPU $(lscpu | grep 'Model name' | sed 's/.*: *//') cores=$(nproc)"
for s in 3 8 18; do
  for v in "A small base 2 full" "B small base 4 full" "C small base 4 sized" "D small dotprod 4 sized" "E tiny base 2 full" "F tiny base 4 sized" "G base base 4 sized" "H base dotprod 4 sized"; do
    set -- $v
    echo "BENCH variant=$1 clip=${s}s $(./build-$3/bench $2.bin c$s.wav $4 $5)"
  done
done
