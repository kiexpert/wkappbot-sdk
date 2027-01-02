#!/usr/bin/env bash
# npm-web-lane.sh -- may this version go to the web page although npm has not been approved yet?
# Prints web=true or web=false on stdout (a GITHUB_OUTPUT line), the reasons on stderr. Exit 0 either way.
# web=true only when scripts/npm-release-gate.sh passes every check with the approval taken as given (core and QA on
# every platform), the version is HIGHER than the one the page serves, and the core packages it pins are on npm already
# (this lane publishes none). An unreadable page version ships nothing.
# Env: VER, PAGES_VER, CORE_ON_NPM (true or not), and the gate's own RELEASE_CORE, KIH_CORE, QA_DIR, LEGS.
set -u

web_lane() {
  command -v wk_stopwatch_lap >/dev/null 2>&1 && wk_stopwatch_lap "npm-web-lane"
  local re='^[0-9]+\.[0-9]+\.[0-9]+$' list rc
  [[ "${VER:-}" =~ $re ]] || { echo "web lane: VER '${VER:-}' is not X.Y.Z" >&2; echo web=false; return; }
  [[ "${PAGES_VER:-}" =~ $re ]] || { echo "web lane: the page version is unknown ('${PAGES_VER:-}')" >&2; echo web=false; return; }
  if [ "$VER" = "$PAGES_VER" ] || [ "$(printf '%s\n%s\n' "$VER" "$PAGES_VER" | sort -V | tail -1)" != "$VER" ]; then
    echo "web lane: the page already serves $PAGES_VER, $VER is not newer" >&2; echo web=false; return
  fi
  if [ "${CORE_ON_NPM:-}" != true ]; then
    echo "web lane: a core package this version pins is not on npm yet, a page install would have no core" >&2; echo web=false; return
  fi
  list="$(mktemp)"; printf '%s\n' "$VER" > "$list"
  APPROVED_FILE="$list" bash "$(dirname "${BASH_SOURCE[0]}")/npm-release-gate.sh" >&2; rc=$?
  rm -f "$list"
  if [ "$rc" = 0 ]; then echo "web lane: $VER goes to the page only, npm still waits for its approval line" >&2; echo web=true
  else echo "web lane: a core or QA check refused $VER" >&2; echo web=false; fi
}

selftest() {
  local d t=0 ok=0 me="${BASH_SOURCE[0]}"
  d="$(mktemp -d)"
  local legs="linux-x64 osx-arm64 osx-x64 win-x64 win-x64-nopy" l
  for l in $legs; do printf 'version=1.2.18\ninstall=0\ndoctor_fail=0\nopencode=PASS\ne2e=success\npython=ok\n' > "$d/$l.txt"; done
  t1() { # name want VER PAGES_VER RELEASE_CORE [CORE_ON_NPM]
    local got; t=$((t+1))
    got="$(VER="$3" PAGES_VER="$4" RELEASE_CORE="$5" CORE_ON_NPM="${6-true}" KIH_CORE=7.14.0 QA_DIR="$d" LEGS="$legs" bash "$me" run 2>/dev/null)"
    if [ "$got" = "web=$2" ]; then ok=$((ok+1)); echo "PASS $1"; else echo "FAIL $1 (got $got)"; fi
  }
  t1 "green and newer goes to the page" true 1.2.18 1.2.17 7.14.0
  t1 "the page already serves it" false 1.2.18 1.2.18 7.14.0
  t1 "never a downgrade" false 1.2.18 1.2.19 7.14.0
  t1 "1.2.18 is newer than 1.2.9" true 1.2.18 1.2.9 7.14.0
  t1 "unknown page version ships nothing" false 1.2.18 none 7.14.0
  t1 "an older release core refuses" false 1.2.18 1.2.17 7.13.9
  t1 "QA of another version refuses" false 1.2.19 1.2.17 7.14.0
  t1 "a pinned core missing on npm refuses" false 1.2.18 1.2.17 7.14.0 false
  t1 "an unknown core state refuses" false 1.2.18 1.2.17 7.14.0 ""
  sed -i 's/^doctor_fail=0/doctor_fail=1/' "$d/win-x64.txt"
  t1 "one red QA leg refuses" false 1.2.18 1.2.17 7.14.0
  rm -rf "$d"
  echo "RESULT $ok/$t"; [ "$ok" = "$t" ]
}

case "${1:-}" in
  selftest) selftest ;;
  run) web_lane ;;
  *) if [ -z "${VER:-}" ]; then selftest; else web_lane; fi ;;
esac
