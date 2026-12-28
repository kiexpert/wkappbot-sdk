#!/usr/bin/env bash
# tap_until_gone <resource-id>: a tap sent while the activity is being relaunched reaches no window and is lost, so: at most
# 3 tries, each on a fresh snapshot, and a tap only while the button is still there (the Play check's rule). Prints the
# number of taps and succeeds when at least one was sent; the caller's next step still fails if the screen did not move.
# Sourced by android-appbot-mcp-check.sh (uses its tap_by_resid). Run alone it checks itself with stand-ins.
tap_until_gone() {
  local taps=0
  while [ "$taps" -lt 3 ]; do
    rm -f ui.xml
    adb shell rm -f /sdcard/ui.xml >/dev/null 2>&1 || true
    tap_by_resid "$1" || break
    taps=$((taps + 1))
    sleep 1
  done
  echo "NOTE: $1 was tapped $taps time(s)"
  [ "$taps" -gt 0 ]
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  set -eu
  cd "$(mktemp -d)"
  adb() { :; }
  sleep() { :; }
  # the button leaves the screen once NEEDED taps were sent
  tap_by_resid() { [ "$SENT" -lt "$NEEDED" ] && SENT=$((SENT + 1)); }
  row() { # row <what> <taps the screen needs> <taps wanted> <result wanted>
    SENT=0 NEEDED=$2
    local rc=0
    tap_until_gone x >/dev/null || rc=$?
    [ "$SENT" = "$3" ] && [ "$rc" = "$4" ] || { echo "FAIL: $1 (taps $SENT, result $rc)"; exit 1; }
    echo "PASS: $1"
  }
  row "one tap that lands" 1 1 0
  row "a lost tap is sent again" 2 2 0
  row "never more than three" 9 3 0
  row "no button, no tap" 0 0 1
fi
