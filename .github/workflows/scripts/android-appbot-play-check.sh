#!/usr/bin/env bash
# Google Play build on an emulator: the prominent accessibility disclosure is the FIRST screen, before the first-run consent and before any
# accessibility settings intent; agreeing moves on to the normal consent screen. Installs the throwaway-signed play APK built by play-build.
# Stricter UI/focus handling by Dot (display-0 WindowManager/InputDispatcher cross-check, fresh valid UI snapshots only).
set -eu
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml emulator-play job"
  exit 0
fi
PKG=kr.kivilab.appbot
NS=kr.kivilab.appbot
APK="$(ls apk/*.apk | head -n 1)"
adb wait-for-device
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
tap_if_present() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 1
  coords="$(python3 - "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
want = sys.argv[1]
try:
    tree = ET.parse("ui.xml")
except Exception:
    sys.exit(1)
for n in tree.iter("node"):
    if (n.get("text") or "").strip().lower() == want.lower():
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2)
        break
PY
)"
  [ -n "$coords" ] || return 1
  adb shell input tap $coords
}
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb install -r "$APK"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
snapshot() {
  # Remove the previous device and host copies. Some UIAutomator failures leave
  # an old XML file behind and return zero; an absent file must not count as a pass.
  rm -f "$tmp/ui.xml"
  adb shell rm -f /sdcard/appbot-play-check.xml >/dev/null 2>&1 || return 2
  adb shell uiautomator dump /sdcard/appbot-play-check.xml >/dev/null 2>&1 || return 2
  adb pull /sdcard/appbot-play-check.xml "$tmp/ui.xml" >/dev/null 2>&1 || return 2
  [ -s "$tmp/ui.xml" ] || return 2
}

# (named ui_node, not node: it must not shadow the node binary for anything sourced later)
ui_node() {
  python3 - "$tmp/ui.xml" "$1" "${2:-exists}" <<'PY_UI'
import re, sys, xml.etree.ElementTree as ET
path, want, mode = sys.argv[1:]
try:
    root = ET.parse(path)
    if root.getroot().tag != "hierarchy" or not list(root.iter("node")):
        sys.exit(2)
except (OSError, ET.ParseError):
    sys.exit(2)
for row in root.iter("node"):
    if row.get("resource-id") != want:
        continue
    if mode == "coords":
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", row.get("bounds", ""))
        if not bounds or row.get("enabled") != "true" or row.get("package") != "kr.kivilab.appbot":
            sys.exit(2)
        l, t, r, b = map(int, bounds.groups())
        if not (l < r and t < b):
            sys.exit(2)
        print((l + r) // 2, (t + b) // 2)
    sys.exit(0)
sys.exit(1)
PY_UI
}

diagnostics() {
  echo "--- crash buffer"; adb logcat -b crash -d 2>/dev/null | tail -60
  echo "--- main buffer, app lines"; adb logcat -d 2>/dev/null | grep -E "kr\.kivilab|FATAL|ActivityTaskManager: (START|Displayed)|ActivityManager: (Start proc|Process)" | tail -40
  echo "--- package"; adb shell pm list packages | grep -i kivilab || true
  echo "--- resumed"; adb shell dumpsys activity activities | grep -E "topResumedActivity|mResumedActivity" | head -3
}

wait_node() {
  local id="$1" max="$2" i
  for ((i=0; i<max; i++)); do
    if snapshot && ui_node "$id"; then return 0; fi
    sleep 2
  done
  echo "FAIL: no fresh valid UI snapshot with $id" >&2
  diagnostics
  return 1
}

require_absent() {
  local rc=0
  ui_node "$1" || rc=$?
  if [ "$rc" -ne 1 ]; then
    echo "FAIL: $1 is present or the UI could not be parsed (status $rc)" >&2
    return 1
  fi
}

require_display0_appbot() {
  # Follow the same display-0 WindowManager/InputDispatcher proof as the main MCP QA.
  adb shell dumpsys window displays > "$tmp/wm.txt"
  adb shell dumpsys input > "$tmp/input.txt"
  python3 - "$tmp/wm.txt" "$tmp/input.txt" <<'PY_FOCUS'
import re, sys
from pathlib import Path
wm, inputs = [Path(p).read_text().splitlines() for p in sys.argv[1:]]
primary = False
windows = []
for line in wm:
    h = re.match(r"\s*Display: mDisplayId=(\d+)\b", line)
    if h:
        primary = h[1] == "0"
    if primary and re.match(r"\s*mCurrentFocus=", line):
        windows.append(line.split("=", 1)[1].strip())
focus = []
inside = False
for line in inputs:
    if re.match(r"\s*FocusedWindows:", line):
        inside = True
        continue
    if inside:
        row = re.match(r"\s*displayId=(\d+), name=(.*?)\s*$", line)
        if not row:
            inside = False
        elif row[1] == "0":
            focus.append(row[2])
if len(windows) != 1 or len(focus) != 1:
    sys.exit("FAIL: missing or ambiguous display-0 focus")
match = re.fullmatch(r"Window\{([0-9a-fA-F]+) u\d+ (kr\.kivilab\.appbot/(?:\.MainActivity|kr\.kivilab\.appbot\.MainActivity))\}", windows[0])
if not match or focus[0] != "'" + " ".join(match.groups()) + "'":
    sys.exit("FAIL: display-0 WindowManager and InputDispatcher do not agree on AppBot")
PY_FOCUS
}

adb shell am start -W --display 0 -n "$PKG/$NS.MainActivity"
sleep 5
dismiss_anr_and_relaunch
wait_node play_disclosure_title 20
require_absent consent_continue_button
require_display0_appbot || { diagnostics; exit 1; }
echo "PASS: the prominent accessibility disclosure is first and AppBot still owns display-0 focus"
# A tap sent while the activity is being relaunched reaches no window and is lost, so: at most 3 tries, each on a fresh
# snapshot, and never a tap once the disclosure is gone.
taps=0
for _ in 1 2 3; do
  if snapshot && coords="$(ui_node play_disclosure_agree coords)"; then
    read -r x y <<< "$coords"
    adb shell input tap "$x" "$y"
    taps=$((taps + 1))
  fi
  moved=0
  for _ in 1 2 3 4; do
    if snapshot && ui_node consent_continue_button; then moved=1; break; fi
    sleep 1
  done
  [ "$moved" = 0 ] || break
done
echo "NOTE: Agree was tapped $taps time(s)"
[ "$taps" -ge 1 ] || { echo "FAIL: valid Agree control missing"; diagnostics; exit 1; }
wait_node consent_continue_button 15
echo "PASS: agreeing on the disclosure leads to the normal first-run consent"
adb shell am force-stop "$PKG"
adb shell am start -W --display 0 -n "$PKG/$NS.MainActivity"
wait_node consent_continue_button 15
require_absent play_disclosure_title
require_display0_appbot || { diagnostics; exit 1; }
echo "PASS: the disclosure does not repeat after agreeing"
