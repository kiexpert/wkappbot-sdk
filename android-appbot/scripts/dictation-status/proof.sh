#!/usr/bin/env bash
# Usage: proof.sh STREAMDIR WHISPERDIR OUTDIR (no argument: offline self-check). Inside a disposable emulator only, started
# with -grpc 8554 -grpc-use-token and sound on. Polls the dictation_status MCP tool while test speech goes into the emulator
# microphone and AppBot is not in front, first with the owner's text switch off, then with it on.
# Nothing written here holds recognized words or audio: hashes, lengths and counts only.
# The shipped dictation path is wkhush acoustic only: the legacy external_asr_opt_in=true setting and the old model files
# are staged on purpose so the proof shows they are ignored (no external ASR engine, model, live text or counters).
set -euo pipefail
if [ $# -eq 0 ]; then echo "self-check ok: usage: proof.sh STREAMDIR WHISPERDIR OUTDIR"; exit 0; fi
S="$1"; G="$2"; OUT="$3"; mkdir -p "$OUT"
APP=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
E2E=android-appbot/scripts/dictation-real-guide-e2e
M="$S/model"
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
adb wait-for-device
# A failed run keeps the crash buffer: stack traces only, so a crash while dictation starts names its cause.
trap 'rc=$?; [ $rc = 0 ] || adb logcat -b crash -d > "$OUT/crash.txt" 2>/dev/null || true; exit $rc' EXIT
. .github/workflows/scripts/android-appbot-anr-guard.sh
anr_guard_settle
adb shell svc power stayon true
adb install --abi x86_64 -g -r android-appbot/app/build/outputs/apk/debug/app-debug.apk
put() { # local file, app-relative path
  adb push "$1" /data/local/tmp/wk-put >/dev/null
  adb shell "cat /data/local/tmp/wk-put | run-as $APP sh -c 'cat > $2'"
  test "$(adb shell run-as $APP sha256sum "$2" | cut -d' ' -f1)" = "$(sha256sum "$1" | cut -d' ' -f1)"
  adb shell rm /data/local/tmp/wk-put
}
adb shell run-as $APP mkdir -p no_backup/offline-models shared_prefs
for f in "$M"/{encoder-epoch-99-avg-1.int8.onnx,decoder-epoch-99-avg-1.int8.onnx,joiner-epoch-99-avg-1.int8.onnx,tokens.txt} "$G"/{whisper.bin,vad.bin}; do
  put "$f" "no_backup/offline-models/$(sha256sum "$f" | cut -d' ' -f1).model"
done
prefs() { # file name, XML body
  printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>%s</map>\n' "$2" > "$RUNNER_TEMP/wk-prefs.xml"
  put "$RUNNER_TEMP/wk-prefs.xml" "shared_prefs/$1.xml"
}
# Seen consent, no first-run Settings detour, and "start dictation when the app opens": the app's own start path does the rest.
prefs appbot '<boolean name="disclosure_shown" value="true" /><boolean name="first_setup_screen_opened" value="true" />'
discovery="$(python3 "$E2E/find_discovery.py" emulator-5554 2> "$OUT/discovery-counts.txt")"
proto_dir="${ANDROID_HOME:?}/emulator/lib"
protoc_include="$(python3 -c 'import pathlib,grpc_tools;print(pathlib.Path(grpc_tools.__file__).parent/"_proto")')"
mkdir -p "$RUNNER_TEMP/wk-emu-grpc"
python3 -m grpc_tools.protoc -I "$proto_dir" -I "$protoc_include" --python_out="$RUNNER_TEMP/wk-emu-grpc" --grpc_python_out="$RUNNER_TEMP/wk-emu-grpc" "$proto_dir/emulator_controller.proto"
export PYTHONPATH="$RUNNER_TEMP/wk-emu-grpc"
adb forward tcp:8765 tcp:8765
# One shipped track only: start_on_open plus the LEGACY external_asr_opt_in=true that must be ignored fail-closed.
# The old streaming/whisper model files above are staged on purpose and must stay unused (no live model, no engine).
prefs dictation_preferences '<boolean name="start_on_open" value="true" /><boolean name="external_asr_opt_in" value="true" />'
adb shell am start -W -n "$APP/$NS.MainActivity" >/dev/null
TOKEN="$(adb shell am broadcast -n "$APP/$NS.DebugTokenReceiver" | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
[ -n "$TOKEN" ] || { echo "FAIL: the debug build gave no client token"; exit 1; }
TOKEN="$TOKEN" python3 android-appbot/scripts/dictation-status/wkhush_only.py --out "$OUT"
adb shell am force-stop $APP
# The same shipped path while public test speech plays into the microphone: no live text, no external ASR,
# no sentence archive, and the native wkhush acoustic tracker still receives every frame.
run_phase() { # off|on
  adb shell am start -W -n "$APP/$NS.MainActivity" >/dev/null
  TOKEN="$(adb shell am broadcast -n "$APP/$NS.DebugTokenReceiver" | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
  [ -n "$TOKEN" ] || { echo "FAIL: the debug build gave no client token"; exit 1; }
  TOKEN="$TOKEN" python3 android-appbot/scripts/dictation-status/poll.py --phase "$1" --discovery "$discovery" --wavs "$M" --out "$OUT"
}
run_phase off
python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup
# The switch's stored state, as its lock-screen-verified toggle writes it (the toggle UI itself is not exercised here).
adb shell am force-stop $APP
prefs appbot_window_capture '<boolean name="enabled" value="true" /><long name="generation" value="1" />'
run_phase on
python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup
