#!/bin/bash
set -euo pipefail
echo "v3 replay refused: no committed selection/acquisition receipt; do not derive or merge." >&2
exit 2
