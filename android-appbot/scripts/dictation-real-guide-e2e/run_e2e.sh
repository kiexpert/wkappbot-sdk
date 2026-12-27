#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "$0")" && pwd)"
# No argument and neither candidate variable set at all: self-test. It runs this script against a stand-in adb
# and asserts that each preflight refusal stops it; no device, APK install or firewall is touched.
if [[ $# == 0 && -z "${WK_TEST_APK+x}" && -z "${WK_TEST_APK_SHA+x}" ]]; then
  t="$(mktemp -d)"; rows=0; ok=0
  mkdir -p "$t/bin"
  cat > "$t/bin/adb" <<'ADB'
#!/usr/bin/env bash
case "$*" in
  devices) printf 'List of devices attached\n'; for s in $FAKE_SERIALS; do printf '%s\tdevice\n' "$s"; done ;;
  *"getprop ro.kernel.qemu") echo "$FAKE_QEMU" ;;
  *"getprop ro.product.cpu.abilist") echo "$FAKE_ABI" ;;
  *"pm path "*) echo "$FAKE_INSTALLED" ;;
  *" install "*) echo "UNEXPECTED install" >&2; exit 99 ;;
esac
ADB
  chmod +x "$t/bin/adb"
  echo synthetic > "$t/app.apk"
  sum="$(sha256sum "$t/app.apk" | cut -d' ' -f1)"
  # row NAME WANT_EXIT STATE_TEXT DIGEST SERIALS QEMU ABI INSTALLED
  row() {
    local got=0
    rows=$((rows + 1)); mkdir -p "$t/$rows"
    PATH="$t/bin:$PATH" RUNNER_TEMP="$t/$rows" WK_TEST_APK="$t/app.apk" WK_TEST_APK_SHA="$4" \
      FAKE_SERIALS="$5" FAKE_QEMU="$6" FAKE_ABI="$7" FAKE_INSTALLED="$8" \
      WK_GUIDE_ELEMENTARY_CASE="${9:-none}" WK_GUIDE_NUMERIC_TELEMETRY="${10:-0}" bash "$0" > "$t/$rows/out" 2>&1 || got=$?
    if [[ $got == "$2" ]] && grep -q -- "$3" "$t/$rows/real-guide-e2e-evidence/state.txt"; then ok=$((ok + 1)); echo "ok   $1"
    else echo "FAIL $1 (exit $got, want $2)"; cat "$t/$rows/out"; fi
  }
  row "a wrong digest is refused" 1 "NOT_RUN: preflight started" "$(printf '%064d' 0)" emulator-5554 1 arm64-v8a ""
  row "two devices are refused" 1 "NOT_RUN: preflight started" "$sum" "emulator-5554 emulator-5556" 1 arm64-v8a ""
  row "a physical device is refused" 1 "NOT_RUN: preflight started" "$sum" R3CN70PHYSICAL 0 arm64-v8a ""
  row "a guest without ARM64 stops as not run" 3 "NOT_RUN: production ARM64 native gate failed" "$sum" emulator-5554 1 x86_64 ""
  row "an already installed app stops as not run" 4 "NOT_RUN: test APK already installed" "$sum" emulator-5554 1 arm64-v8a package:/x.apk
  row "unknown elementary case refused in preflight" 1 "NOT_RUN: preflight started" "$sum" emulator-5554 1 arm64-v8a "" bogus
  row "mixed elementary and numeric modes refused in preflight" 1 "NOT_RUN: preflight started" "$sum" emulator-5554 1 arm64-v8a "" cv-normal-connected 1
  echo "RESULT $ok/$rows"
  [[ $ok == "$rows" ]]
  exit
fi
: "${RUNNER_TEMP:?disposable CI workspace required}"
: "${WK_TEST_APK:?pinned release APK required}"
: "${WK_TEST_APK_SHA:?pinned release digest required}"
out="$RUNNER_TEMP/real-guide-e2e-evidence"
mkdir -p "$out"
printf 'NOT_RUN: preflight started\n' > "$out/state.txt"
elementary="${WK_GUIDE_ELEMENTARY_CASE:-none}"
case "$elementary" in
  none|cv-normal-connected|cv-whisper-variant-connected|cv-normal-irregular|cv-whisper-variant-irregular|cv-normal-holdout|cv-whisper-variant-holdout) ;;
  *) exit 1 ;;
esac
if [[ "$elementary" != none ]]; then
  [[ "${WK_GUIDE_NUMERIC_TELEMETRY:-0}" == 0 ]]
fi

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
    if [[ ! -e "$out/temporary-token-ui-sensitive" ]]; then
      adb -s "$serial" exec-out screencap -p > "$out/failure.png" 2>/dev/null || true
      adb -s "$serial" shell uiautomator dump /sdcard/wk-guide-failure.xml >/dev/null 2>&1 || true
      adb -s "$serial" exec-out cat /sdcard/wk-guide-failure.xml > "$out/failure.xml" 2>/dev/null || true
    else
      printf 'Credential UI may be visible: screenshot/XML intentionally not retained.\n' >> "$out/state.txt"
    fi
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
if [[ "${WK_GUIDE_NUMERIC_TELEMETRY:-0}" == 1 ]]; then
  # Explicit optional diagnostic only; workflow policy requires manual exact r1503 dispatch.
  python3 "$script_dir/telemetry_runner.py" --serial "$serial" --discovery "$discovery" --output "$out" --apk-sha256 "$WK_TEST_APK_SHA" | tee "$out/telemetry-guide.log"
else
  python3 "$script_dir/normal_onboarding.py" --serial "$serial" --evidence "$out/onboarding" | tee "$out/onboarding.log"
  printf 'Actual Guide active; route and final capture readiness verification pending\n' >> "$out/state.txt"
  if [[ "$elementary" == none ]]; then
    python3 "$script_dir/guide_e2e.py" --serial "$serial" --discovery "$discovery" --output "$out/guide" --apk-sha256 "$WK_TEST_APK_SHA" | tee "$out/guide.log"
  else
    # Authorization and exact profile were checked after signed provenance, in
    # the direct-main workflow. This branch still rechecks installed APK/AVD.
    python3 "$script_dir/elementary_guide.py" --serial "$serial" --discovery "$discovery" --output "$out/guide" --apk-sha256 "$WK_TEST_APK_SHA" --case "$elementary" | tee "$out/guide.log"
  fi
fi
python3 - "$out/guide/result.json" <<'PY'
import json,sys
r=json.load(open(sys.argv[1]))
assert r.get("complete") is True and r.get("strict_pass") is True
PY
if [[ "${WK_GUIDE_ELEMENTARY_CASE:-none}" == none ]]; then
  printf 'PASS: actual normal Guide + externally supplied PCM + native worker + archive\n' > "$out/state.txt"
else
  printf 'PASS: one actual signed Guide synthetic elementary case (not human/399-CV graduation)\n' > "$out/state.txt"
fi
