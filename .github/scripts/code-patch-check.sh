#!/usr/bin/env bash
# Usage: code-patch-check.sh                                    (self-test)
#        code-patch-check.sh BASE.tgz PATCH.tgz LIST            (is PATCH an acceptable patch of BASE?)
#        code-patch-check.sh --build BASE.tgz SRC_ROOT OUT.tgz  (make a patch of BASE from a source checkout)
#        code-patch-check.sh --rows DIST VERSION                (gate rows for the installed patch reader)
#
# A code patch is a full package tarball. LIST is the patch reader's own allow list, one rule a line, "#" starts a
# comment: "pkg GLOB" (path inside package/) or "laid GLOB" (path inside the harness tarball, which the installer
# lays as the harness tree). GLOB is a shell case pattern. The reader's deny_path() wins over the list; never() below
# mirrors it, and a build stops when the two differ. Only the CONTENT of regular files may differ: an added, removed
# or retyped entry, a link, a file no rule allows, an unreadable tarball or no change at all is refused.
# Exit 0 = acceptable, 1 = refused.
set -euo pipefail

HARNESS=harness/wk-harness-min.tar.gz
LIST_IN_SOURCE=tools/wk-self-patch-allow.txt

refuse() { echo "REFUSED: $*"; return 1; }
# read from stdin: for a path with a backslash (a Windows runner path) sha256sum puts a backslash before the sum
sum256() { { if command -v sha256sum >/dev/null 2>&1; then sha256sum < "$1"; else shasum -a 256 < "$1"; fi; } | cut -c1-64; }

load_rules() {
  local line
  RPKG=""; RLAID=""
  [ -s "$1" ] || { refuse "allow list is missing or empty"; return 1; }
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"; line="${line%%#*}"; line="${line%"${line##*[![:space:]]}"}"
    case "$line" in
      '') ;;
      'pkg '?*) RPKG+="${line#pkg }"$'\n' ;;
      'laid '?*) RLAID+="${line#laid }"$'\n' ;;
      *) refuse "unknown line in the allow list: $line"; return 1 ;;
    esac
  done < "$1"
  [ -n "$RPKG$RLAID" ] || { refuse "the allow list allows nothing"; return 1; }
}

matches() {  # PATH RULES
  local g
  while IFS= read -r g; do
    [ -n "$g" ] || continue
    # shellcheck disable=SC2254
    case "$1" in $g) return 0 ;; esac
  done <<< "$2"
  return 1
}

# Never patchable, whatever the list says: the patterns of the reader's deny_path(), one for one (same_deny compares
# them): settings, guards, hooks, lite arms, install and setup files, package.json, lockfiles, node_modules,
# templates, cmd launchers, the reader, its swap helper and the allow list.
never() {
  case "$1" in
    /*|*..*) return 0 ;;
    *settings*|*install*|*setup*|*lock*|*hook*|*guard*|*lite*|*.cmd|*opencode.json|*package.json) return 0 ;;
    tools/wkjs/*|templates/*|node_modules/*|.claude/*|.githooks/*|*/node_modules/*|*wk-self-patch*|*wk-swap-tree*|tools/wkharness*|*/wkharness*) return 0 ;;
    *wk-self-patch-allow*) return 0 ;;
  esac
  return 1
}
# what the builder refuses beyond the reader
also_never() { case "$1" in *shrinkwrap*) return 0 ;; esac; return 1; }

# The "PATTERNS) return 0 ;;" arms of shell function $2 in file $1, one pattern a line.
deny_patterns() {
  sed -n "/^$2() {/,/^}/p" "$1" | sed -n 's/^[[:space:]]*\(.*\))[[:space:]]*return 0[[:space:]]*;;[[:space:]]*\(#.*\)\{0,1\}$/\1/p' | tr '|' '\n' | LC_ALL=C sort
}
# Takes the deny patterns from the reader file itself and fails when never() differs from them.
same_deny() {  # READER
  local theirs ours
  [ -f "$1" ] || { echo "CASE deny-rules FAIL no reader file: $1"; return 1; }
  theirs="$(deny_patterns "$1" deny_path)"
  ours="$(deny_patterns "${BASH_SOURCE[0]}" never)"
  if [ -n "$theirs" ] && [ "$theirs" = "$ours" ]; then echo "CASE deny-rules PASS"; return 0; fi
  echo "CASE deny-rules FAIL the reader's deny_path and the builder's never() differ:"
  diff <(printf '%s\n' "$theirs") <(printf '%s\n' "$ours") || true
  return 1
}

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

