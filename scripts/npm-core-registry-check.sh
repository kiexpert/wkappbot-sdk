#!/usr/bin/env bash
# After a wkappbot-code publish: every wkappbot-core-<os>-<cpu> the CLI declares in optionalDependencies must be on the npm registry.
# A missing one fails (exit 1) and is named, UNLESS its name is listed in the allow file (.github/npm-core-allowed-missing.txt):
# then it is a ::warning:: with the file's reason. Nothing is unpublished here.
#
# Before a publish (--versions): the core packages are LABELLED with the pins in optionalDependencies, while their bytes
# come from the SDK releases/latest at build time. It refuses (exit 1) unless all name one version:
#   pins    : every wkappbot-core-* entry is one exact X.Y.Z, the same for all
#   release : the tag the assets were downloaded from is vX.Y.Z-sdk
#   binary  : the downloaded linux-x64 binary (the one this runner can run) answers --version with X.Y.Z
# Anything missing or unreadable refuses.
#
# Usage:
#   npm-core-registry-check.sh <optionalDependencies-json-file|-> <allow-file>   (real use; env NPM_CHECK_TRIES=6, NPM_CHECK_SLEEP=20)
#   npm-core-registry-check.sh --versions PACKAGE_JSON RELEASE_TAG wkappbot-linux-x64.xz
#   npm-core-registry-check.sh --selftest                                        (stubbed npm and binaries, no network)
set -u

refuse() { echo "CORE VERSION REFUSE: $*"; return 1; }

