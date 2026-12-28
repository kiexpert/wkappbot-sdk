#!/usr/bin/env bash
set -euo pipefail
apk_dir="${1:?signed APK directory required}"
pkg="${2:-kr.kivilab.appbot}"
mapfile -t apks < <(find "$apk_dir" -maxdepth 1 -name '*.apk' -type f)
[[ "${#apks[@]}" == 1 ]]
apk="${apks[0]}"
printf 'Exact APK tested: '
sha256sum "$apk"
adb install -r "$apk"
# a slow emulator boot can park an "isn't responding" dialog on top of the app: settle the launcher first, as every other emulator check does
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb shell am start -W -n "$pkg/kr.kivilab.appbot.MainActivity"

ui="$(mktemp)"
trap 'rm -f "$ui"' EXIT
snapshot() {
  adb shell rm -f /sdcard/wkcore-qa.xml   # a failed dump must not leave the previous screen to be read again
  adb shell uiautomator dump /sdcard/wkcore-qa.xml >/dev/null
  adb exec-out cat /sdcard/wkcore-qa.xml > "$ui"
}
location_for() {
  python3 - "$ui" "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
for node in ET.parse(sys.argv[1]).iter("node"):
    ident = node.get("resource-id", "").split(":id/")[-1]
    if ident == sys.argv[2] and node.get("enabled", "true") == "true":
        l,t,r,b = map(int,re.findall(r"\d+",node.get("bounds")))
        if r > l and b > t:
            print((l+r)//2, (t+b)//2)
            break
PY
}
# Swipe up inside the app's own window (from the latest dump): this job's emulator runs the runner app beside AppBot, so the app is not full-screen.
app_swipe_up() {
  local sw sx sy1 sy2
  sw="$(python3 - "$ui" <<'PY'
import re, sys, xml.etree.ElementTree as ET
best = None
for n in ET.parse(sys.argv[1]).iter("node"):
    if (n.get("resource-id") or "") == "android:id/content":
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        best = ((l + r) // 2, t + (b - t) * 3 // 4, t + (b - t) // 4)
        break
print("%d %d %d" % best if best else "540 1700 700")
PY
)"
  read -r sx sy1 sy2 <<< "$sw"
  adb shell input swipe "$sx" "$sy1" "$sx" "$sy2" 400
}
all_ids() {
  python3 - "$ui" <<'PY'
import sys, xml.etree.ElementTree as ET
print(sorted({n.get("resource-id") for n in ET.parse(sys.argv[1]).iter("node") if n.get("resource-id")}))
PY
}
settings_opened=0
for attempt in {1..12}; do
  snapshot
  if [[ -n "$(location_for aerr_wait)" || -n "$(location_for aerr_close)" ]]; then
    echo "ANR dialog on the emulator: closing it and relaunching the app"
    anr_guard_close_dialogs
    adb shell am start -W -n "$pkg/kr.kivilab.appbot.MainActivity"
    continue
  fi
  coords="$(location_for consent_continue_button)"
  if [[ -n "$coords" ]]; then
    echo "Accepting the app's disclosure on the test emulator"
    adb shell input tap $coords
    # A real fresh install opens Android Accessibility Settings 600 ms after Continue.
    # Return to the launched app normally; do not grant permissions or use debug overrides.
    sleep 2
    adb shell am start -W -n "$pkg/kr.kivilab.appbot.MainActivity"
    continue
  fi
  coords="$(location_for home_advanced_toggle)"
  if [[ -n "$coords" ]]; then
    adb shell input tap $coords   # expands Home's 고급 설정 section (the old Settings screen, inline)
    settings_opened=1
    break
  fi
  # The 고급 설정 row can sit below the first screenful. This job's emulator runs the runner app beside AppBot, so the app window is not the whole
  # display: swipe inside the app's own content bounds (from the dump), never at fixed full-screen coordinates.
  swipe="$(python3 - "$ui" <<'PY'
import re, sys, xml.etree.ElementTree as ET
best = None
for n in ET.parse(sys.argv[1]).iter("node"):
    if (n.get("resource-id") or "") == "android:id/content":
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        best = ((l + r) // 2, t + (b - t) * 3 // 4, t + (b - t) // 4)
        break
print("%d %d %d" % best if best else "540 1700 700")
PY
)"
  echo "attempt $attempt: row not on screen yet; swipe in app window: $swipe; focus: $(adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -m1 mCurrentFocus || true)"
  read -r sx sy1 sy2 <<< "$swipe"
  adb shell input swipe "$sx" "$sy1" "$sx" "$sy2" 400
  sleep 1
done
if [[ "$settings_opened" != 1 ]]; then
  all_ids
  echo "FAIL: normal WKAppBot home 고급 설정 row not visible"
  exit 1
fi

# Read the guarded active core automatically through the production Settings UI.
for attempt in {1..10}; do
  snapshot
  if python3 - "$ui" <<'PY'
import re, sys, xml.etree.ElementTree as ET
nodes = {n.get("resource-id", "").split(":id/")[-1]: n for n in ET.parse(sys.argv[1]).iter("node")}
removed = {"guarded_core_version_button", "status_check_button", "status_copy_button"}
assert not removed.intersection(nodes)
version = nodes.get("core_versions_text")
assert version is not None and re.fullmatch(r"실행 중인 코어 [0-9]+(?:[.][0-9]+){2,3}", version.get("text", ""))
assert "core_check_button" in nodes
PY
  then
    echo "PASS: exact install candidate used the normal Settings UI and read the live core after harness allow, without a diagnostic button"
    exit 0
  fi
  app_swipe_up   # the core card may sit below the fold of the expanded Home list
  sleep 1
done
all_ids
echo "FAIL: Settings did not automatically show a guarded core version"
exit 1
