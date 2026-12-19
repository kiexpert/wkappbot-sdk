#!/usr/bin/env bash
set -euo pipefail
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
test -f "$apk"
pkg=kr.kivilab.appbot.debug
expected_class=kr.kivilab.appbot.CaptionFixtureIme
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK root missing}}
aapt=$(find "$sdk/build-tools" -mindepth 2 -maxdepth 2 -name aapt -type f | sort -V | tail -n 1)
test -x "$aapt"
xml=$("$aapt" dump xmltree "$apk" AndroidManifest.xml)
grep -F "$expected_class" <<<"$xml"
grep -F 'android.permission.BIND_INPUT_METHOD' <<<"$xml"
grep -F 'android.view.InputMethod' <<<"$xml"
grep -F 'android.view.im' <<<"$xml"
"$aapt" list "$apk" | grep -F 'res/xml/caption_fixture_ime.xml'
normalize() {
  local component=$1 left right
  [[ $component == */* ]] || return 1
  left=${component%%/*}
  right=${component#*/}
  [[ $left == "$pkg" ]] || return 1
  if [[ $right == .* ]]; then right=$left$right; fi
  [[ $right == "$expected_class" ]]
}
adb install "$apk"
adb shell input keyevent 82
ime=''
for i in $(seq 1 20); do
  ime_list=$(adb shell ime list -a -s | tr -d '\r')
  while IFS= read -r component; do
    if normalize "$component"; then ime=$component; break; fi
  done <<<"$ime_list"
  [[ -z $ime ]] || break
  sleep 1
done
if [[ -z $ime ]]; then
  printf 'IME registry did not recognize exact fixture. Registry entries:\n%s\n' "$ime_list"
  adb shell cmd package query-services --brief -a android.view.InputMethod -p "$pkg" || true
  adb shell dumpsys package "$pkg" | grep -C 4 -F "$expected_class" || true
  adb logcat -d -t 500 -s InputMethodManagerService InputMethodInfo PackageManager || true
  exit 1
fi
printf 'Verified registered test IME: %s\n' "$ime"
adb shell ime enable "$ime"
adb shell ime set "$ime"
selected=$(adb shell settings get secure default_input_method | tr -d '\r')
normalize "$selected"
result="$(adb shell am instrument -w -r "$pkg/kr.kivilab.appbot.CaptionFixtureInstrumentation" 2>&1 | tr -d '\r')"
printf '%s\n' "$result"
if ! grep -Fx 'INSTRUMENTATION_RESULT: stream=Caption IME fixture passed.' <<<"$result" ||
   ! grep -Fx 'INSTRUMENTATION_CODE: -1' <<<"$result"; then
  adb shell dumpsys input_method | grep -E 'CaptionFixture|mCurMethodId|mSelectedMethodId|mCurFocusedWindow|mInputShown|mShowRequested|mCurClient' || true
  adb logcat -d -t 1000 -s CaptionFixture InputMethodManager InputMethodManagerService AndroidRuntime || true
  exit 1
fi
