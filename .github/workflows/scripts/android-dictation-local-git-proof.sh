#!/usr/bin/env bash
# Fresh disposable emulator only; no microphone or network.
set -euo pipefail
# Exercise the status parser before the emulator proof; no test can pass from a print alone.
bash "$(dirname "$0")/android-dictation-local-git-result-test.sh"
source "$(dirname "$0")/android-dictation-local-git-result.sh"
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH; only run in archive emulator proof"
  exit 0
fi
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb wait-for-device
# Same existing disposable-emulator boot settling used by MCP and screenshot proofs.
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb shell svc wifi disable
adb shell svc data disable
adb install -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb install -r android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
if ! adb shell am instrument -w -r kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationLocalGitInstrumentation | tee /tmp/wk-archive-proof.log ||
   ! archive_proof_result_ok /tmp/wk-archive-proof.log; then
  echo "Archive proof failed; foreground component (no transcript content):"
  top_focus_line
  exit 1
fi
