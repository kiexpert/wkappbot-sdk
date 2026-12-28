#!/usr/bin/env bash
set -euo pipefail
# The pinned emulator-runner executes each input line as a separate sh.
# Only this single explicit Bash entry runs the actual disposable test.
if [[ $# -eq 0 ]]; then
  bash -n "$0"
  printf 'PASS disposable AVD entry syntax; no actual flag, no device\n'
  exit 0
fi
[[ $# -eq 2 && "$1" == --actual && ( "$2" == distinct || "$2" == duplicate ) ]]
case_kind="$2"
d=experiments/stereo-44100-device-qa
guide=android-appbot/scripts/dictation-real-guide-e2e
mapfile -t serials < <(adb devices | awk 'NR>1 && NF {print $1}')
[[ ${#serials[@]} == 1 && "${serials[0]}" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb -s "${serials[0]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
for fw in iptables ip6tables; do sudo "$fw" -C INPUT ! -i lo -p tcp --dport 8554 -j DROP; done
# SDK emulator is installed and booted by the action before this entry.
python3 "$d/prepare-client.py" --serial "${serials[0]}" --sdk "$ANDROID_HOME" --dest "$RUNNER_TEMP/qa441-grpc" --state "$RUNNER_TEMP/qa441-evidence/result.json"
discovery="$(python3 "$guide/find_discovery.py" "${serials[0]}")"
PYTHONPATH="$RUNNER_TEMP/qa441-grpc" python3 "$d/run.py" --apk "$d/app/build/outputs/apk/debug/app-debug.apk" --output "$RUNNER_TEMP/qa441-evidence" --guide-tools "$guide" --discovery "$discovery" --sdk "$ANDROID_HOME" --case "$case_kind"
