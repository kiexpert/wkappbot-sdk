#!/usr/bin/env bash
set -euo pipefail
if ! command -v adb >/dev/null; then
  echo 'SKIP: requires a disposable Android test emulator'
  exit 0
fi
pkg=kr.kivilab.appbot.debug
test_pkg="$pkg.test"
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
test_apk=android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
fixture=no_backup/embedded-git-pilot
[[ -f "$apk" && -f "$test_apk" && -d out-git/fixture/.git ]]
adb install -r "$apk"
adb install -r "$test_apk"
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell "run-as $pkg mkdir -p $fixture"
tar -C out-git -cf - fixture | adb shell -T "run-as $pkg tar -xf - -C $fixture"
snapshot() {
  adb shell "run-as $pkg sh -c 'cd $fixture && find fixture -type f -print | sort | xargs sha256sum'" | tr -d '\r'
}
before="$(snapshot)"
[[ "$before" == *"fixture/.git/index"* ]]
out="$(adb shell am instrument -w -r "$test_pkg/kr.kivilab.appbot.EmbeddedGitInstrumentation" | tr -d '\r')"
printf '%s\n' "$out"
grep -Fq 'PASS: authenticated WKAppBot git status/log/diff used JNI' <<< "$out"
grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$out"
after="$(snapshot)"
if [[ "$after" != "$before" ]]; then
  echo 'FAIL: app-private fixture contents changed after MCP Git calls' >&2
  exit 1
fi
echo 'PASS: app-private fixture remained byte-identical after all MCP Git calls'