# Entry types are read from the tarball itself: some hosts unpack a symlink as a plain copy.
unpack() {  # TARBALL DIR
  mkdir -p "$2"
  tar -tvzf "$1" > "$2.types" 2>/dev/null || { refuse "tarball cannot be read: ${1##*/}"; return 1; }
  if cut -c1 "$2.types" | grep -q '[^-d]'; then refuse "a link or device entry in ${1##*/}"; return 1; fi
  tar -xzf "$1" -C "$2" 2>/dev/null || { refuse "tarball cannot be read: ${1##*/}"; return 1; }
}

# Compare two unpacked trees. PREFIX is stripped from a path before the rules judge it. Sets CHANGED.
compare() {  # BASE_DIR PATCH_DIR PREFIX RULES LABEL WORK
  local t p q n=0
  entries "$1" "$6/a.$5" || { refuse "$5 base tree cannot be listed"; return 1; }
  entries "$2" "$6/b.$5" || { refuse "$5 patch tree cannot be listed"; return 1; }
  if ! cmp -s "$6/a.$5" "$6/b.$5"; then
    LC_ALL=C comm -3 "$6/a.$5" "$6/b.$5" | sed -n '1,20p'
    refuse "entries were added, removed or changed type ($5)"; return 1
  fi
  while IFS=' ' read -r t p; do
    case "$t" in
      d) continue ;;
      f) ;;
      *) refuse "not a regular file or directory: $p"; return 1 ;;
    esac
    cmp -s "$1/$p" "$2/$p" && continue
    q="${p#"$3"}"
    if never "$q" || also_never "$q"; then refuse "never patchable ($5): $q"; return 1; fi
    matches "$q" "$4" || { refuse "changed file is not in the allow list ($5): $q"; return 1; }
    echo "patched ($5): $q"
    n=$((n + 1))
  done < "$6/a.$5"
  CHANGED=$n
}

check() {  # BASE PATCH LIST WORK
  local w="$4" total
  load_rules "$3" || return 1
  unpack "$1" "$w/base" || return 1
  unpack "$2" "$w/patch" || return 1
  [ -f "$w/base/package/package.json" ] || { refuse "base tarball holds no package"; return 1; }
  compare "$w/base" "$w/patch" package/ "$RPKG" pkg "$w" || return 1
  total=$CHANGED
  [ "$total" -gt 0 ] || { refuse "the patch changes nothing"; return 1; }
  if [ -f "$w/base/package/$HARNESS" ] && ! cmp -s "$w/base/package/$HARNESS" "$w/patch/package/$HARNESS"; then
    unpack "$w/base/package/$HARNESS" "$w/hbase" || return 1
    unpack "$w/patch/package/$HARNESS" "$w/hpatch" || return 1
    compare "$w/hbase" "$w/hpatch" "" "$RLAID" laid "$w" || return 1
    [ "$CHANGED" -gt 0 ] || { refuse "the harness tarball was rewritten with no change inside"; return 1; }
    total=$((total + CHANGED))
  fi
  echo "OK: $total change(s)"
}

