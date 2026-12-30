#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
if [ "${1:-}" != "--run" ] || [ "$#" -ne 1 ]; then
  echo "Usage: bash run.sh --run (requires authorized local private selection and pinned receipt)" >&2
  exit 2
fi
cache="../korean-tech-train-v2-transient"
# Complete verified replay before derivation; no deadline wait on missing audio.
python fetch_audio.py --run --cache-dir "$cache" --private-selection "$cache/selected-private.json"
OPENBLAS_NUM_THREADS=1 python derive.py
python merge.py
