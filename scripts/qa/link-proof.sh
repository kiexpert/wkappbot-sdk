#!/usr/bin/env bash
# link-proof.sh BIN -- wkappbot.exe and wkappbot-core.exe started through a symlink and through a hard link in another folder.
# Runs in Git Bash on a Windows runner. Every call has a time limit and writes to a file: a background Eye can hold a pipe open.
set -u
BIN="${1:?usage: link-proof.sh BIN}"
D="$(mktemp -d)"
if command -v cygpath >/dev/null 2>&1; then D="$(cygpath -m "$D")"; fi
pass=0; fail=0
ok() { echo "PASS $1"; pass=$((pass + 1)); }
no() { echo "FAIL $1"; head -10 "$D/log.txt"; fail=$((fail + 1)); }
run() { timeout 60 "$@" > "$D/log.txt" 2>&1; rc=$?; out="$(tr -d '\r' < "$D/log.txt")"; }
ver() { printf '%s\n' "$out" | grep -m1 -E '^wkappbot v[0-9]'; }
mkdir -p "$D/inst" "$D/sym" "$D/hard"
cp "$BIN/wkappbot.exe" "$BIN/wkappbot-core.exe" "$D/inst/"
echo qa > "$D/inst/.wkappbot-code-install"
node -e 'const fs=require("fs"),d=process.argv[1];for(const n of ["wkappbot.exe","wkappbot-core.exe"]){fs.symlinkSync(d+"/inst/"+n,d+"/sym/"+n,"file");fs.linkSync(d+"/inst/"+n,d+"/hard/"+n);}' "$D" || { echo "FAIL links could not be made"; exit 1; }

run "$D/inst/wkappbot-core.exe" --version; want="$(ver)"; echo "installed core: $want"
[ -n "$want" ] && ok "0 the installed core answers --version" || no "0 the installed core answers --version"
for k in sym hard; do
  for e in wkappbot-core wkappbot; do
    run "$D/$k/$e.exe" --version
    [ -n "$want" ] && [ "$(ver)" = "$want" ] && ok "$k $e --version" || no "$k $e --version (rc=$rc)"
  done
done
run "$D/inst/wkappbot.exe" ask gpt hi; base=$rc
for k in sym hard; do
  run "$D/$k/wkappbot.exe" ask gpt hi
  [ "$base" -ne 0 ] && [ "$base" -ne 124 ] && [ "$rc" = "$base" ] && ok "$k ask is refused like in the install (rc=$rc)" || no "$k ask is refused like in the install (rc=$rc, install rc=$base)"
done
for k in sym hard; do
  run "$D/$k/wkappbot-core.exe" file write "$D/$k.txt" --text "link proof $k"
  run "$D/$k/wkappbot-core.exe" file read "$D/$k.txt"
  case "$out" in *"link proof $k"*) ok "$k core file write and read" ;; *) no "$k core file write and read (rc=$rc)" ;; esac
done
extra="$(cd "$D" && ls -A sym hard | grep -v -E '^(sym:|hard:|)$|^wkappbot(-core)?\.exe$')"
printf '%s\n' "$extra" > "$D/log.txt"
[ -z "$extra" ] && ok "no data folder beside the links" || no "no data folder beside the links"
echo "install folder holds: $(ls -A "$D/inst" | tr '\n' ' ')"
echo "RESULT $pass/$((pass + fail))"
[ "$fail" -eq 0 ]
