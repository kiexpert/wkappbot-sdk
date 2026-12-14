#!/usr/bin/env bash
# Shared emulator navigation for the Guide's inline settings. Source this file.
guide_dump() {
  GUIDE_XML="${TMPDIR:-/tmp}/appbot-guide-$$.xml"
  rm -f "$GUIDE_XML"
  adb shell rm -f /sdcard/appbot-guide-qa.xml
  adb shell uiautomator dump /sdcard/appbot-guide-qa.xml >/dev/null 2>&1 &&
    adb pull /sdcard/appbot-guide-qa.xml "$GUIDE_XML" >/dev/null 2>&1
}

guide_location() {
  python3 - "$GUIDE_XML" "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
p, target = sys.argv[1:]
try:
    tree = ET.parse(p)
except (OSError, ET.ParseError):
    sys.exit(1)
for n in tree.iter("node"):
    if n.get("resource-id", "").split(":id/")[-1] != target:
        continue
    coords = list(map(int, re.findall(r"-?\d+", n.get("bounds", ""))))
    if len(coords) == 4 and coords[2] > coords[0] and coords[3] > coords[1]:
        x, y, r, b = coords
        state = (n.get("selected") or "false") if target == "home_advanced_toggle" else "n/a"
        print(state, (x + r) // 2, (y + b) // 2)
        sys.exit()
sys.exit(1)
PY
}

guide_swipe() {
  local sz w h x y1 y2
  sz="$(adb shell wm size | tr -d '\r' | sed -n 's/.*: \([0-9][0-9]*x[0-9][0-9]*\)$/\1/p' | tail -1)"
  [[ "$sz" == *x* ]] || return 1
  w="${sz%x*}"; h="${sz#*x}"; x=$((w / 2))
  y1=$((h * 80 / 100)); y2=$((h * 23 / 100))
  if [[ "$1" == up ]]; then adb shell input swipe "$x" "$y2" "$x" "$y1" 280; else adb shell input swipe "$x" "$y1" "$x" "$y2" 280; fi
}

guide_seek() {
  local id="$1" first="${2:-down}" other dir i
  if [[ "$first" == up ]]; then other=down; else other=up; fi
  for dir in "$first" "$other"; do
    for i in {1..8}; do
      if guide_dump && GUIDE_HIT="$(guide_location "$id")"; then return 0; fi
      guide_swipe "$dir" || return 1
    done
  done
  if guide_dump && GUIDE_HIT="$(guide_location "$id")"; then return 0; fi
  echo "FAIL: Guide control not visible: $id" >&2
  return 1
}

guide_tap() {
  local state x y
  guide_seek "$@" || return 1
  read -r state x y <<< "$GUIDE_HIT"
  adb shell input tap "$x" "$y"
}

guide_advanced_set() {
  local wanted="$1" state x y i
  guide_seek home_advanced_toggle up || return 1
  read -r state x y <<< "$GUIDE_HIT"
  [[ "$state" == "$wanted" ]] && return 0
  adb shell input tap "$x" "$y"
  for i in {1..5}; do
    if guide_dump && GUIDE_HIT="$(guide_location home_advanced_toggle)"; then
      read -r state x y <<< "$GUIDE_HIT"
      [[ "$state" != "$wanted" ]] || return 0
    fi
    sleep 0.3
  done
  echo "FAIL: Advanced disclosure did not reach selected=$wanted" >&2
  return 1
}

open_home_settings() {
  guide_advanced_set true && guide_seek settings_inline_start down
}

close_home_settings() {
  guide_advanced_set false || return 1
  local i
  for i in {1..4}; do guide_swipe up || return 1; done
}
