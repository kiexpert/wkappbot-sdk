#!/usr/bin/env bash
# Decides whether the LAST line of .github/code-patch-approved.txt starts a code patch build.
# Usage: code-patch-approve.sh decide APPROVED_FILE PREVIOUS_FILE SRC_CLONE
#        code-patch-approve.sh                 (self-test; no argument)
# Output is GITHUB_OUTPUT form: "build=yes ver=X.Y.Z sha=SHA40", or "build=no reason=TEXT". Exit 0 when a verdict
# is printed, 2 on a usage or internal error. Nothing is built by this script.
# A build needs all three checks, and the line must be new in the push (it stands there more often than in PREVIOUS_FILE):
#   1. the version is live on npm (npm view wkappbot-code@VER version prints VER)
#   2. the sha is an ancestor of or equal to origin/main of SRC_CLONE (a clone of the package source repo)
#   3. the line is well formed: "X.Y.Z SHA40" with no other text
# Any other case, including an unchanged last line, builds nothing.
set -uo pipefail

last_line() { grep -v '^#' "$1" 2>/dev/null | grep . | tail -n 1; }

# VERSION is live on npm when the registry answers with exactly that version
npm_live() {
  [ "$(npm view "wkappbot-code@$1" version 2>/dev/null)" = "$1" ]
}

# SHA is an ancestor of or equal to origin/main of CLONE (an unknown sha fails the same way)
sha_on_main() {  # SHA CLONE
  git -C "$2" merge-base --is-ancestor "$1" origin/main 2>/dev/null
}

# how many times LINE stands in FILE: the same line added once more is a new approval (a retry after a failed gate)
times() { grep -cxF -- "$1" "$2" 2>/dev/null || true; }

refuse() { echo "build=no"; echo "reason=$1"; return 0; }

decide() {  # APPROVED PREVIOUS SRC_CLONE
  local line ver sha
  line="$(last_line "$1")"
  [ -n "$line" ] || { refuse "no approval line"; return 0; }
  printf '%s\n' "$line" | grep -qxE '[0-9]+\.[0-9]+\.[0-9]+ [0-9a-f]{40}' || { refuse "malformed line"; return 0; }
  ver="${line% *}"; sha="${line#* }"
  [ "$(times "$line" "$1")" -gt "$(times "$line" "$2")" ] || { refuse "line not new in this push"; return 0; }
  npm_live "$ver" || { refuse "version $ver is not live on npm"; return 0; }
  sha_on_main "$sha" "$3" || { refuse "sha is not an ancestor of or equal to source origin/main"; return 0; }
  echo "build=yes"; echo "ver=$ver"; echo "sha=$sha"
}

selftest() {
  local t ok=0 rows=0 sha1 sha2 orphan out want
  t="$(mktemp -d)" || return 2
  trap "rm -rf '$t'" RETURN
  # the registry answers for two versions only (the self-test replaces the live check)
  npm_live() { case "$1" in 1.2.3|1.2.4) return 0 ;; *) return 1 ;; esac; }
  git init -q "$t/src" || return 2
  git -C "$t/src" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q --allow-empty -m one || return 2
  sha1="$(git -C "$t/src" rev-parse HEAD)"
  git -C "$t/src" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q --allow-empty -m two || return 2
  sha2="$(git -C "$t/src" rev-parse HEAD)"
  git -C "$t/src" update-ref refs/remotes/origin/main "$sha2" || return 2
  git -C "$t/src" checkout -q --orphan lone || return 2
  git -C "$t/src" -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q --allow-empty -m lone || return 2
  orphan="$(git -C "$t/src" rev-parse HEAD)"

  # row NAME WANT_TEXT APPROVED PREVIOUS SHA-CLONE-NOTE: judged with the real checks, output must contain WANT_TEXT
  row() {
    rows=$((rows + 1))
    out="$(decide "$3" "$4" "$t/src" 2>&1)"
    if printf '%s\n' "$out" | grep -qxF -- "$2"; then ok=$((ok + 1)); echo "ok   $1"
    else echo "FAIL $1 (want line '$2')"; printf '%s\n' "$out"; fi
  }
  mk() { printf '# header\n%s\n' "$2" > "$t/$1"; }   # file NAME LINE, one approval line after the header
  : > "$t/empty"
  mk good.txt "1.2.3 $sha1"
  row "a new live version on main builds" "build=yes" "$t/good.txt" "$t/empty"
  printf '1.2.4 %s\n' "$sha2" > "$t/eq.txt"
  row "the sha equal to main builds" "build=yes" "$t/eq.txt" "$t/empty"
  mk badsha.txt "1.2.3 zz$sha1"
  row "a malformed line builds nothing" "build=no" "$t/badsha.txt" "$t/empty"
  mk short.txt "1.2.3 abc123"
  row "a short sha builds nothing" "build=no" "$t/short.txt" "$t/empty"
  mk unk.txt "9.9.9 $sha1"
  row "an unknown version builds nothing" "build=no" "$t/unk.txt" "$t/empty"
  mk same.txt "1.2.3 $sha1"
  row "an unchanged last line builds nothing" "build=no" "$t/same.txt" "$t/same.txt"
  mk again.txt "$(printf '1.2.3 %s\n1.2.3 %s' "$sha1" "$sha1")"
  row "the same line added once more builds" "build=yes" "$t/again.txt" "$t/same.txt"
  mk orph.txt "1.2.3 $orphan"
  row "a sha off main builds nothing" "build=no" "$t/orph.txt" "$t/empty"
  mk unknownsha.txt "1.2.3 0000000000000000000000000000000000000000"
  row "an unknown sha builds nothing" "build=no" "$t/unknownsha.txt" "$t/empty"
  printf '# only comments\n' > "$t/none.txt"
  row "no approval line builds nothing" "build=no" "$t/none.txt" "$t/empty"

  echo "RESULT $ok/$rows"
  [ "$ok" = "$rows" ]
}

main() {
  case "${1:-}" in
    "") selftest ;;
    decide) [ "$#" = 4 ] || { echo "usage: code-patch-approve.sh decide APPROVED PREVIOUS SRC_CLONE" >&2; return 2; }
            decide "$2" "$3" "$4" ;;
    *) echo "usage: code-patch-approve.sh [decide APPROVED PREVIOUS SRC_CLONE]" >&2; return 2 ;;
  esac
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
