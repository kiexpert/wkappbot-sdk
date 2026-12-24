#!/bin/sh
# npm-approve-line.sh VERSION KIH_SHA
#
# Appends one approval pair (a "# VERSION: ..." comment line and the bare
# VERSION line) to .github/npm-release-approved.txt, commits only that file on
# a new branch cut from origin/main in a scratch worktree, and pushes it to
# origin main. The gate (scripts/npm-release-gate.sh, G1) accepts a version when
# the comment-stripped, whitespace-free file holds it as an exact line.
#
# A version listed with ANOTHER kih sha gets its comment line rewritten (a first
# publish run can use a line up); the same sha is a no-op. Nothing is written
# for a version npm already serves. WK_APPROVE_NPM overrides the npm command.
#
# Run from the repository root. Exit 0 approved or already approved,
# 2 usage error, 1 stage failed or refused.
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

# The kih sha on the version's own comment line, if it has one.
approved_sha() {
  command -v wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "approve-sha"
  awk -v p="# $1: kih main " 'index($0, p) == 1 { split(substr($0, length(p) + 1), a, /[^0-9a-f]/); s = a[1] } END { print s }' "$2"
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
  LINE="# $VER: kih main $SHA (approval line from scripts/npm-approve-line.sh)"
  VERB=approve
  if approved_has "$VER" "$F"; then
    OLD="$(approved_sha "$VER" "$F")"
    case "$OLD" in
      ""|"$SHA"*) echo "[approve] $VER already approved"; exit 0 ;;
    esac
    case "$SHA" in
      "$OLD"*) echo "[approve] $VER already approved"; exit 0 ;;
    esac
    VERB=re-approve
  fi

  if [ "$("${WK_APPROVE_NPM:-npm}" view "wkappbot-code@$VER" version 2>/dev/null)" = "$VER" ]; then
    echo "[approve] npm already serves $VER: refused" >&2
    exit 1
  fi

  if [ "$VERB" = re-approve ]; then
    awk -v p="# $VER: kih main " -v n="$LINE" 'index($0, p) == 1 { print n; next } { print }' "$F" > "$F.new" && mv "$F.new" "$F" || {
      echo "[approve] rewrite failed" >&2
      exit 1
    }
  else
    # Keep the file newline-terminated before appending.
    if [ -n "$(tail -c 1 "$F")" ]; then
      printf '\n' >> "$F" || exit 1
    fi
    printf '%s\n%s\n' "$LINE" "$VER" >> "$F" || {
      echo "[approve] append failed" >&2
      exit 1
    }
  fi

  git -C "$WT" commit -q -m "release(npm): $VERB wkappbot-code $VER (kih $SHA)" \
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

# The script self-test job runs every changed script with no argument: there that means "test yourself".
if [ $# -eq 0 ] && [ "${GITHUB_ACTIONS:-}" = true ]; then
  exec sh "$(dirname "$0")/npm-approve-line-selftest.sh"
fi

approve_main "$@"
