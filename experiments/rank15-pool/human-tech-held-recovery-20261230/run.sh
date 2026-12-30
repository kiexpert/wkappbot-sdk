#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
for n in craft onebit; do
 for s in 180 300 420 540 660; do OPENBLAS_NUM_THREADS=1 python align_segments.py "$n" "$s"; done
done
g++ -O3 -std=c++20 -shared -fPIC dtw24_native.cpp -o libdtw.so
OPENBLAS_NUM_THREADS=1 python score.py > score-summary.json