# The harness tarball is made from the BASE one: only files a "laid" rule allows and
# that differ in a fresh bake of the source ref are replaced, then the tarball, its .sha256 (the installer verifies
# it) and version.json are written again.
build_harness() {  # OUTDIR(package) SRC WORK
  local pkg="$1" src="$2" w="$3" p n=0 sha files ver
  unpack "$pkg/$HARNESS" "$w/hb" || return 1
  node "$src/wkappbot-code/bin/prepack.js" || { refuse "the source harness bake failed"; return 1; }
  [ -f "$src/wkappbot-code/$HARNESS" ] || { refuse "the source harness bake made no tarball"; return 1; }
  unpack "$src/wkappbot-code/$HARNESS" "$w/hf" || return 1
  (cd "$w/hb" && find . -type f) | sed 's|^\./||' > "$w/hb.files"
  while IFS= read -r p; do
    if ! never "$p" && matches "$p" "$RLAID"; then
      [ -f "$w/hf/$p" ] || { refuse "the source no longer bakes $p"; return 1; }
      cmp -s "$w/hf/$p" "$w/hb/$p" && continue
      cp "$w/hf/$p" "$w/hb/$p"
      n=$((n + 1))
    elif [ -f "$w/hf/$p" ] && ! cmp -s "$w/hf/$p" "$w/hb/$p"; then
      echo "NOTE left as published, not patchable (laid): $p"
    fi
  done < "$w/hb.files"
  # a new file would be missing from the patch: stop, except what a POSIX install never lays
  (cd "$w/hf" && find . -type f) | sed 's|^\./||' | { grep -v -E '\.(ps1|psm1|psd1)$|self-?test|(^|/)(corpus|fixtures?|golden)/|\.jsonl$' || true; } > "$w/hf.files"
  while IFS= read -r p; do
    [ -f "$w/hb/$p" ] && continue
    never "$p" && continue
    if matches "$p" "$RLAID"; then refuse "the source adds a file the base harness does not have: $p"; return 1; fi
  done < "$w/hf.files"
  echo "harness: $n file(s) replaced"
  [ "$n" -gt 0 ] || return 0
  files="$(sed -n 's/.*"files":\([0-9][0-9]*\).*/\1/p' "$pkg/harness/version.json")"
  ver="$(sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$pkg/package.json" | sed -n '1p')"
  [ -n "$files" ] && [ -n "$ver" ] || { refuse "the base version.json or package.json cannot be read"; return 1; }
  (cd "$pkg/harness" && tar -czf wk-harness-min.tar.gz -C "$w/hb" .)
  sha="$(sum256 "$pkg/$HARNESS")"
  printf '%s  wk-harness-min.tar.gz\n' "$sha" > "$pkg/$HARNESS.sha256"
  printf '{"version":"npm-%s-%s","sha256":"%s","built":"%s","files":%s}\n' "$ver" "${sha:0:12}" "$sha" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$files" > "$pkg/harness/version.json"
}

