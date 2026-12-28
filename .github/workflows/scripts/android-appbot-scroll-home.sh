#!/usr/bin/env bash
# scroll_home_top: bring the Home list to its top and prove it. A fixed number of swipes can stop short (a longer list, or a swipe
# that was swallowed), so: swipe until two dumps hold the same ids at the same places, then swipe once more from another start
# point and accept only if that dump is equal too. At most 20 swipes; prints one NOTE line; a list that never settles fails.
# Sourced by android-appbot-mcp-check.sh and android-appbot-core-check.sh. Run alone it checks itself with stand-ins.

# the screen as "id bounds" lines; empty when the dump failed
home_dump() {
  adb shell rm -f /sdcard/scroll.xml >/dev/null 2>&1 || true
  adb shell uiautomator dump /sdcard/scroll.xml >/dev/null 2>&1 || true
  adb shell cat /sdcard/scroll.xml 2>/dev/null | grep -o 'resource-id="[^"]\+"[^>]*bounds="[^"]*"' \
    | sed 's/^resource-id="\([^"]*\)".*bounds="\([^"]*\)"$/\1 \2/' || true
}

scroll_home_top() {
  local swipes=0 before="" now="" settled=0
  while [ "$swipes" -lt 20 ]; do
    adb shell input swipe 540 600 540 1800 200
    swipes=$((swipes + 1))
    sleep 1
    now="$(home_dump)"
    if [ -n "$now" ] && [ "$now" = "$before" ]; then
      adb shell input swipe 100 900 100 1900 200
      swipes=$((swipes + 1))
      sleep 1
      now="$(home_dump)"
      if [ "$now" = "$before" ]; then settled=1; break; fi
    fi
    before="$now"
  done
  echo "NOTE: scroll_home_top: $swipes swipes, on screen: $(printf '%s\n' "$now" | cut -d' ' -f1 | head -8 | tr '\n' ' ')" >&2
  if [ "$settled" = 0 ]; then
    echo "FAIL: the Home list did not settle at its top in $swipes swipes" >&2
    exit 1
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  set -eu
  work="$(mktemp -d)"
  sleep() { :; }
  # AT is how far below the top the list is; MODE says how the stand-in phone behaves
  adb() {
    case "$2 $3" in
      "input swipe")
        if [ "$MODE" = swallowed ] && [ "$4" = 540 ] && [ "$AT" = 2 ]; then return 0; fi
        if [ "$AT" -gt 0 ]; then AT=$((AT - 1)); fi
        echo "$AT" > "$work/at" ;;
      "cat /sdcard/scroll.xml")
        local shown; shown="$(cat "$work/at")"
        if [ "$MODE" = empty ]; then return 0; fi
        if [ "$MODE" = restless ]; then shown="$(($(cat "$work/n") + 1))"; echo "$shown" > "$work/n"; fi
        echo "<node resource-id=\"row_$shown\" bounds=\"[0,0][1,1]\"/>" ;;
    esac
    return 0
  }
  row() { # row <what> <mode> <start> <wanted result>
    local rc=0
    MODE=$2 AT=$3
    echo "$3" > "$work/at"; echo 0 > "$work/n"
    ( scroll_home_top && [ "$(cat "$work/at")" = 0 ] ) 2> "$work/err" || rc=$?
    [ "$rc" = "$4" ] || { cat "$work/err"; echo "FAIL: $1 (result $rc)"; exit 1; }
    echo "PASS: $1: $(head -1 "$work/err")"
  }
  row "settles at the top" plain 9 0
  row "a swipe swallowed at one point" swallowed 6 0
  row "a list that never settles ends at 20" restless 5 1
  row "empty dumps are no match" empty 5 1
fi
