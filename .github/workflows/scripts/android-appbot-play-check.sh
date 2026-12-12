#!/usr/bin/env bash
# Google Play build on an emulator: the prominent accessibility disclosure is the FIRST screen, before the first-run consent and before any
# accessibility settings intent; agreeing moves on to the normal consent screen. Installs the throwaway-signed play APK built by play-build.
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
dump_has() { # dump_has RESOURCE_ID -> 0 when the UI hierarchy has that resource-id
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 2
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 2
  python3 - "$1" <<'PY'
import sys, xml.etree.ElementTree as ET
want = sys.argv[1]
sys.exit(0 if any((n.get("resource-id") or "") == want for n in ET.parse("ui.xml").iter("node")) else 1)
PY
}
adb shell am start -W -n $PKG/$NS.MainActivity
sleep 5
dismiss_anr_and_relaunch
for i in $(seq 1 20); do dump_has play_disclosure_title && break; sleep 2; done
dump_has play_disclosure_title || {
  echo "FAIL: the disclosure screen is not shown first"
  echo "--- crash buffer"; adb logcat -b crash -d 2>/dev/null | tail -60
  echo "--- main buffer, app lines"; adb logcat -d 2>/dev/null | grep -E "kr\.kivilab|FATAL|ActivityTaskManager: (START|Displayed)|ActivityManager: (Start proc|Process)" | tail -40
  echo "--- package"; adb shell pm list packages | grep -i kivilab || true
  echo "--- resumed"; adb shell dumpsys activity activities | grep -E "topResumedActivity|mResumedActivity" | head -3
  exit 1
}
dump_has consent_continue_button && { echo "FAIL: the first-run consent came before the disclosure"; exit 1; }
echo "PASS: the prominent accessibility disclosure is the first screen of the play build"
# the accessibility settings intent must not open before agreeing: the app has no way to be asked, and the foreground stays AppBot
FOCUS="$(adb shell dumpsys window | tr -d '\r' | grep -m1 mCurrentFocus || true)"
echo "$FOCUS" | grep -q "$PKG" || { echo "FAIL: foreground is not the app before agreeing: $FOCUS"; exit 1; }
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1
COORDS="$(python3 - <<'PY'
import re, xml.etree.ElementTree as ET
for n in ET.parse("ui.xml").iter("node"):
    if (n.get("resource-id") or "") == "play_disclosure_agree":
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds"))); print((l + r) // 2, (t + b) // 2); break
PY
)"
[ -n "$COORDS" ] || { echo "FAIL: no agree button"; exit 1; }
adb shell input tap $COORDS
for i in $(seq 1 15); do dump_has consent_continue_button && break; sleep 2; done
dump_has consent_continue_button || { echo "FAIL: agreeing did not lead to the normal consent screen"; exit 1; }
echo "PASS: agreeing on the disclosure leads to the normal first-run consent"
# the choice persists: a relaunch goes straight past the disclosure
adb shell am force-stop $PKG
adb shell am start -n $PKG/$NS.MainActivity
sleep 4
dump_has play_disclosure_title && { echo "FAIL: the disclosure came back after agreeing"; exit 1; }
echo "PASS: the disclosure does not repeat after agreeing"
