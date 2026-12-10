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
  local width height coords
  read -r width height < <(adb shell wm size | tail -1 | sed -E 's/.* ([0-9]+)x([0-9]+).*/\1 \2/' | tr -d '\r')
  find_inspect() {
    local id="$1" direction="$2" coords
    for _ in {1..8}; do
      snapshot
      coords="$(location_for "$id")"
      if [[ -n "$coords" ]]; then adb shell input tap $coords; return 0; fi
      if [[ "$direction" == up ]]; then
        adb shell input swipe "$((width/2))" "$((height*3/4))" "$((width/2))" "$((height/3))" 250
      else
        adb shell input swipe "$((width/2))" "$((height/3))" "$((width/2))" "$((height*3/4))" 250
      fi
    done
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
      adb shell input swipe "$((width/2))" "$((height*3/4))" "$((width/2))" "$((height/3))" 250 >/dev/null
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
}
settings_opened=0
for attempt in {1..12}; do
  snapshot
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

button_tapped=0
for attempt in {1..8}; do
  snapshot
  coords="$(location_for guarded_core_version_button)"
  if [[ -n "$coords" ]]; then
    echo "Tapping the app's guarded version button"
    adb shell input tap $coords
    button_tapped=1
    break
  fi
  if [[ -z "$(location_for settings_back_button)" ]]; then
    sleep 1
    continue
  fi
  read -r width height < <(adb shell wm size | tail -1 | sed -E 's/.* ([0-9]+)x([0-9]+).*/\1 \2/' | tr -d '\r')
  adb shell input swipe "$((width/2))" "$((height*3/4))" "$((width/2))" "$((height/3))" 280
done
if [[ "$button_tapped" != 1 ]]; then
  all_ids
  echo "FAIL: guarded version button not visible in WKAppBot Settings"
  exit 1
fi
for attempt in {1..10}; do
  snapshot
  if python3 - "$ui" <<'PY'
import re, sys, xml.etree.ElementTree as ET
assert any(
    n.get("resource-id", "").split(":id/")[-1] == "guarded_core_version_result"
    and re.search(r"하네스 허용 · 코어 \d+[.]\d+[.]\d+", n.get("text", ""))
    for n in ET.parse(sys.argv[1]).iter("node")
)
PY
  then
    echo "PASS: exact install candidate used the normal Settings UI and read the live core after harness allow"
    if [[ "$pkg" == *.debug ]]; then verify_debug_inspector; fi
    exit 0
  fi
  sleep 1
done
all_ids
echo "FAIL: Settings did not return a guarded core version"
exit 1
