#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
for n in build manufacture; do
 for s in 180 300 420 540 660; do OPENBLAS_NUM_THREADS=1 python align_segments.py "$n" "$s"; done
done
python merge.py > summary-console.json
