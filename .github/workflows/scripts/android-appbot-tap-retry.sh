#!/usr/bin/env bash
# tap_until_gone <resource-id>: at most 3 taps, each on a fresh snapshot, and only
# while the exact button is present. Retry up to 3 failed snapshot reads, not a
# valid snapshot in which the button is absent. The next step still proves navigation.
# Sourced by android-appbot-mcp-check.sh (uses its tap_by_resid). Run alone for stand-ins.
fresh_ui_snapshot_valid() {
  python3 - <<'PY_UI_SNAPSHOT'
import sys
import xml.etree.ElementTree as ET
try:
    root = ET.parse("ui.xml").getroot()
    sys.exit(0 if root.tag == "hierarchy" and next(root.iter("node"), None) is not None else 1)
except (OSError, ET.ParseError):
    sys.exit(1)
PY_UI_SNAPSHOT
}

tap_until_gone() {
  local taps=0 invalid=0
  while [ "$taps" -lt 3 ]; do
    rm -f ui.xml
    adb shell rm -f /sdcard/ui.xml >/dev/null 2>&1 || true
    if tap_by_resid "$1"; then
      taps=$((taps + 1))
    elif fresh_ui_snapshot_valid; then
      break
    else
      invalid=$((invalid + 1))
      echo "NOTE: $1 fresh UI snapshot unavailable ($invalid/3)" >&2
      [ "$invalid" -lt 3 ] || break
    fi
    sleep 1
  done
  echo "NOTE: $1 was tapped $taps time(s)"
  [ "$taps" -gt 0 ]
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  set -eu
  work="$(mktemp -d)"
  trap 'rm -rf "$work"' EXIT
  cd "$work"
  adb() { :; }
  sleep() { :; }
  # Stand-ins for failed dumps or exact resource-id taps on valid fresh snapshots.
  tap_by_resid() {
    READS=$((READS + 1))
    if [ "$READS" -le "$BAD" ]; then
      case "$BAD_KIND" in
        malformed) printf '<hierarchy' > ui.xml ;;
        empty) printf '<hierarchy/>' > ui.xml ;;
      esac
      return 1
    fi
    if [ "$SENT" -lt "$NEEDED" ]; then
      printf '<hierarchy><node resource-id="x"/></hierarchy>' > ui.xml
      SENT=$((SENT + 1))
    else
      printf '<hierarchy><node resource-id="other"/></hierarchy>' > ui.xml
      return 1
    fi
  }
  row() { # row <what> <needed taps> <bad snapshots> <bad kind> <taps> <rc> <reads>
    SENT=0 READS=0 NEEDED=$2 BAD=$3 BAD_KIND=$4
    local rc=0
    tap_until_gone x >/dev/null 2>&1 || rc=$?
    [ "$SENT" = "$5" ] && [ "$rc" = "$6" ] && [ "$READS" = "$7" ] || {
      echo "FAIL: $1 (taps $SENT, result $rc, reads $READS)"; exit 1;
    }
    echo "PASS: $1"
  }
  row "one tap that lands" 1 0 missing 1 0 2
  row "a lost tap is sent again" 2 0 missing 2 0 3
  row "never more than three" 9 0 missing 3 0 3
  row "valid UI without button: no tap" 0 0 missing 0 1 1
  row "first snapshot missing, then one tap" 1 1 missing 1 0 3
  row "first snapshot malformed, then one tap" 1 1 malformed 1 0 3
  row "empty hierarchy, then one tap" 1 1 empty 1 0 3
  row "all snapshots missing: bounded fail" 1 9 missing 0 1 3
  row "all snapshots malformed: bounded fail" 1 9 malformed 0 1 3
  row "missing, then valid absent: no tap" 0 1 missing 0 1 2
fi
