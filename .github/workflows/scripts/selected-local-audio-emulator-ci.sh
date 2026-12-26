#!/usr/bin/env bash
set -euo pipefail
# Refuse any absent, additional or physical device. Use only this fresh runner's emulator.
mapfile -t serials < <(adb devices | awk 'NR>1 && NF {print $1}')
[[ "${#serials[@]}" == 1 && "${serials[0]}" =~ ^emulator-[0-9]+$ ]]
export ANDROID_SERIAL="${serials[0]}"
bash android-appbot/experiments/dictation-next/selected-local-audio-emulator/run-emulator-proof.sh \
  android-appbot/app/build/outputs/apk/debug/app-debug.apk \
  android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
  "$RUNNER_TEMP/selected-replay/asr.model"
