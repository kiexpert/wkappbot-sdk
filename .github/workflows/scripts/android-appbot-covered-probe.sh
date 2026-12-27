#!/usr/bin/env bash
# Measures, on an emulator, which roads give an AccessibilityService the tree of a covered app. Inside emulator-runner only.
set -u
if ! command -v adb >/dev/null 2>&1; then echo "SKIP: no adb on PATH -- runs only inside android-appbot-covered.yml"; exit 0; fi
PKG=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
FIX=com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity
adb wait-for-device
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb install -r apk/app-debug.apk || exit 1
adb install -r apk/kakao-fixture-debug.apk || exit 1
enable_a11y() {
  adb shell settings delete secure enabled_accessibility_services >/dev/null
  sleep 1
  adb shell settings put secure enabled_accessibility_services "$PKG/$NS.AppBotA11yService"
  adb shell settings put secure accessibility_enabled 1
  sleep 4
}
probe() { echo "== probe $*"; adb shell am broadcast -n "$PKG/$NS.DebugCoveredProbeReceiver" "$@" | tail -1; }
front() { adb shell am start -W -n "$FIX" --es screen exact-tree >/dev/null; sleep 3; }
cover() { adb shell am start -W -a android.settings.SETTINGS >/dev/null; sleep 3; }
state() { echo "-- activity states ($1)"; adb shell dumpsys activity activities | tr -d '\r' | grep -E '^ *(\* )?(Hist +#|state=|mLastReportedConfiguration_never)|topResumedActivity|^Display #|state=[A-Z]+' | grep -E 'Display #|Hist|topResumed|state=' | head -40; }
reset() { adb shell am force-stop com.kakao.talk; adb shell am force-stop com.android.settings; adb shell input keyevent HOME; sleep 2; }
enable_a11y
adb shell run-as $PKG rm -f files/covered-probe.jsonl

# Baseline + road 4
reset; front; probe --es case hold; cover; probe --es case covered; state covered
# Road 1a: the app's own virtual display
reset; front; cover; probe --es case own-display; state own-display
# Road 1b: a system-owned secondary display (emulator console multidisplay, what a11y can see; overlay displays are ignored by it)
reset
adb emu multidisplay add 1 1080 1920 320 0
sleep 5
enable_a11y
DISP="$(adb shell dumpsys display | tr -d '\r' | python3 -c 'import re,sys; ids=sorted(set(int(i) for i in re.findall(r"mDisplayId=(\d+)",sys.stdin.read()))-{0}); print(ids[-1] if ids else -1)')"
echo "system secondary display id: $DISP"
front; cover; probe --es case system-display --ei display "$DISP"; state system-display
# same again when the target has no task yet
reset; cover; probe --es case system-display --ei display "$DISP"
adb emu multidisplay del 1; sleep 3
enable_a11y
# Road 2
reset; front; cover; probe --es case split-global; state split-global
reset; front; cover; probe --es case split-adjacent; state split-adjacent
reset; front; cover; probe --es case freeform-bounds; state freeform-bounds

echo "===== FINDINGS ====="
adb shell run-as $PKG cat files/covered-probe.jsonl
echo "===== platform refusals in logcat ====="
adb logcat -d | grep -E 'Permission Denial|not allowed to (launch|start)|launch.*display|BackgroundActivity|Background activity' | grep -iE 'appbot|kakao|wkprobe|display' | tail -30
adb shell run-as $PKG cat files/covered-probe.jsonl | grep -q '"case":"freeform-bounds","what":"after"' || { echo "FAIL: the probe did not finish"; exit 1; }