build() {  # BASE SRC OUT WORK
  local base="$1" src="$2" out="$3" w="$4" sdk scrub hits p n=0 list
  sdk="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  # the list and the deny rules are read from the source checkout the patch is built from
  list="$src/$LIST_IN_SOURCE"
  [ -f "$list" ] || { refuse "the source checkout has no patch reader allow list: nothing built"; return 1; }
  load_rules "$list" || return 1
  same_deny "$src/tools/wk-self-patch.sh" || return 1
  unpack "$base" "$w/out" || return 1
  mkdir -p "$w/stage"
  (cd "$w/out/package" && find . -type f) | sed 's|^\./||' > "$w/base.files"
  while IFS= read -r p; do
    case "$p" in harness/*) continue ;; esac
    if ! never "$p" && matches "$p" "$RPKG"; then
      [ -f "$src/wkappbot-code/$p" ] && [ ! -L "$src/wkappbot-code/$p" ] || { refuse "the source no longer has $p"; return 1; }
      mkdir -p "$w/stage/$(dirname "$p")"
      cp "$src/wkappbot-code/$p" "$w/stage/$p"
    fi
  done < "$w/base.files"
  (cd "$src/wkappbot-code" && find . -type f) | sed 's|^\./||' > "$w/src.files"
  while IFS= read -r p; do
    case "$p" in harness/*|node_modules/*) continue ;; esac
    [ -f "$w/out/package/$p" ] && continue
    never "$p" && continue
    if matches "$p" "$RPKG"; then refuse "the source adds a file the base package does not have: $p"; return 1; fi
  done < "$w/src.files"
  # the same scrub, mask and gate as the npm publish, on the files that come from the source
  scrub="$(sed -n "s/^SCRUB='\\(.*\\)'$/\\1/p" "$src/tools/wk-harness-min-copy.sh")"
  [ -n "$scrub" ] || { refuse "scrub pattern not found"; return 1; }
  hits="$( { grep -r -i -E -l -- "$scrub" "$w/stage" || true; } | wc -l)"
  [ "$((hits))" = 0 ] || { refuse "scrub gate failed: $((hits)) file(s)"; return 1; }
  python3 -I "$sdk/scripts/public-safety-mask.py" "$w/stage"
  bash "$sdk/scripts/public-safety-scan.sh" "$w/stage"
  (cd "$w/stage" && find . -type f) | sed 's|^\./||' > "$w/stage.files"
  while IFS= read -r p; do
    cmp -s "$w/stage/$p" "$w/out/package/$p" && continue
    cp "$w/stage/$p" "$w/out/package/$p"
    n=$((n + 1))
  done < "$w/stage.files"
  echo "package: $n file(s) replaced"
  if [ -n "$RLAID" ] && [ -f "$w/out/package/$HARNESS" ]; then build_harness "$w/out/package" "$src" "$w" || return 1; fi
  tar -czf "$out" -C "$w/out" package
  mkdir -p "$w/check"
  check "$base" "$out" "$list" "$w/check"
}

# Self-test: every row builds two small tarballs and asserts the exit code and the reason.
selftest() {
  local t ok=0 rows=0 n
  t="$(mktemp -d)"
  mkdir -p "$t/inner/tools" "$t/src/package/lib" "$t/src/package/harness"
  echo tool > "$t/inner/tools/wk-a.sh"
  echo guard > "$t/inner/tools/wkharness-x.sh"
  echo other > "$t/inner/tools/other.sh"
  tar -czf "$t/src/package/$HARNESS" -C "$t/inner" .
  echo sum > "$t/src/package/$HARNESS.sha256"
  echo readme > "$t/src/package/README.md"
  echo list > "$t/src/package/lib/a.js"
  for n in rmguard wk-self-patch install-x; do echo "$n" > "$t/src/package/lib/$n.js"; done
  echo '{"name":"x","dependencies":{}}' > "$t/src/package/package.json"
  printf '# rules\npkg lib/*.js\npkg %s  # inner\npkg %s.sha256\nlaid tools/wk*.sh\n' "$HARNESS" "$HARNESS" > "$t/list"
  printf 'pkg lib/*.js\npkg %s\nlaid tools/wk*.sh\n' "$HARNESS" > "$t/nosum"
  printf 'pkg *\nlaid *\n' > "$t/wide"
  printf 'pkg lib/*.js\nallow everything\n' > "$t/odd"
  : > "$t/nolist"
  tar -czf "$t/base.tgz" -C "$t/src" package

  # row NAME WANT_EXIT WANT_TEXT PATCH_TGZ LIST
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
  edit() { copy "$1"; echo changed > "$t/$1/package/$2"; pack "$1"; }
  inner() { copy "$1"; cp -R "$t/inner" "$t/$1/inner"; echo changed > "$t/$1/inner/$2"; tar -czf "$t/$1/package/$HARNESS" -C "$t/$1/inner" .; echo new > "$t/$1/package/$HARNESS.sha256"; pack "$1"; }

  edit good lib/a.js
  row "allow-listed change passes" 0 "OK: 1 change(s)" "$t/good.tgz" "$t/list"
  edit doc README.md
  row "unlisted change refused" 1 "not in the allow list" "$t/doc.tgz" "$t/list"
  edit guard lib/rmguard.js
  row "guard refused even when listed" 1 "never patchable" "$t/guard.tgz" "$t/wide"
  edit reader lib/wk-self-patch.js
  row "reader refused even when listed" 1 "never patchable" "$t/reader.tgz" "$t/wide"
  edit inst lib/install-x.js
  row "install file refused even when listed" 1 "never patchable" "$t/inst.tgz" "$t/wide"
  edit dep package.json
  row "package.json refused even when listed" 1 "never patchable" "$t/dep.tgz" "$t/wide"
  edit add lib/extra.js
  row "added file refused" 1 "added, removed or changed type" "$t/add.tgz" "$t/list"
  mkdir -p "$t/gone/package/lib"
  cp "$t/src/package/README.md" "$t/src/package/package.json" "$t/gone/package/"
  cp -R "$t/src/package/harness" "$t/gone/package/"
  echo new > "$t/gone/package/lib/a.js"; pack gone
  row "removed files refused" 1 "added, removed or changed type" "$t/gone.tgz" "$t/list"
  copy mods; mkdir -p "$t/mods/package/node_modules/y"; echo x > "$t/mods/package/node_modules/y/i.js"; pack mods
  row "node_modules refused" 1 "added, removed or changed type" "$t/mods.tgz" "$t/wide"
  copy same; pack same
  row "empty change refused" 1 "changes nothing" "$t/same.tgz" "$t/list"
  echo not-a-tarball > "$t/bad.tgz"
  row "unreadable tarball refused" 1 "cannot be read" "$t/bad.tgz" "$t/list"
  row "empty allow list refused" 1 "missing or empty" "$t/good.tgz" "$t/nolist"
  row "unknown line refused" 1 "unknown line" "$t/good.tgz" "$t/odd"
  inner tool tools/wk-a.sh
  row "allowed harness change passes" 0 "OK: 3 change(s)" "$t/tool.tgz" "$t/list"
  row "harness sum file not listed is refused" 1 "not in the allow list (pkg): $HARNESS.sha256" "$t/tool.tgz" "$t/nosum"
  inner hguard tools/wkharness-x.sh
  row "guard changed inside the harness refused" 1 "never patchable (laid)" "$t/hguard.tgz" "$t/list"
  inner hother tools/other.sh
  row "unlisted harness change refused" 1 "not in the allow list (laid)" "$t/hother.tgz" "$t/list"
  inner hadd tools/wk-new.sh
  row "added harness file refused" 1 "added, removed or changed type (laid)" "$t/hadd.tgz" "$t/list"

  # the deny comparison itself, on stand-in reader files (a build runs it on the real one)
  # deny_row NAME WANT_EXIT READER_FILE
  deny_row() {
    local got=0
    rows=$((rows + 1))
    same_deny "$3" > "$t/out" 2>&1 || got=$?
    if [ "$got" = "$2" ]; then ok=$((ok + 1)); echo "ok   $1"
    else echo "FAIL $1 (exit $got, want $2)"; cat "$t/out"; fi
  }
  { echo 'deny_path() {'; sed -n '/^never() {/,/^}/p' "$SELF" | sed 1d; } > "$t/reader-same"
  sed 's/|\*guard\*//' "$t/reader-same" > "$t/reader-less"
  sed 's/\*settings\*|/*settings*|*secret*|/' "$t/reader-same" > "$t/reader-more"
  echo 'no function here' > "$t/reader-none"
  deny_row "same deny patterns pass" 0 "$t/reader-same"
  deny_row "a reader that denies less is reported" 1 "$t/reader-less"
  deny_row "a reader that denies more is reported" 1 "$t/reader-more"
  deny_row "a reader without deny_path is reported" 1 "$t/reader-none"
  copy hsame; tar -czf "$t/hsame/package/$HARNESS" -C "$t/inner" tools; echo new > "$t/hsame/package/$HARNESS.sha256"; pack hsame
  row "rewritten harness with no change refused" 1 "no change inside" "$t/hsame.tgz" "$t/list"

  # The sum of a file whose path has a backslash is the plain sum (the text "x").
  n='a\b'; mkdir -p "$t/bs"
  if command -v cygpath >/dev/null 2>&1; then printf x > "$t/bs/f"; n="$(cygpath -w "$t/bs/f")"; else n="$t/bs/$n"; printf x > "$n"; fi
  rows=$((rows + 1))
  if [ "$(sum256 "$n")" = 2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881 ]; then ok=$((ok + 1)); echo "ok   sum of a path with a backslash"
  else echo "FAIL sum of a path with a backslash"; fi

  # An allowed file replaced by a symlink. A host that cannot make a symlink counts as a failed row.
  copy link
  if MSYS=winsymlinks:nativestrict ln -sf rmguard.js "$t/link/package/lib/a.js" && [ -L "$t/link/package/lib/a.js" ]; then
    pack link
    row "symlink for an allowed file refused" 1 "a link or device entry" "$t/link.tgz" "$t/list"
  else
    rows=$((rows + 1)); echo "FAIL symlink row: this host cannot make a symlink"
  fi

  echo "RESULT $ok/$rows"
  [ "$ok" = "$rows" ]
}

