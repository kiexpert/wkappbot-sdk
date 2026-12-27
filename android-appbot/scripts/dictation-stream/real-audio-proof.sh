#!/usr/bin/env bash
# Usage: real-audio-proof.sh STREAMDIR WHISPERDIR OUTDIR (no argument: offline self-check). Inside a disposable emulator only,
# started with -grpc 8554 -grpc-use-token and with sound on: installs the debug APK pair built with
# -PwkDictationRealAudioProofLibDir, pushes the pinned models, then real_audio_run.py feeds audio into the microphone.
# OUTDIR is uploaded and holds counts only; recognized text stays in a private directory on the runner.
set -euo pipefail
if [ $# -eq 0 ]; then echo "self-check ok: usage: real-audio-proof.sh STREAMDIR WHISPERDIR OUTDIR"; exit 0; fi
S="$1"; G="$2"; OUT="$3"; mkdir -p "$OUT"
APP=kr.kivilab.appbot.debug
E2E=android-appbot/scripts/dictation-real-guide-e2e
M="$S/model"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb wait-for-device
{
  echo "guest abilist: $(adb shell getprop ro.product.cpu.abilist | tr -d '\r'), API $(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "host: $(nproc) CPUs $(uname -m)"
} | tee "$OUT/device.txt"
# The x86_64 Whisper build needs these; without them it dies with an illegal instruction.
echo "guest SIMD flags: $(adb shell cat /proc/cpuinfo | tr ' \t\r' '\n\n\n' | grep -E '^(sse4_2|avx|avx2|fma|f16c|avx512f)$' | sort -u | tr '\n' ' ')" | tee -a "$OUT/device.txt"
for flag in avx2 fma f16c; do
  adb shell cat /proc/cpuinfo | grep -qw "$flag" || { echo "guest CPU lacks $flag" | tee -a "$OUT/device.txt"; exit 1; }
done
. .github/workflows/scripts/android-appbot-anr-guard.sh
anr_guard_settle
adb shell wm size 720x1600
adb shell wm density 280
adb shell svc power stayon true
adb shell svc wifi disable
adb shell svc data disable
adb install --abi x86_64 -g -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb install -g -r android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
echo "installed primaryCpuAbi: $(adb shell dumpsys package $APP | sed -n 's/^ *primaryCpuAbi=//p' | tr -d '\r')" | tee -a "$OUT/device.txt"
put() {
  adb push "$1" /data/local/tmp/wk-model >/dev/null
  adb shell "cat /data/local/tmp/wk-model | run-as $APP sh -c 'cat > $2'"
  test "$(adb shell run-as $APP sha256sum "$2" | cut -d' ' -f1)" = "$(sha256sum "$1" | cut -d' ' -f1)"
  adb shell rm /data/local/tmp/wk-model
}
adb shell run-as $APP mkdir -p no_backup/offline-models files/real-audio
for f in "$M"/{encoder-epoch-99-avg-1.int8.onnx,decoder-epoch-99-avg-1.int8.onnx,joiner-epoch-99-avg-1.int8.onnx,tokens.txt} "$G"/{whisper.bin,vad.bin}; do
  put "$f" "no_backup/offline-models/$(sha256sum "$f" | cut -d' ' -f1).model"
done
# Authenticated loopback gRPC microphone, as dictation-real-guide-e2e/run_e2e.sh does.
discovery="$(python3 "$E2E/find_discovery.py" emulator-5554 2> "$OUT/discovery-counts.txt")"
proto_dir="${ANDROID_HOME:?}/emulator/lib"
protoc_include="$(python3 -c 'import pathlib,grpc_tools;print(pathlib.Path(grpc_tools.__file__).parent/"_proto")')"
mkdir -p "$RUNNER_TEMP/wk-emu-grpc"
python3 -m grpc_tools.protoc -I "$proto_dir" -I "$protoc_include" --python_out="$RUNNER_TEMP/wk-emu-grpc" --grpc_python_out="$RUNNER_TEMP/wk-emu-grpc" "$proto_dir/emulator_controller.proto"
export PYTHONPATH="$RUNNER_TEMP/wk-emu-grpc"
condition=(--voice "${WK_VOICE:-espeak}" --form "${WK_FORM:-bare}")
# The bare espeak table with the human wavs is the reference run; other conditions play only their 140 rows.
if [ "${WK_VOICE:-espeak}/${WK_FORM:-bare}" != espeak/bare ]; then condition+=(--rowwavs "$RUNNER_TEMP/wk-row-wavs" --human 0); fi
python3 android-appbot/scripts/dictation-stream/real_audio_run.py --discovery "$discovery" --wavs "$M" --trans "$G/trans.txt" --out "$OUT" --work "$RUNNER_TEMP/wk-real-audio-private" --limit "${WK_ROWS:-140}" "${condition[@]}"