versions() {
  [ $# -eq 3 ] || { refuse "want PACKAGE_JSON RELEASE_TAG BINARY_XZ"; return 1; }
  local pkg="$1" tag="$2" xzfile="$3" pin tmp out=""
  pin="$(node -e '
    const o = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")).optionalDependencies || {};
    const v = [...new Set(Object.entries(o).filter(([k]) => k.startsWith("wkappbot-core-")).map(([, x]) => String(x)))];
    if (v.length !== 1 || !/^[0-9]+\.[0-9]+\.[0-9]+$/.test(v[0])) { console.error("core pins: " + (v.join(",") || "none")); process.exit(1); }
    process.stdout.write(v[0]);' "$pkg")" || { refuse "the wkappbot-core-* pins of $pkg are not one exact X.Y.Z"; return 1; }
  [[ $tag =~ ^v([0-9]+\.[0-9]+\.[0-9]+)-sdk$ ]] || { refuse "release tag '$tag' is not vX.Y.Z-sdk"; return 1; }
  [ "${BASH_REMATCH[1]}" = "$pin" ] || { refuse "the binaries come from release $tag, the pins say $pin"; return 1; }
  [ -s "$xzfile" ] || { refuse "no linux-x64 binary at $xzfile"; return 1; }
  tmp="$(mktemp -d)" || { refuse "no scratch folder"; return 1; }
  if xz -dc "$xzfile" > "$tmp/core" && chmod +x "$tmp/core"; then out="$(timeout 60 "$tmp/core" --version 2>&1 | tr -d '\r' | grep -m1 -E '^wkappbot v')"; fi
  rm -rf "$tmp"
  [[ $out =~ ^wkappbot\ v([0-9]+\.[0-9]+\.[0-9]+)([[:space:]]|$) ]] || { refuse "the linux-x64 binary prints no 'wkappbot vX.Y.Z'"; return 1; }
  [ "${BASH_REMATCH[1]}" = "$pin" ] || { refuse "the linux-x64 binary is ${BASH_REMATCH[1]}, the pins say $pin"; return 1; }
  echo "CORE VERSION OK: pins, release $tag and the linux-x64 binary are all $pin"
}

check() {
  local deps="$1" allow="$2" pairs p name ver ok i missing=0 warned=0 reason
  pairs="$(node -e '
    const o=JSON.parse(require("fs").readFileSync(process.argv[1]==="-"?0:process.argv[1],"utf8"));
    const d=o.optionalDependencies||o;
    console.log(Object.entries(d).filter(([k])=>k.startsWith("wkappbot-core-")).map(([k,v])=>k+"@"+String(v).replace(/^[^0-9]/,"")).join(" "));' "$deps")" || { echo "ERROR: cannot read the optionalDependencies"; return 2; }
  [ -n "$pairs" ] || { echo "no declared core packages: nothing to check"; return 0; }
  for p in $pairs; do
    name="${p%@*}"; ver="${p##*@}"; ok=0
    for i in $(seq 1 "${NPM_CHECK_TRIES:-6}"); do
      if npm view "$p" version --prefer-online >/dev/null 2>&1; then ok=1; break; fi
      sleep "${NPM_CHECK_SLEEP:-20}"
    done
    if [ "$ok" = 1 ]; then echo "REGISTRY OK $p"; continue; fi
    reason="$(grep -v '^[[:space:]]*#' "$allow" 2>/dev/null | awk -v n="$name" '$1==n {sub(/^[^ ]+ */,""); print; exit}')"
    if grep -v '^[[:space:]]*#' "$allow" 2>/dev/null | awk '{print $1}' | grep -qx "$name"; then
      echo "::warning::core package $p is missing from the npm registry (allowed: ${reason:-no reason given})"
      echo "REGISTRY MISSING-ALLOWED $p"; warned=$((warned+1))
    else
      echo "::error::core package $p is missing from the npm registry"
      echo "REGISTRY MISSING $p"; missing=$((missing+1))
    fi
  done
  echo "core check: missing=$missing allowed-missing=$warned"
  [ "$missing" = 0 ]
}

selftest() {
  local t pass=0 fail=0 allow reg
  t="$(mktemp -d)"; allow="$t/allow.txt"; reg="$t/registry.txt"
  mkdir -p "$t/bin"
  # stub npm: `npm view <name@ver> version ...` succeeds when the line is in $reg
  printf '#!/usr/bin/env bash\ngrep -qx "$2" "%s"\n' "$reg" > "$t/bin/npm"; chmod +x "$t/bin/npm"
  export PATH="$t/bin:$PATH" NPM_CHECK_TRIES=1 NPM_CHECK_SLEEP=0
  run() { local name="$1" want="$2" out rc; out="$(check "$t/deps.json" "$allow" 2>&1)"; rc=$?
    if [ "$rc" = "$want" ]; then pass=$((pass+1)); echo "PASS $name (rc=$rc)"; else fail=$((fail+1)); echo "FAIL $name (rc=$rc, want $want)"; echo "$out" | sed 's/^/    /'; fi; echo "$out" > "$t/last"; }
  printf '{"optionalDependencies":{"wkappbot-core-a":"7.1.0","wkappbot-core-b":"^7.1.0","other":"1.0.0"}}' > "$t/deps.json"
  printf 'wkappbot-core-a@7.1.0\nwkappbot-core-b@7.1.0\n' > "$reg"; : > "$allow"
  run "all declared cores present" 0
  printf 'wkappbot-core-a@7.1.0\n' > "$reg"
  run "one core missing, no allow file entry: fails" 1
  grep -q 'REGISTRY MISSING wkappbot-core-b@7.1.0' "$t/last" && { pass=$((pass+1)); echo "PASS missing core is named"; } || { fail=$((fail+1)); echo "FAIL missing core is not named"; }
  printf '# comment\nwkappbot-core-b spam detection, owner route pending\n' > "$allow"
  run "missing core on the allow list: warning, passes" 0
  grep -q '::warning::core package wkappbot-core-b@7.1.0 is missing .*spam detection, owner route pending' "$t/last" && { pass=$((pass+1)); echo "PASS warning carries the reason"; } || { fail=$((fail+1)); echo "FAIL warning text"; }
  printf 'wkappbot-core-b only\n' > "$allow"; : > "$reg"
  run "a different core missing as well: still fails" 1
  printf '# only a comment mentioning wkappbot-core-a\n' > "$allow"; printf 'wkappbot-core-b@7.1.0\n' > "$reg"
  run "a name inside a comment does not allow it" 1
  printf '{"optionalDependencies":{"other":"1.0.0"}}' > "$t/deps.json"
  run "no declared core packages" 0
  pkg() { printf '{"optionalDependencies":{%s}}' "$2" > "$t/$1.json"; }
  bin() { printf '#!/bin/sh\necho "%s"\n' "$2" | xz -c > "$t/$1.xz"; }
  pkg good '"wkappbot-core-linux-x64":"7.1.2","wkappbot-core-win32-x64":"7.1.2","other":"1.0.0"'
  pkg split '"wkappbot-core-linux-x64":"7.1.2","wkappbot-core-win32-x64":"7.1.3"'
  pkg range '"wkappbot-core-linux-x64":"^7.1.2"'
  pkg none '"other":"1.0.0"'
  bin good 'wkappbot v7.1.2 (linux-x64)'
  bin other 'wkappbot v7.1.3 (linux-x64)'
  bin mute 'hello'
  ver() {   # NAME WANT_RC PKG TAG BIN
    local out rc
    out="$(versions "$t/$3.json" "$4" "$t/$5.xz" 2>&1)"; rc=$?
    if [ "$rc" = "$2" ]; then pass=$((pass+1)); echo "PASS $1 (rc=$rc)"; else fail=$((fail+1)); echo "FAIL $1 (rc=$rc, want $2)"; echo "$out" | sed 's/^/    /'; fi
  }
  ver "versions green: pins, release and binary agree" 0 good v7.1.2-sdk good
  ver "versions red: the release is newer than the pins" 1 good v7.1.3-sdk good
  ver "versions red: the binary is another version" 1 good v7.1.2-sdk other
  ver "versions red: no release tag" 1 good "" good
  ver "versions red: unreadable release tag" 1 good latest good
  ver "versions red: the binary prints no version" 1 good v7.1.2-sdk mute
  ver "versions red: no binary" 1 good v7.1.2-sdk absent
  ver "versions red: pins disagree" 1 split v7.1.2-sdk good
  ver "versions red: a range is no exact pin" 1 range v7.1.2-sdk good
  ver "versions red: no core pins" 1 none v7.1.2-sdk good
  ver "versions red: no package.json" 1 absent v7.1.2-sdk good
  echo "RESULT $pass/$((pass+fail))"
  rm -rf "$t"; [ "$fail" = 0 ]
}

# The script self-test job runs every changed script with no argument: there that means "test yourself".
if [ $# -eq 0 ] && [ "${GITHUB_ACTIONS:-}" = true ]; then selftest; exit $?; fi
case "${1:-}" in
  --selftest) selftest ;;
  --versions) shift; versions "$@" ;;
  "") echo "usage: $0 <optionalDependencies-json|-> <allow-file> | --selftest"; exit 2 ;;
  *) check "$1" "${2:-/dev/null}" ;;
esac
