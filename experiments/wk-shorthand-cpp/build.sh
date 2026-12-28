#!/bin/sh
# Build the WK Shorthand C++20 bench + C ABI library.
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
# $CXX stays unquoted so a multi-word compiler such as CXX="zig c++" works.
$CXX $CXXFLAGS -Wall -Wextra -Wno-unused-parameter -o wk_shorthand_bench bench.cpp wk_shorthand_capi.cpp
echo "[build] ok -> ./wk_shorthand_bench"
