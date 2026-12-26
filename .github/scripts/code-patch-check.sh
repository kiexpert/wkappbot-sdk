#!/usr/bin/env bash
# Usage: code-patch-check.sh BASE.tgz PATCH.tgz ALLOWLIST    (no arguments: self-test)
#
# A code patch is a full package tarball. It may differ from the published base package only in the
# CONTENT of regular files that are named, one exact path per line, in ALLOWLIST (paths relative to
# the tarball root, e.g. package/README.md). Anything else is refused: an added, removed or retyped
# entry, a changed file that is not listed, a symlink, an unreadable tarball, or no change at all.
# Exit 0 = the patch is acceptable, 1 = refused.
set -euo pipefail

refuse() { echo "REFUSED: $*"; return 1; }

# One "type path" line per entry under $1, sorted, written to $2. Fails when the tree cannot be listed.
entries() {
  local root="$1" p t
  (cd "$root" && find . -mindepth 1 -print) > "$2.raw" || return 1
  while IFS= read -r p; do
    p="${p#./}"
    if [ -L "$root/$p" ]; then t=l; elif [ -d "$root/$p" ]; then t=d; elif [ -f "$root/$p" ]; then t=f; else t=o; fi
    printf '%s %s\n' "$t" "$p"
  done < "$2.raw" | LC_ALL=C sort > "$2"
}

