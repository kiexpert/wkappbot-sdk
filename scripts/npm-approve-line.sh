#!/bin/sh
# npm-approve-line.sh VERSION KIH_SHA
#
# Appends one approval pair (a "# VERSION: ..." comment line and the bare
# VERSION line) to .github/npm-release-approved.txt, commits only that file on
# a new branch cut from origin/main in a scratch worktree, and pushes it to
# origin main. The gate (scripts/npm-release-gate.sh, G1) accepts a version when
# the comment-stripped, whitespace-free file holds it as an exact line.
#
# Run from the repository root. Exit 0 approved or already approved,
# 2 usage error, 1 stage failed.
set -u

WT=""
BR=""

usage() {
  echo "usage: npm-approve-line.sh VERSION KIH_SHA" >&2
  exit 2
}

cleanup() {
  if [ -n "$WT" ]; then
    git worktree remove --force "$WT" >/dev/null 2>&1
    rm -rf "$WT"
  fi
  if [ -n "$BR" ]; then
    git branch -D "$BR" >/dev/null 2>&1
  fi
}

# Same parse as scripts/npm-release-gate.sh line 15.
approved_has() {
  command -v wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "approve-has"
  sed 's/#.*//; s/[[:space:]]//g' "$2" 2>/dev/null | grep -qxF "$1"
}

approve_main() {
  command -v wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "approve-main"
  [ $# -eq 2 ] || usage
  VER="$1"
  SHA="$2"
  printf '%s\n' "$VER" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || usage
  printf '%s\n' "$SHA" | grep -Eq '^[0-9a-f]{7,40}$' || usage

  ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || {
    echo "[approve] not inside a git checkout" >&2
    exit 1
  }
  cd "$ROOT" || exit 1

  git fetch --depth=50 origin main || {
    echo "[approve] fetch of origin main failed" >&2
    exit 1
  }

  WT="${TMPDIR:-/tmp}/npm-approve-$$"
  BR="approve-wkappbot-code-$VER"
  trap cleanup EXIT
  git worktree add -q -B "$BR" "$WT" origin/main || {
    echo "[approve] worktree add failed" >&2
    exit 1
  }

  F="$WT/.github/npm-release-approved.txt"
  if approved_has "$VER" "$F"; then
    echo "[approve] $VER already approved"
    exit 0
  fi

  # Keep the file newline-terminated before appending.
  if [ -n "$(tail -c 1 "$F")" ]; then
    printf '\n' >> "$F" || exit 1
  fi
  printf '# %s: kih main %s (approval line from scripts/npm-approve-line.sh)\n%s\n' \
    "$VER" "$SHA" "$VER" >> "$F" || {
    echo "[approve] append failed" >&2
    exit 1
  }

  git -C "$WT" commit -q -m "release(npm): approve wkappbot-code $VER (kih $SHA)" \
    -- .github/npm-release-approved.txt || {
    echo "[approve] commit failed" >&2
    exit 1
  }

  if ! git -C "$WT" -c push.negotiate=true push origin HEAD:main; then
    echo "[approve] push to origin main rejected" >&2
    exit 1
  fi

  NEW="$(git -C "$WT" rev-parse HEAD)"
  echo "STATE approved $VER sha=$NEW"
}

approve_main "$@"
