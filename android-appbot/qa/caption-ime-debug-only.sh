#!/usr/bin/env bash
set -euo pipefail
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
test -f "$apk"
pkg=kr.kivilab.appbot.debug
ime=$pkg/kr.kivilab.appbot.CaptionFixtureIme
adb install "$apk"
adb shell input keyevent 82
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell ime enable "$ime"
adb shell ime set "$ime"
adb shell settings get secure default_input_method | tr -d '\r' | grep -Fx "$ime"
result="$(adb shell am instrument -w "$pkg/kr.kivilab.appbot.CaptionFixtureInstrumentation" 2>&1)"
printf '%s\n' "$result"
grep -F 'Caption IME fixture passed.' <<<"$result"
grep -F 'INSTRUMENTATION_CODE: -1' <<<"$result"
