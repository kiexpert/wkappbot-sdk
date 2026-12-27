#!/usr/bin/env bash
# Usage: stereo-proof.sh MODELDIR OUTDIR (no argument: offline self-check). Inside a disposable emulator started with
# -grpc 8554 -grpc-use-token and with sound on. MODELDIR is what dictation-stream/host-proof.sh fetched. Numbers only.
set -euo pipefail
if [ $# -eq 0 ]; then echo "self-check ok: usage: stereo-proof.sh MODELDIR OUTDIR"; exit 0; fi
M="$1"; OUT="$2"; mkdir -p "$OUT"
APP=kr.kivilab.appbot.debug
E2E=android-appbot/scripts/dictation-real-guide-e2e
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb wait-for-device
. .github/workflows/scripts/android-appbot-anr-guard.sh
anr_guard_settle
adb shell svc power stayon true
adb shell svc wifi disable
adb shell svc data disable
adb install -g -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb install -g -r android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
put() {
  adb push "$1" /data/local/tmp/wk-stereo >/dev/null
  adb shell "cat /data/local/tmp/wk-stereo | run-as $APP sh -c 'cat > $2'"
  test "$(adb shell run-as $APP sha256sum "$2" | cut -d' ' -f1)" = "$(sha256sum "$1" | cut -d' ' -f1)"
  adb shell rm /data/local/tmp/wk-stereo
}
adb shell run-as $APP mkdir -p no_backup/offline-models files/stereo-proof
for f in encoder-epoch-99-avg-1.int8.onnx decoder-epoch-99-avg-1.int8.onnx joiner-epoch-99-avg-1.int8.onnx tokens.txt; do
  put "$M/$f" "no_backup/offline-models/$(sha256sum "$M/$f" | cut -d' ' -f1).model"
done
for f in 0 1 2; do put "$M/$f.wav" "files/stereo-proof/$f.wav"; done
discovery="$(python3 "$E2E/find_discovery.py" emulator-5554 2> "$OUT/discovery-counts.txt")" || { cat "$OUT/discovery-counts.txt"; exit 1; }
proto_dir="${ANDROID_HOME:?}/emulator/lib"
protoc_include="$(python3 -c 'import pathlib,grpc_tools;print(pathlib.Path(grpc_tools.__file__).parent/"_proto")')"
mkdir -p "$RUNNER_TEMP/wk-emu-grpc"
python3 -m grpc_tools.protoc -I "$proto_dir" -I "$protoc_include" --python_out="$RUNNER_TEMP/wk-emu-grpc" --grpc_python_out="$RUNNER_TEMP/wk-emu-grpc" "$proto_dir/emulator_controller.proto"
PYTHONPATH="$RUNNER_TEMP/wk-emu-grpc" python3 android-appbot/scripts/dictation-stereo/inject_stereo.py --serial emulator-5554 --discovery "$discovery" > "$OUT/inject.log" 2>&1 &
injector=$!
trap 'kill "$injector" 2>/dev/null || true' EXIT
adb shell am instrument -w -r $APP.test/kr.kivilab.appbot.DictationStereoProofInstrumentation | tr -d '\r' > "$OUT/instrument.log" || true
{ grep -E '^(start|mic|lanes|PASS|FAIL|RESULT)' "$OUT/instrument.log" || echo "FAIL: the instrumentation reported nothing"; } | awk '!seen[$0]++' | tee "$OUT/numbers.txt"
# Why it stopped, if it did: the instrumentation verdict and crash frames only, never exception messages.
if ! grep -q '^RESULT ' "$OUT/numbers.txt"; then
  grep -E '^INSTRUMENTATION_(CODE|RESULT: shortMsg)|^INSTRUMENTATION_FAILED' "$OUT/instrument.log" || head -c 600 "$OUT/instrument.log"
  adb logcat -b crash -d | grep -oE '([a-zA-Z_.]+(Exception|Error))|at [A-Za-z0-9_.$]+\([A-Za-z0-9_.:]*\)' | head -30 || true
fi
echo "injector: $(sort "$OUT/inject.log" | uniq -c | tr '\n' ' ')" | tee -a "$OUT/numbers.txt"
grep -qx 'RESULT failures=0' "$OUT/numbers.txt"
