#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "$0")" && pwd)"
: "${RUNNER_TEMP:?disposable CI workspace required}"
: "${WK_TEST_APK:?pinned release APK required}"
: "${WK_TEST_APK_SHA:?pinned release digest required}"
out="$RUNNER_TEMP/real-guide-e2e-evidence"
mkdir -p "$out"
printf 'NOT_RUN: preflight started\n' > "$out/state.txt"
[[ "$WK_TEST_APK_SHA" =~ ^[a-f0-9]{64}$ ]]
printf '%s  %s\n' "$WK_TEST_APK_SHA" "$WK_TEST_APK" | sha256sum -c -
mapfile -t serials < <(adb devices | awk 'NR>1 && NF {print $1}')
[[ ${#serials[@]} == 1 && "${serials[0]}" =~ ^emulator-[0-9]+$ ]]
serial="${serials[0]}"
[[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
cleanup() {
  rc=$?
  trap - EXIT
  if (( rc != 0 )); then
    # This serial was proven to be the only disposable virtual guest.
    adb -s "$serial" exec-out screencap -p > "$out/failure.png" 2>/dev/null || true
    adb -s "$serial" shell uiautomator dump /sdcard/wk-guide-failure.xml >/dev/null 2>&1 || true
    adb -s "$serial" exec-out cat /sdcard/wk-guide-failure.xml > "$out/failure.xml" 2>/dev/null || true
    printf 'FAILED_OR_BLOCKED (not a pass): see state and logs\n' >> "$out/state.txt"
  fi
  exit "$rc"
}
trap cleanup EXIT
abi="$(adb -s "$serial" shell getprop ro.product.cpu.abilist | tr -d '\r')"
printf 'emulator serial: %s\nABI: %s\n' "$serial" "$abi" > "$out/preflight.txt"
if [[ ",$abi," != *,arm64-v8a,* ]]; then
  printf 'NOT_RUN: production ARM64 native gate failed\n' > "$out/state.txt"
  exit 3
fi
printf 'ABI advertised; native worker not yet verified\n' >> "$out/preflight.txt"
if adb -s "$serial" shell pm path kr.kivilab.appbot | grep -q '^package:'; then
  printf 'NOT_RUN: test APK already installed, fresh AVD required\n' > "$out/state.txt"
  exit 4
fi
# Verify non-loopback traffic remains blocked and discovery emits only counts.
for fw in iptables ip6tables; do
  sudo "$fw" -C INPUT ! -i lo -p tcp --dport 8554 -j DROP
done
discovery="$(python3 "$script_dir/find_discovery.py" "$serial" 2> "$out/discovery-counts.txt")"
# Use actual emulator SDK proto; generated files are temporary.
proto_dir="${ANDROID_HOME:?}/emulator/lib"
proto="$proto_dir/emulator_controller.proto"
[[ -s "$proto" ]]
protoc_include="$(python3 -c 'import pathlib,grpc_tools;print(pathlib.Path(grpc_tools.__file__).parent/"_proto")')"
mkdir -p "$RUNNER_TEMP/wk-emu-grpc"
python3 -m grpc_tools.protoc -I "$proto_dir" -I "$protoc_include" --python_out="$RUNNER_TEMP/wk-emu-grpc" --grpc_python_out="$RUNNER_TEMP/wk-emu-grpc" "$proto"
export PYTHONPATH="$RUNNER_TEMP/wk-emu-grpc"
python3 "$script_dir/inject_public_mic.py" --serial "$serial" --discovery "$discovery" --case preflight | tee -a "$out/preflight.txt"
# No -g, no pm grant, no private preferences.
adb -s "$serial" install --abi arm64-v8a "$WK_TEST_APK"
primary="$(adb -s "$serial" shell dumpsys package kr.kivilab.appbot | sed -n 's/^[[:space:]]*primaryCpuAbi=//p' | tr -d '\r')"
printf 'installed primaryCpuAbi: %s\n' "$primary" >> "$out/preflight.txt"
if [[ "$primary" != arm64-v8a ]]; then
  printf 'NOT_RUN: production native ABI not selected\n' > "$out/state.txt"
  exit 5
fi
printf 'APK installed; awaiting normal consent/model/native worker\n' >> "$out/state.txt"
python3 "$script_dir/normal_onboarding.py" --serial "$serial" --evidence "$out/onboarding" | tee "$out/onboarding.log"
printf 'Actual Guide active; route and final capture readiness verification pending\n' >> "$out/state.txt"
python3 "$script_dir/guide_e2e.py" --serial "$serial" --discovery "$discovery" --output "$out/guide" --apk-sha256 "$WK_TEST_APK_SHA" | tee "$out/guide.log"
python3 - "$out/guide/result.json" <<'PY'
import json,sys
r=json.load(open(sys.argv[1]))
assert r.get("complete") is True and r.get("strict_pass") is True
PY
printf 'PASS: actual normal Guide + externally supplied PCM + native worker + archive\n' > "$out/state.txt"
