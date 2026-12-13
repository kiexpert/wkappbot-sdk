#!/usr/bin/env bash
# After a wkappbot-code publish: every wkappbot-core-<os>-<cpu> the CLI declares in optionalDependencies must be on the npm registry.
# A missing one fails (exit 1) and is named, UNLESS its name is listed in the allow file (.github/npm-core-allowed-missing.txt):
# then it is a ::warning:: with the file's reason. Nothing is unpublished here.
#
# Usage:
#   npm-core-registry-check.sh <optionalDependencies-json-file|-> <allow-file>   (real use; env NPM_CHECK_TRIES=6, NPM_CHECK_SLEEP=20)
#   npm-core-registry-check.sh --selftest                                        (stubbed npm, no network)
set -u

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
  echo "RESULT $pass/$((pass+fail))"
  rm -rf "$t"; [ "$fail" = 0 ]
}

case "${1:-}" in
  --selftest) selftest ;;
  "") echo "usage: $0 <optionalDependencies-json|-> <allow-file> | --selftest"; exit 2 ;;
  *) check "$1" "${2:-/dev/null}" ;;
esac
