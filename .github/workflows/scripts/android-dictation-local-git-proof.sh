#!/usr/bin/env bash
# Fresh disposable emulator only; no microphone or network.
set -euo pipefail
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH; only run in archive emulator proof"
  exit 0
fi
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb shell svc wifi disable
adb shell svc data disable
adb install -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb install -r android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationLocalGitInstrumentation | tee /tmp/wk-archive-proof.log
grep -qF 'PASS: local archive owner confirmation, cancel, real Android JNI Git object reopen, duplicate, history, review-only, privacy' /tmp/wk-archive-proof.log
grep -q '^INSTRUMENTATION_CODE: -1' /tmp/wk-archive-proof.log
