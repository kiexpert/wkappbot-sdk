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
    exit 0
  fi
  sleep 1
done
all_ids
echo "FAIL: Settings did not return a guarded core version"
exit 1
