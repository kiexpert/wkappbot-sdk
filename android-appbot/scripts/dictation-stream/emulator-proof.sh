#!/usr/bin/env bash
# Usage: emulator-proof.sh MODELDIR OUTDIR (no argument: offline self-check). Inside a disposable emulator only: installs the
# debug APK pair built with -PwkDictationStreamProofLibDir, pushes the model and wavs host-proof.sh fetched, runs the proof.
set -euo pipefail
if [ $# -eq 0 ]; then echo "self-check ok: usage: emulator-proof.sh MODELDIR OUTDIR"; exit 0; fi
M="$1"; OUT="$2"; mkdir -p "$OUT"
APP=kr.kivilab.appbot.debug
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb wait-for-device
. .github/workflows/scripts/android-appbot-anr-guard.sh
anr_guard_settle
adb shell svc wifi disable
adb shell svc data disable
adb install -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb install -r android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# put HOSTFILE APP_RELATIVE_PATH: into the app's private storage through run-as, digest checked on the device.
put() {
  adb push "$1" /data/local/tmp/wk-stream-file >/dev/null
  adb shell "cat /data/local/tmp/wk-stream-file | run-as $APP sh -c 'cat > $2'"
  test "$(adb shell run-as $APP sha256sum "$2" | cut -d' ' -f1)" = "$(sha256sum "$1" | cut -d' ' -f1)"
  adb shell rm /data/local/tmp/wk-stream-file
}
adb shell run-as $APP mkdir -p no_backup/offline-models files/dictation-stream-proof
# The app looks a model up by its pinned digest (DictationCanaryModels.stream); host-proof.sh already verified these files.
for f in encoder-epoch-99-avg-1.int8.onnx decoder-epoch-99-avg-1.int8.onnx joiner-epoch-99-avg-1.int8.onnx tokens.txt; do
  put "$M/$f" "no_backup/offline-models/$(sha256sum "$M/$f" | cut -d' ' -f1).model"
done
for f in "$M"/{0,1,2,3}.wav; do put "$f" "files/dictation-stream-proof/$(basename "$f")"; done
adb shell screenrecord --time-limit 180 --size 540x1200 /sdcard/wk-live-row.mp4 >/dev/null 2>&1 &
recorder=$!
adb shell am instrument -w -r $APP.test/kr.kivilab.appbot.DictationStreamLiveInstrumentation | tee "$OUT/instrument.log"
adb shell pkill -INT screenrecord || true
wait "$recorder" || true
adb pull /sdcard/wk-live-row.mp4 "$OUT/" || echo "no screen recording"
adb exec-out run-as $APP tar -C files/dictation-stream-proof/out -cf - . | tar -xf - -C "$OUT"
log="$(tr -d '\r' < "$OUT/instrument.log")"
grep -qx 'INSTRUMENTATION_CODE: -1' <<<"$log"
grep -qx 'PASS: live words arrived one by one in the real live row' <<<"$log"
if grep -q 'FAIL: live word proof:' <<<"$log"; then exit 1; fi
test "$(ls "$OUT"/*.png | wc -l)" -ge 3
