#!/usr/bin/env bash
# Optional check in the existing disposable emulator test, after enabling accessibility, MCP and auto Skip Ad.
# Requires the existing debug kakao fixture; it does not install apps, touch controls or test real YouTube.
# Authored by Dot (wksig PR 76), applied here.
set -euo pipefail
# Guard for the generic cross-repo Script Self-Test harness, which runs every changed *.sh standalone on a plain runner: this script needs the
# emulator job's adb, so it no-ops successfully where there is none (same guard as android-appbot-core-check.sh).
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml emulator-mcp job"
  exit 0
fi
APPBOT_PKG="${APPBOT_PKG:-kr.kivilab.appbot.debug}"
APPBOT_ACTIVITY="$APPBOT_PKG/kr.kivilab.appbot.MainActivity"
FIXTURE_PKG=com.kakao.talk
FIXTURE_COMPONENT="$FIXTURE_PKG/kr.kivilab.appbot.kakaofixture.FixtureActivity"
TAG=AppBotSkipFixture
die() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || die 'disposable emulator required'
adb shell run-as "$FIXTURE_PKG" true >/dev/null 2>&1 || die 'debug fixture APK not installed'
curl -fsS --max-time 3 http://127.0.0.1:8765/health | python3 -c '
import json, sys
h = json.load(sys.stdin)
assert h.get("accessibilityServiceBound") is True and h.get("skipAd", {}).get("enabled") is True
' || die 'AppBot accessibility and automatic skip must be enabled'
adb shell am start -W -n "$APPBOT_ACTIVITY" --ez debug_skip_ad_fixture_mode true >/dev/null
trap 'adb shell am start -W -n "$APPBOT_ACTIVITY" --ez debug_skip_ad_fixture_mode false >/dev/null 2>&1 || true' EXIT
adb shell am force-stop "$FIXTURE_PKG"
for trial in 1 2 3; do
    nonce="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
    adb shell am start -W --activity-single-top --display 0 --windowingMode 1 -n "$FIXTURE_COMPONENT" \
        --es screen skip-ad-foreground --es run "$nonce" >/dev/null
    focus="$(adb shell dumpsys activity activities | tr -d '\r' | grep -E 'topResumedActivity|mResumedActivity' || true)"
    [[ "$focus" == *"$FIXTURE_COMPONENT"* && "$focus" != *"kr.kivilab.appbot.MainActivity"* ]] ||
        die "trial $trial: separate fixture not proven top-resumed with AppBot background"
    elapsed=''
    for ((i=0; i<32; i++)); do
        elapsed="$(adb logcat -d -s "$TAG:I" '*:S' | sed -n "s/.*clicked run=$nonce elapsedMs=\([0-9][0-9]*\)[[:space:]]*$/\1/p" | tail -n 1)"
        [[ -z "$elapsed" ]] || break
        sleep 0.25
    done
    adb logcat -d -s "$TAG:I" '*:S' | grep -F "run=$nonce" | tail -n 4 || true
    [[ "$elapsed" =~ ^[0-9]+$ ]] || die "trial $trial: skip fixture never received a click"
    (( elapsed <= 2000 )) || die "trial $trial: skip took ${elapsed} ms (> 2000 ms)"
    printf 'PASS: separate foreground fixture %s/3, AppBot background, click in %s ms\n' "$trial" "$elapsed"
done
