#!/usr/bin/env bash
set -euo pipefail
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
pkg=kr.kivilab.appbot.debug
ime="$pkg/kr.kivilab.appbot.CaptionTransportFixtureIme"
runner="$pkg/kr.kivilab.appbot.CaptionTransportCanaryInstrumentation"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK root missing}}
aapt=$(find "$sdk/build-tools" -mindepth 2 -maxdepth 2 -name aapt -type f | sort -V | tail -n 1)
perms=$("$aapt" dump permissions "$apk")
if grep -Eq 'android.permission.(READ_CONTACTS|WRITE_CONTACTS|RECORD_AUDIO)' <<<"$perms"; then exit 1; fi
manifest=$("$aapt" dump xmltree "$apk" AndroidManifest.xml)
grep -F 'kr.kivilab.appbot.CaptionTransportMemoActivity' <<<"$manifest"
grep -F 'kr.kivilab.appbot.CaptionTransportFixtureIme' <<<"$manifest"
grep -F 'kr.kivilab.appbot.CaptionTransportCanaryInstrumentation' <<<"$manifest"
adb shell getprop ro.product.cpu.abi | tr -d '\r' | grep -Fx x86_64
adb shell getprop ro.build.version.sdk | tr -d '\r' | grep -Fx 34
adb install "$apk"
adb shell pm list instrumentation "$pkg" | tr -d '\r' | grep -Fx "instrumentation:$runner (target=$pkg)"
adb shell input keyevent 82
found=0
for _ in $(seq 1 20); do
  methods=$(adb shell ime list -a -s | tr -d '\r')
  if grep -Fxq "$ime" <<<"$methods"; then found=1; break; fi
  sleep 1
done
if [ "$found" -ne 1 ]; then printf '%s\n' "$methods"; exit 1; fi
adb shell ime enable "$ime"
adb shell ime set "$ime"
adb shell settings get secure default_input_method | tr -d '\r' | grep -Fx "$ime"
result="$(adb shell am instrument -w -r -e mode synthetic-caption-transport-only "$runner" 2>&1 | tr -d '\r')"
printf '%s\n' "$result"
grep -Fx 'INSTRUMENTATION_RESULT: stream=Synthetic foreground memo received visible caption badges without AppBot Activity.' <<<"$result"
grep -Fx 'INSTRUMENTATION_CODE: -1' <<<"$result"
grep -E '^INSTRUMENTATION_RESULT: timing=synthetic-publish-to-visible-predraw-only n=30 warmup=5 p50ms=[0-9.]+ p95ms=[0-9.]+$' <<<"$result"