check() {
  local base="$1" patch="$2" allow="$3" w="$4" t p changed=0
  [ -s "$allow" ] || { refuse "allow list is missing or empty"; return 1; }
  mkdir -p "$w/base" "$w/patch"
  tar -xzf "$base" -C "$w/base" 2>/dev/null || { refuse "base tarball cannot be read"; return 1; }
  tar -xzf "$patch" -C "$w/patch" 2>/dev/null || { refuse "patch tarball cannot be read"; return 1; }
  [ -f "$w/base/package/package.json" ] || { refuse "base tarball holds no package"; return 1; }
  entries "$w/base" "$w/base.list" || { refuse "base tree cannot be listed"; return 1; }
  entries "$w/patch" "$w/patch.list" || { refuse "patch tree cannot be listed"; return 1; }
  if ! cmp -s "$w/base.list" "$w/patch.list"; then
    LC_ALL=C comm -3 "$w/base.list" "$w/patch.list" | sed -n '1,20p'
    refuse "entries were added, removed or changed type"; return 1
  fi
  while IFS=' ' read -r t p; do
    case "$t" in
      d) continue ;;
      f) ;;
      *) refuse "not a regular file or directory: $p"; return 1 ;;
    esac
    cmp -s "$w/base/$p" "$w/patch/$p" && continue
    # Never patchable, even when someone lists it: what guards, wires, installs or applies patches.
    case "$p" in
      */package.json|*/package-lock.json|*/npm-shrinkwrap.json|*/node_modules/*|package/bin/*|package/harness/*|package/templates/*|package/plugin/*|package/install.cmd|package/lib/install-*|package/lib/*guard*|package/lib/*hook*|package/lib/*allow*|package/lib/*update*)
        refuse "never patchable: $p"; return 1 ;;
    esac
    grep -qxF -- "$p" "$allow" || { refuse "changed file is not in the allow list: $p"; return 1; }
    echo "patched: $p"
    changed=$((changed + 1))
  done < "$w/base.list"
  [ "$changed" -gt 0 ] || { refuse "the patch changes nothing"; return 1; }
  echo "OK: $changed file(s) patched"
}

# Self-test: every row builds two small tarballs and asserts the exit code and the reason.
selftest() {
  local t ok=0 rows=0
  t="$(mktemp -d)"
  mkdir -p "$t/src/package/lib"
  echo readme > "$t/src/package/README.md"
  echo list > "$t/src/package/lib/list.txt"
  echo guard > "$t/src/package/lib/guard.js"
  echo '{"name":"x","dependencies":{}}' > "$t/src/package/package.json"
  printf 'package/README.md\npackage/lib/list.txt\n' > "$t/allow"
  : > "$t/noallow"
  tar -czf "$t/base.tgz" -C "$t/src" package

  # row NAME WANT_EXIT WANT_TEXT PATCH_TGZ ALLOWLIST
  row() {
    local got=0
    rows=$((rows + 1))
    bash "$SELF" "$t/base.tgz" "$4" "$5" > "$t/out" 2>&1 || got=$?
    if [ "$got" = "$2" ] && grep -qF -- "$3" "$t/out"; then ok=$((ok + 1)); echo "ok   $1"
    else echo "FAIL $1 (exit $got, want $2 and '$3')"; cat "$t/out"; fi
  }
  # copy NAME, edit $t/NAME/package, then pack NAME
  copy() { mkdir -p "$t/$1"; cp -R "$t/src/package" "$t/$1/"; }
  pack() { tar -czf "$t/$1.tgz" -C "$t/$1" package; }

  copy good; echo new > "$t/good/package/lib/list.txt"; pack good
  row "allow-listed change passes" 0 "OK: 1 file(s) patched" "$t/good.tgz" "$t/allow"
  copy guard; echo weak > "$t/guard/package/lib/guard.js"; pack guard
  row "guard change refused" 1 "never patchable" "$t/guard.tgz" "$t/allow"
  printf 'package/lib/guard.js\npackage/package.json\n' > "$t/wideallow"
  row "guard refused even when listed" 1 "never patchable" "$t/guard.tgz" "$t/wideallow"
  copy dep; echo '{"name":"x","dependencies":{"y":"1"}}' > "$t/dep/package/package.json"; pack dep
  row "dependency change refused even when listed" 1 "never patchable" "$t/dep.tgz" "$t/wideallow"
  row "unlisted change refused" 1 "not in the allow list" "$t/good.tgz" "$t/wideallow"
  copy add; echo extra > "$t/add/package/lib/extra.js"; pack add
  row "added file refused" 1 "added, removed or changed type" "$t/add.tgz" "$t/allow"
  mkdir -p "$t/gone/package/lib"
  cp "$t/src/package/README.md" "$t/src/package/package.json" "$t/gone/package/"
  echo new > "$t/gone/package/lib/list.txt"; pack gone
  row "removed guard refused" 1 "added, removed or changed type" "$t/gone.tgz" "$t/allow"
  copy mods; mkdir -p "$t/mods/package/node_modules/y"; echo x > "$t/mods/package/node_modules/y/i.js"; pack mods
  row "node_modules refused" 1 "added, removed or changed type" "$t/mods.tgz" "$t/allow"
  copy same; pack same
  row "empty change refused" 1 "changes nothing" "$t/same.tgz" "$t/allow"
  echo not-a-tarball > "$t/bad.tgz"
  row "unreadable tarball refused" 1 "cannot be read" "$t/bad.tgz" "$t/allow"
  row "empty allow list refused" 1 "missing or empty" "$t/good.tgz" "$t/noallow"

  # An allowed file replaced by a symlink. A host that cannot make a symlink counts as a failed row.
  mkdir -p "$t/link/package/lib"
  cp "$t/src/package/README.md" "$t/src/package/package.json" "$t/link/package/"
  cp "$t/src/package/lib/guard.js" "$t/link/package/lib/"
  if MSYS=winsymlinks:nativestrict ln -s guard.js "$t/link/package/lib/list.txt" && [ -L "$t/link/package/lib/list.txt" ]; then
    pack link
    row "symlink for an allowed file refused" 1 "added, removed or changed type" "$t/link.tgz" "$t/allow"
  else
    rows=$((rows + 1)); echo "FAIL symlink row: this host cannot make a symlink"
  fi

  echo "RESULT $ok/$rows"
  [ "$ok" = "$rows" ]
}

SELF="${BASH_SOURCE[0]}"
case "$#" in
  0) selftest ;;
  3) work="$(mktemp -d)"; check "$1" "$2" "$3" "$work" ;;
  *) echo "usage: code-patch-check.sh BASE.tgz PATCH.tgz ALLOWLIST"; exit 1 ;;
esac
