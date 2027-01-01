#!/usr/bin/env bash
# Usage: proof.sh STREAMDIR WHISPERDIR OUTDIR (no argument: offline self-check). Inside a disposable emulator only, started
# with -grpc 8554 -grpc-use-token and sound on. Polls the dictation_status MCP tool while test speech goes into the emulator
# microphone and AppBot is not in front: first with the owner's text switch off (default), then with it on.
# Nothing written here holds recognized words or audio: hashes, lengths and counts only.
# With WK_VOICES=<dir of voices.py's clips> it instead pictures the live rows for two voices (voices.py; those pictures do show
# the words recognized from the public clips). WK_EXTRA_MODELS=<dir> pushes further model files the build under test needs.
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
for f in ${WK_EXTRA_MODELS:+"$WK_EXTRA_MODELS"/*}; do put "$f" "no_backup/offline-models/$(sha256sum "$f" | cut -d' ' -f1).model"; done
prefs() { # file name, XML body
  printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>%s</map>\n' "$2" > "$RUNNER_TEMP/wk-prefs.xml"
  put "$RUNNER_TEMP/wk-prefs.xml" "shared_prefs/$1.xml"
}
# Seen consent, no first-run Settings detour, and "start dictation when the app opens": the app's own start path does the rest.
prefs appbot '<boolean name="disclosure_shown" value="true" /><boolean name="first_setup_screen_opened" value="true" />'
if [ -n "${WK_VOICES:-}" ]; then
  # Word model present, voice model not: the app's own button is read and tapped before dictation starts.
  adb shell wm size 720x1600
  adb shell wm density 280
  adb shell am start -W -n "$APP/$NS.MainActivity" >/dev/null
  button=0
  python3 android-appbot/scripts/dictation-status/voices.py button "$OUT" || button=1
  # The first real composition must not have hit the known cold-start snapshot race.
  # Fail before staging a fallback model or swiping another app's notification shade.
  python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup
  adb shell am force-stop $APP
  if [ "$button" != 0 ]; then
    # The job still ends red; the file the job fetched and checked lets the two-voice pictures be taken anyway.
    put "$WK_SPEAKER_MODEL" "no_backup/offline-models/$(sha256sum "$WK_SPEAKER_MODEL" | cut -d' ' -f1).model"
  fi
fi
# Two tracks: first the shipped default (pure wkhush acoustic path, no external ASR), then the explicit
# external-ASR opt-in text path this proof was written for (whisper.cpp final + live words).
prefs dictation_preferences '<boolean name="start_on_open" value="true" />'
discovery="$(python3 "$E2E/find_discovery.py" emulator-5554 2> "$OUT/discovery-counts.txt")"
proto_dir="${ANDROID_HOME:?}/emulator/lib"
protoc_include="$(python3 -c 'import pathlib,grpc_tools;print(pathlib.Path(grpc_tools.__file__).parent/"_proto")')"
mkdir -p "$RUNNER_TEMP/wk-emu-grpc"
python3 -m grpc_tools.protoc -I "$proto_dir" -I "$protoc_include" --python_out="$RUNNER_TEMP/wk-emu-grpc" --grpc_python_out="$RUNNER_TEMP/wk-emu-grpc" "$proto_dir/emulator_controller.proto"
export PYTHONPATH="$RUNNER_TEMP/wk-emu-grpc"
adb forward tcp:8765 tcp:8765
# Default mode (shipped): must start from the VAD model alone, report asr_mode=wkhush_only with no live
# sentence model or text, and feed the native wkhush acoustic tracker every frame.
adb shell am start -W -n "$APP/$NS.MainActivity" >/dev/null
TOKEN="$(adb shell am broadcast -n "$APP/$NS.DebugTokenReceiver" | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
[ -n "$TOKEN" ] || { echo "FAIL: the debug build gave no client token"; exit 1; }
TOKEN="$TOKEN" python3 android-appbot/scripts/dictation-status/wkhush_only.py --out "$OUT"
adb shell am force-stop $APP
# The explicit external-ASR opt-in text path: whisper.cpp final + live SenseVoice/Zipformer words.
prefs dictation_preferences '<boolean name="start_on_open" value="true" /><boolean name="external_asr_opt_in" value="true" />'
run_phase() { # off|on|light|dark
  adb shell am start -W -n "$APP/$NS.MainActivity" >/dev/null
  TOKEN="$(adb shell am broadcast -n "$APP/$NS.DebugTokenReceiver" | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
  [ -n "$TOKEN" ] || { echo "FAIL: the debug build gave no client token"; exit 1; }
  if [ "$1" = light ] || [ "$1" = dark ]; then
    TOKEN="$TOKEN" python3 android-appbot/scripts/dictation-status/voices.py shoot "$discovery" "$WK_VOICES" "$OUT" "$1"
  else
    TOKEN="$TOKEN" python3 android-appbot/scripts/dictation-status/poll.py --phase "$1" --discovery "$discovery" --wavs "$M" --out "$OUT"
  fi
}
if [ -n "${WK_VOICES:-}" ]; then
  # the switch on, so the status answers carry what the pictures show
  prefs appbot_window_capture '<boolean name="enabled" value="true" /><long name="generation" value="1" />'
  # A fresh start for each theme (see two_voices), and both run even if the first one fails.
  shots=0
  run_phase light || shots=1
  python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup || shots=1
  adb shell am force-stop $APP
  run_phase dark || shots=1
  python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup || shots=1
  [ "$shots" = 0 ] || { echo "FAIL: two-voice pictures (see report.txt)"; exit 1; }
  [ "$button" = 0 ] || { echo "FAIL: the voice model button step (see button.txt)"; exit 1; }
  exit 0
fi
run_phase off
python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup
# The switch's stored state, as its lock-screen-verified toggle writes it (the toggle UI itself is not exercised here).
adb shell am force-stop $APP
prefs appbot_window_capture '<boolean name="enabled" value="true" /><long name="generation" value="1" />'
run_phase on
python3 android-appbot/scripts/dictation-status/foreground_ui.py check-startup
