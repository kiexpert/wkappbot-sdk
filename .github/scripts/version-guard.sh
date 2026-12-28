#!/usr/bin/env bash
# May this version go over the one already published?  version-guard.sh CANDIDATE HELD
# Reads the first X.Y.Z in each and compares the three numbers. Prints "go" (higher, equal, or nothing held) or
# "lower"; rc 0 for both. rc 1 when CANDIDATE has no version: publishing something unreadable is never right.
# No arguments = self-test.
set -euo pipefail
if [ $# -eq 0 ]; then
  t() { got="$(bash "$0" "$1" "$2")"; [ "$got" = "$3" ] || { echo "FAIL $1 over $2: $got, want $3"; exit 1; }; echo "ok $1 over ${2:-nothing}: $got"; }
  t 7.14.60 7.14.61 lower
  t 7.14.61 7.14.61 go
  t 7.14.62 7.14.61 go
  t 7.14.9 7.14.10 lower
  t v7.14.100-sdk v7.14.99-sdk go
  t 7.14.61 "" go
  if bash "$0" "" 7.14.61 >/dev/null 2>&1; then echo "FAIL empty candidate accepted"; exit 1; fi
  echo "ok empty candidate refused"
  exit 0
fi
ver() { printf '%s' "$1" | grep -m1 -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 || true; }
c="$(ver "${1:-}")"; h="$(ver "${2:-}")"
[ -n "$c" ] || { echo "::error::no version in candidate '${1:-}'" >&2; exit 1; }
if [ -z "$h" ] || [ "$c" = "$h" ] || [ "$(printf '%s\n%s\n' "$c" "$h" | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)" = "$c" ]; then echo go; else echo lower; fi
