#!/usr/bin/env bash
# wkcheck.sh -- common pre-delegation guards, sourced by wkcodex.sh and wkclaude.sh
# Usage: . "$(dirname "${BASH_SOURCE[0]}")/wkcheck.sh" [wkcodex|wkclaude]
_WK_CALLER="${1:-wk}"

# Guard: uncommitted harness files -- WKHARNESS_REPO_ROOT, else the wkappbot-kih checkout beside this repo
_WK_SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"
_WK_HARNESS_DIR="${WKHARNESS_REPO_ROOT:-$_WK_SCRIPT_DIR/../../wkappbot-kih}"
if ! git -C "$_WK_HARNESS_DIR" rev-parse --git-dir >/dev/null 2>&1; then
  echo "[$_WK_CALLER] WARNING: no harness checkout at $_WK_HARNESS_DIR -- uncommitted-harness check not run" >&2
elif git -C "$_WK_HARNESS_DIR" status --porcelain -- tools/ 2>/dev/null | grep -q .; then
  echo "[$_WK_CALLER] ERROR: uncommitted harness changes in tools/ -- commit first" >&2
  exit 1
fi
