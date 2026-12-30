#!/bin/sh
# Build the WK Shorthand C++20 bench, C ABI library, NDJSON pipe tool and contract tests.
#   CXX=g++ ./build.sh          (or CXX=clang++, CXX="zig c++")
# Flags: -O3 -std=c++20 -pthread -ffp-contract=off (parity-safe FP, no FMA contraction).
set -e
cd "$(dirname "$0")"
CXX="${CXX:-g++}"
CXXFLAGS="${CXXFLAGS:--O3 -std=c++20 -pthread -ffp-contract=off}"
if ! command -v "${CXX%% *}" >/dev/null 2>&1; then
  echo "[build] no C++ compiler '${CXX}' found - skip build (install g++/clang++ or set CXX)" >&2
  exit 0
fi
echo "[build] $CXX $CXXFLAGS"
FLAGS="-Wall -Wextra -Wno-unused-parameter"
# $CXX stays unquoted so a multi-word compiler such as CXX="zig c++" works.
$CXX $CXXFLAGS $FLAGS -o wk_shorthand_bench bench.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_shorthand_bench"
$CXX $CXXFLAGS $FLAGS -I. -o wk_pipe_dump tools/pipe_dump.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_pipe_dump"
$CXX $CXXFLAGS $FLAGS -I. -o wk_pipe_contract_test tests/test_pipe_contract.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_pipe_contract_test"
$CXX $CXXFLAGS $FLAGS -I. -Itests -Itests/jni_stub -o wk_jni_contract_test tests/test_jni_contract.cpp wk_shorthand_jni.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_jni_contract_test"
$CXX $CXXFLAGS $FLAGS -I. -o wk_reset_carry_test tests/test_reset_carry.cpp
echo "[build] ok -> ./wk_reset_carry_test"
# wkhush CLI (--shorthand --jsonl --fingerprints --speak) + its pipe contract test
$CXX $CXXFLAGS $FLAGS -I. -o wkhush tools/wkhush_cli.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wkhush"
$CXX $CXXFLAGS $FLAGS -I. -o wk_wkhush_contract_test tests/test_wkhush_contract.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_wkhush_contract_test"
# Self-Echo Suppressor contract test (silent synthetic loopback: cases 1/2/3).
$CXX $CXXFLAGS $FLAGS -I. -o wk_self_voice_contract_test tests/test_self_voice_contract.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_self_voice_contract_test"
# Syllable T-zero (phase0) contract test: onset FFT count, mixed guard, alignment, 3,600 s stress.
$CXX $CXXFLAGS $FLAGS -I. -o wk_phase0_contract_test tests/test_phase0_contract.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_phase0_contract_test"
# 1,024-track fan-out saturation contract test: config clamp, no event storage when collect_events=0, 0 loop allocs.
$CXX $CXXFLAGS $FLAGS -I. -o wk_multi_track_1024_test tests/test_multi_track_1024.cpp
echo "[build] ok -> ./wk_multi_track_1024_test"
$CXX $CXXFLAGS $FLAGS -I. -o wk_resonance_candidate_test tests/test_resonance_candidates.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_resonance_candidate_test"
# Low-frequency noise guard + voiceless short-vowel onset contract test (synth.hpp stimuli, no external files).
$CXX $CXXFLAGS $FLAGS -I. -o wk_lowfreq_onset_contract_test tests/test_lowfreq_onset_contract.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
echo "[build] ok -> ./wk_lowfreq_onset_contract_test"
# No external files needed: runs the base-pipe + fingerprint contract against built-in synth.
./wk_wkhush_contract_test
./wk_self_voice_contract_test
./wk_phase0_contract_test
./wk_multi_track_1024_test

./wk_resonance_candidate_test
./wk_lowfreq_onset_contract_test