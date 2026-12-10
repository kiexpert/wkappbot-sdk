#!/usr/bin/env bash
set -euo pipefail
pkg=kr.kivilab.appbot.runner
apk=android-local-runner/build/outputs/apk/debug/wkappbot-local-runner-debug.apk
adb install "$apk"
adb shell am start -W -n "$pkg/.RunnerActivity"
snapshot() {
  adb shell uiautomator dump /sdcard/window.xml >/dev/null
  adb exec-out cat /sdcard/window.xml > /tmp/wk-local-runner-ui.xml
}
tap_check() {
  snapshot
  read -r x y < <(python3 - <<'PY'
import re, xml.etree.ElementTree as ET
root = ET.parse('/tmp/wk-local-runner-ui.xml')
buttons = [n for n in root.iter('node') if n.get('resource-id','').endswith(':id/runner_smoke')]
assert len(buttons) == 1
x1,y1,x2,y2 = map(int, re.findall(r'\d+', buttons[0].get('bounds')))
print((x1+x2)//2, (y1+y2)//2)
PY
)
  adb shell input tap "$x" "$y"
}
wait_output() {
  local expected="$1"
  for i in {1..10}; do
    snapshot
    if grep -qF "$expected" /tmp/wk-local-runner-ui.xml &&
       grep -qF 'WK_LOCAL_RUNNER_READY' /tmp/wk-local-runner-ui.xml &&
       grep -qF 'kr.kivilab.appbot.runner/files/work' /tmp/wk-local-runner-ui.xml &&
       grep -qF '종료 코드 0' /tmp/wk-local-runner-ui.xml; then
      return 0
    fi
    sleep 1
  done
  cat /tmp/wk-local-runner-ui.xml
  return 1
}
snapshot
grep -qF '준비 전' /tmp/wk-local-runner-ui.xml
! adb shell run-as "$pkg" test -d files/work
tap_check
wait_output '첫 실행 준비 완료'
tap_check
wait_output '준비된 작업 폴더 재사용'
echo 'PASS: executable Android sh and Toybox, lazy private workspace, second-run reuse'
