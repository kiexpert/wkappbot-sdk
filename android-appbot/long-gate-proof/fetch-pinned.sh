#!/bin/sh
# fetch-pinned.sh DEST SHA256 SOURCE...: DEST becomes the first SOURCE that answers (a local file or a URL). A source that is
# absent or refuses is passed over; bytes that arrive with another checksum fail at once. Run with no argument it checks itself.
set -eu
if [ $# -eq 0 ]; then
  d="$(mktemp -d)"; trap 'rm -rf "$d"' EXIT
  echo good > "$d/good"; echo bad > "$d/bad"; sum="$(sha256sum "$d/good" | cut -d' ' -f1)"
  # A native Windows curl (Git Bash runner) cannot open /tmp/... inside a file URL: give it the drive-letter form there.
  u="$d"; if command -v cygpath >/dev/null 2>&1; then u="/$(cygpath -m "$d")"; fi
  row() { # row <what> <wanted result> <source>...
    what=$1 want=$2; shift 2; rm -f "$d/out"; rc=0
    RETRY=0 sh "$0" "$d/out" "$sum" "$@" >"$d/log" 2>&1 || rc=1
    [ "$rc" = "$want" ] && { [ "$rc" = 1 ] || cmp -s "$d/out" "$d/good"; } || { cat "$d/log"; echo "FAIL: $what"; exit 1; }
    echo "PASS: $what"
  }
  row "a cached file is used" 0 "$d/good" http://127.0.0.1:1/never
  row "a refused first host, the second answers" 0 "$d/absent" http://127.0.0.1:1/refused "file://$u/good"
  row "another checksum fails, no later source is tried" 1 "file://$u/bad" "$d/good"
  row "nothing answers" 1 "$d/absent" http://127.0.0.1:1/refused
  exit 0
fi
dest=$1 sum=$2; shift 2
for src in "$@"; do
  case "$src" in
    *://*) curl -fsS --retry "${RETRY:-3}" --retry-delay 10 --retry-all-errors -o "$dest" "$src" || { echo "NOTE: no answer from $src"; continue; } ;;
    *) [ -f "$src" ] || continue; cp "$src" "$dest" ;;
  esac
  echo "$sum  $dest" | sha256sum -c - || { echo "FAIL: wrong checksum from $src" >&2; rm -f "$dest"; exit 1; }
  echo "pinned file from $src"
  exit 0
done
echo "FAIL: no source gave the pinned file" >&2
exit 1
