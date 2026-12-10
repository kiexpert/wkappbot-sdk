#!/usr/bin/env bash
set -euo pipefail
if ! command -v adb >/dev/null; then
  echo 'SKIP: requires the disposable Android recovery CI emulator'
  exit 0
fi
[[ "${WK_SKILL_RECOVERY_EPHEMERAL:-}" == 1 ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "Require the CI emulator"; exit 1; }
cd "$(dirname "$0")/../.."
pkg=kr.kivilab.appbot.debug
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
test_apk=android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
install_apks() {
  adb install -r "$apk"
  adb install -r "$test_apk"
}
phase() {
  local out
  out="$(adb shell am instrument -w -r -e phase "$1" "$pkg.test/kr.kivilab.appbot.SkillRecoveryInstrumentation" | tr -d '\r')"
  printf '%s\n' "$out"
  grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$out"
  grep -Fq "$2" <<< "$out"
}
install_apks
phase seed 'PASS: debug app committed the local skill'
adb exec-out run-as "$pkg" cat cache/skill-recovery-fixture.json > "$tmp/fixture.json"
test -s "$tmp/fixture.json"
# Both APKs are isolated debug fixtures on this disposable emulator; never run against a phone.
adb uninstall "$pkg.test"
adb uninstall "$pkg"
install_apks
adb shell -T "run-as $pkg sh -c 'mkdir -p cache && cat > cache/skill-recovery-fixture.json'" < "$tmp/fixture.json"
phase restore 'PASS: restored skill after actual debug APK reinstall'
