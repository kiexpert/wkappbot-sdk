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
test_apks="${RUNNER_TEMP:?}/dictation-test-apks"
adb install -r "$test_apks/archive.apk"
adb shell pm list instrumentation | tr -d '\r' | grep -Fx \
  'instrumentation:kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationLocalGitInstrumentation (target=kr.kivilab.appbot.debug)'
archive_success=false
if adb shell am instrument -w -r kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationLocalGitInstrumentation | tee /tmp/wk-archive-proof.log &&
   archive_proof_result_ok /tmp/wk-archive-proof.log; then
  archive_success=true
fi
# Actual Guide screenshot uses only the fresh disposable archive test, not a live device.
visual="${RUNNER_TEMP:-/tmp}/dictation-multi-source-visual"
mkdir -p "$visual"
if ! adb exec-out run-as kr.kivilab.appbot.debug cat files/dictation-real-guide.png >"$visual/00-actual-guide-archive-only.png" 2>/dev/null ||
   ! python3 -c 'import sys; assert open(sys.argv[1], "rb").read(8) == b"\x89PNG\r\n\x1a\n"' "$visual/00-actual-guide-archive-only.png"; then
  rm -f "$visual/00-actual-guide-archive-only.png"
  archive_success=false
fi
if [[ "$archive_success" != true ]]; then
  echo "Archive proof failed; foreground component (no transcript content):"
  top_focus_line
  exit 1
fi
# Install only the second runner-specific test APK; production debug app stays installed.
adb install -r "$test_apks/visual.apk"
adb shell pm list instrumentation | tr -d '\r' | grep -Fx \
  'instrumentation:kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationMultiSourceVisualInstrumentation (target=kr.kivilab.appbot.debug)'
# A separate test-only instrument runs the actual renderer fixture; never reuse archive data.
visual_success=false
if adb shell am instrument -w -r kr.kivilab.appbot.debug.test/kr.kivilab.appbot.DictationMultiSourceVisualInstrumentation | tee /tmp/wk-multi-source-proof.log &&
awk '
  { sub(/\r$/, "", $0) }
  $0 == "PASS: three simultaneous synthetic speaker revisions and screenshot proof" { passes++ }
  $0 == "PASS: horizontal reading anchor and pending preparation cancellation proof" { uxpasses++ }
  $0 == "PASS: same-width compact Guide density and accessible stop proof" { densitypasses++ }
  $0 == "PASS: actual streaming lane one-line tail and reading anchor proof" { lanepasses++ }
  /FAIL: synthetic multi-source proof:|^INSTRUMENTATION_FAILED:|^onError:|^INSTRUMENTATION_RESULT: shortMsg=/ { failed=1 }
  /^INSTRUMENTATION_CODE:/ { codes++; if ($0 != "INSTRUMENTATION_CODE: -1") failed=1 }
  NF { last=$0 }
  END { exit !(passes==1 && uxpasses==1 && densitypasses==1 && lanepasses==1 && codes==1 && !failed && last=="INSTRUMENTATION_CODE: -1") }
' /tmp/wk-multi-source-proof.log; then
  visual_success=true
fi
# Only screenshots from the synthetic fixture are exported; never capture the archive UI.
visual="${RUNNER_TEMP:-/tmp}/dictation-multi-source-visual"
mkdir -p "$visual"
for png in 01-unassigned.png 02-provisional.png 03-reassigned.png \
    04-replay-initial.png 05-replay-independent.png 06-replay-confirmed.png \
    07-overlap-manual.png 07-horizontal-manual.png 08-horizontal-anchor-preserved.png 09-horizontal-follow-resumed.png \
    10-cancel-MODELS.png 10-cancel-CONNECTION.png 11-late-start-blocked.png \
    12-density-old-100.png 13-density-new-100.png 12-density-old-130.png 13-density-new-130.png \
    14-density-terminal-denied.png 14-density-terminal-mono.png \
    15-lane-short-100.png 16-lane-tail-100.png 17-lane-manual-100.png 18-lane-return-100.png \
    15-lane-short-130.png 16-lane-tail-130.png 17-lane-manual-130.png 18-lane-return-130.png \
    failure-manual.png failure-replay.png failure-follow-cancel.png failure-density.png failure-lane-scroll.png; do
  if adb exec-out run-as kr.kivilab.appbot.debug cat "files/dictation-multi-source-visual/$png" >"$visual/$png" 2>/dev/null &&
     python3 -c 'import sys; assert open(sys.argv[1], "rb").read(8) == b"\x89PNG\r\n\x1a\n"' "$visual/$png"; then
    continue
  fi
  rm -f "$visual/$png"
  if [[ "$visual_success" == true && "$png" != failure-* ]]; then
    echo "Required synthetic screenshot missing: $png" >&2
    exit 1
  fi
done
[[ "$visual_success" == true ]]
