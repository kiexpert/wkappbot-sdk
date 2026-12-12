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
all_ids() {
  python3 - "$ui" <<'PY'
import sys, xml.etree.ElementTree as ET
print(sorted({n.get("resource-id") for n in ET.parse(sys.argv[1]).iter("node") if n.get("resource-id")}))
PY
}
# The Inspector is a local debug-only app experiment. Release Settings are unaffected.
verify_debug_inspector() {
  local width height x
  read -r width height < <(adb shell wm size | tail -1 | sed -E 's/.* ([0-9]+)x([0-9]+).*/\1 \2/' | tr -d '\r')
  x="$((width*19/20))"
  # Scroll in the outer Settings gutter, not inside the selectable HTML viewport.
  inspect_swipe() {
    if [[ "$1" == up ]]; then
      adb shell input swipe "$x" "$((height*3/4))" "$x" "$((height/3))" 250
    else
      adb shell input swipe "$x" "$((height/3))" "$x" "$((height*3/4))" 250
    fi
  }
  find_inspect() {
    local id="$1" direction="$2" coords
    # Settings grew (Git, window capture, tabs...): scroll up to 24 times the asked way, then the opposite way, before giving up.
    local other=down; [[ "$direction" == down ]] && other=up
    for dir in "$direction" "$other"; do
      for _ in {1..24}; do
        snapshot
        coords="$(location_for "$id")"
        if [[ -n "$coords" ]]; then adb shell input tap $coords; return 0; fi
        inspect_swipe "$dir"
      done
    done
    echo "FAIL: Inspector control did not become visible: $id" >&2
    all_ids
    return 1
  }
  report_inspect() {
    local cap="$1"
    for _ in {1..9}; do
      snapshot
      if python3 - "$ui" "$cap" <<'INSPECT'
import re, sys, xml.etree.ElementTree as ET
nodes = ET.parse(sys.argv[1]).iter("node")
data = {n.get("resource-id", "").split(":id/")[-1]: n.get("text", "") for n in nodes}
html = data.get("window_inspect_html", "")
count = re.match(r"(\d+)바이트 · 생략 (\d+)개", data.get("window_inspect_report", ""))
assert count and 0 < int(count[1]) <= int(sys.argv[2]), data.get("window_inspect_report")
assert int(count[2]) > 0, count[0]
assert 'data-id="demo:id/save"' in html and 'data-rel="target"' in html and '<button ' in html, html[:250]
assert "권한 설명" in html and 'data-rel="keep"' in html, html[:250]
assert "REDACTED_LOCAL_FIXTURE" not in html
print(count[1])
INSPECT
      then return 0; fi
      inspect_swipe up >/dev/null
    done
    return 1
  }
  find_inspect window_inspect_lab_open up
  find_inspect window_inspect_run up
  local small large
  small="$(report_inspect 1200)"
  find_inspect window_inspect_wide down
  find_inspect window_inspect_run up
  large="$(report_inspect 4000)"
  (( large > small ))
  echo "PASS: native app Inspector UI retained exact target and keep terms at both UTF-8 budgets ($small, $large)"

  # Next, install the real secondary-window fixture in this disposable debug emulator.
  # The signed APK path never grants accessibility or runs this block.
  local fixture display old_service
  fixture="$(find android-appbot/kakao-fixture/build/outputs/apk/debug -maxdepth 1 -name '*.apk' -print -quit)"
  [[ -s "$fixture" ]]
  old_service="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
  adb install "$fixture" >/dev/null
  adb shell settings put secure enabled_accessibility_services "$pkg/kr.kivilab.appbot.AppBotA11yService"
  adb shell settings put secure accessibility_enabled 1
  adb shell settings put global overlay_display_devices "1024x768/240"
  sleep 3
  display="$(adb shell dumpsys display | tr -d '\r' | python3 -c '
import re,sys
ids=sorted(set(int(x) for x in re.findall(r"mDisplayId=(\d+)",sys.stdin.read()))-{0})
print(ids[-1] if ids else "")
')"
  [[ -n "$display" ]]
  adb shell am start --display "$display" -n com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity --es screen window-proof >/dev/null
  # Recreate the activity to reset the Settings/Inspector scroll state and the previous report.
  # Don't stop the package: its accessibility service needs to remain connected.
  adb shell am start -W -f 0x10008000 --display 0 -n "$pkg/kr.kivilab.appbot.MainActivity" >/dev/null
  sleep 2
  find_inspect home_settings_button up
  find_inspect window_inspect_lab_open up
  find_inspect window_inspect_load_windows up
  find_inspect window_inspect_window_com.kakao.talk up
  find_inspect window_inspect_target up
  adb shell input text "WKAppBot%swindow%sfixture%sready"
  adb shell input keyevent KEYCODE_BACK
  find_inspect window_inspect_run up
  local seen=""
  for _ in {1..9}; do
    snapshot
    if python3 - "$ui" <<'LIVEINSPECT'
import re, sys, xml.etree.ElementTree as ET
rows={n.get("resource-id","").split(":id/")[-1]: n.get("text","") for n in ET.parse(sys.argv[1]).iter("node")}
assert "선택한 실제 창" in rows.get("window_inspect_source","")
html=rows.get("window_inspect_html","")
match = re.search(r'<button\b([^>]*)>[^<]*WKAppBot window fixture ready[^<]*</button>', html)
assert match, html[:500]
attrs = match[1]
assert 'data-id="android:id/button1"' in attrs and 'data-rel="target"' in attrs, attrs
bounds = re.search(r'data-bounds="(-?\d+),(-?\d+),(-?\d+),(-?\d+)"', attrs)
assert bounds, attrs
left, top, right, bottom = map(int, bounds.groups())
assert 0 <= left < right <= 1024 and 0 <= top < bottom <= 768, bounds[0]
print("Exact fixture button bounds: " + bounds[0])
LIVEINSPECT
    then seen=1; break; fi
    inspect_swipe up
  done
  [[ "$seen" = 1 ]] || { echo "FAIL: app Inspector did not render its actual selected secondary window"; return 1; }
  echo "PASS: native app Inspector inspected the actual secondary-display window with the correct target and bounds"
  adb shell pm uninstall com.kakao.talk >/dev/null
  adb shell settings delete global overlay_display_devices
  if [[ "$old_service" = "null" || -z "$old_service" ]]; then
    adb shell settings delete secure enabled_accessibility_services
    adb shell settings put secure accessibility_enabled 0
  else
    adb shell settings put secure enabled_accessibility_services "$old_service"
  fi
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
  coords="$(location_for home_settings_button)"
  if [[ -n "$coords" ]]; then
    adb shell input tap $coords
    settings_opened=1
    break
  fi
  sleep 1
done
if [[ "$settings_opened" != 1 ]]; then
  all_ids
  echo "FAIL: normal WKAppBot home Settings button not visible"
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
    if [[ "$pkg" == *.debug ]]; then verify_debug_inspector; fi
    exit 0
  fi
  sleep 1
done
all_ids
echo "FAIL: Settings did not automatically show a guarded core version"
exit 1