# Gate rows for the installed patch reader, against local folders (WK_PATCH_BASE). The reader exits 0 whatever
# it did, so every row asserts what it printed and its status file, never the exit code.
rows_gate() {
  local dist="$1" ver="$2" dest="${WK_HARNESS_DIR:-$HOME/.wk-harness}" reader pkg asset t p r out st sum zeros ok=0 n=0
  # a POSIX path: tar reads D:\dir as a host name
  dist="$(cd "$dist" && pwd)" || { echo "CASE patch-asset FAIL no folder $1"; return 1; }
  reader="$dest/tools/wk-self-patch.sh"
  [ -f "$reader" ] || { echo "CASE patch-reader FAIL no reader at $reader"; return 1; }
  pkg="${WK_PATCH_PKG:-$(npm root -g)/wkappbot-code}"
  asset="$(cd "$dist" && ls "wkappbot-code-$ver"-p*.tgz)" || { echo "CASE patch-asset FAIL none for $ver"; return 1; }
  sum="$(sum256 "$dist/$asset")"
  grep -qxF "$sum  $asset" "$dist/SHA256SUMS" || { echo "CASE patch-asset FAIL SHA256SUMS does not name $asset with its sum"; return 1; }
  t="$(mktemp -d)"; zeros="$(printf '%064d' 0)"
  mkdir -p "$t/bad" "$t/other" "$t/two" "$t/x"
  cp "$dist/$asset" "$t/bad/wkappbot-code-$ver-p1.tgz"; printf x >> "$t/bad/wkappbot-code-$ver-p1.tgz"
  echo "$zeros  wkappbot-code-$ver-p1.tgz" > "$t/bad/SHA256SUMS"
  cp "$dist/$asset" "$t/other/wkappbot-code-0.0.0-p9.tgz"
  echo "$sum  wkappbot-code-0.0.0-p9.tgz" > "$t/other/SHA256SUMS"
  for p in p2 p10; do
    cp "$dist/$asset" "$t/two/wkappbot-code-$ver-$p.tgz"
    echo "$sum  wkappbot-code-$ver-$p.tgz" >> "$t/two/SHA256SUMS"
  done
  apply() {
    # the reader looks at most once an hour: drop its stamp before every row
    rm -f "$dest/self-patch-checked"
    out="$(WK_PATCH_BASE="$t/$1" WK_FSU_PATCH=1 sh "$reader" apply 2>&1)" || out="$out [exit $?]"
    st="$(cat "$dest/self-patch-status" 2>/dev/null || true)"
  }
  verdict() {  # NAME RESULT (0 = as expected)
    n=$((n + 1))
    if [ "$2" = 0 ]; then ok=$((ok + 1)); echo "CASE $1 PASS"; else echo "CASE $1 FAIL status='$st' output='$out'"; fi
  }
  apply bad; r=0
  case "$out" in *"wkappbot-code $ver p1 REFUSED: sha256 does not match SHA256SUMS"*) ;; *) r=1 ;; esac
  [ "$st" = "refused: sha256 does not match SHA256SUMS" ] || r=1
  verdict patch-wrong-sum-refused "$r"
  # silent is what is expected here; the next row shows that the same reader and folders do apply
  apply other; r=0
  case "$out" in *"[self-patch]"*) r=1 ;; esac
  [ "$st" = "refused: sha256 does not match SHA256SUMS" ] || r=1
  verdict patch-other-version-ignored "$r"
  apply two; r=0
  case "$out" in *"wkappbot-code $ver p10 applied (was p0)"*) ;; *) r=1 ;; esac
  case "$out" in *"[self-patch] restart 1"*) ;; *) r=1 ;; esac
  [ "$st" = "applied p10" ] || r=1
  verdict patch-p10-over-p2-applied "$r"
  tar -xzf "$dist/$asset" -C "$t/x"
  r=0; out="$(diff -rq -x .patch-level -x node_modules "$t/x/package" "$pkg" 2>&1)" || r=1
  verdict patch-installed-bytes "$r"
  echo "RESULT $ok/$n"
  [ "$ok" = "$n" ]
}

SELF="${BASH_SOURCE[0]}"
case "${1:-}" in
  --build) build "$2" "$3" "$4" "$(mktemp -d)" ;;
  --rows) rows_gate "$2" "$3" ;;
  *) case "$#" in
       0) selftest ;;
       3) check "$1" "$2" "$3" "$(mktemp -d)" ;;
       *) echo "usage: code-patch-check.sh [BASE.tgz PATCH.tgz LIST | --build BASE.tgz SRC_ROOT OUT.tgz | --rows DIST VERSION]"; exit 1 ;;
     esac ;;
esac
