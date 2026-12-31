#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
python fetch_audio.py > fetch.log 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true' EXIT
OPENBLAS_NUM_THREADS=1 python derive.py
wait "$pid"
trap - EXIT
python merge.py
