#!/usr/bin/env bash
set -euo pipefail
pkg=kr.kivilab.appbot.debug
runner="$pkg/kr.kivilab.appbot.SileroVadCanaryInstrumentation"
adb install android-appbot/app/build/outputs/apk/debug/app-debug.apk
adb shell pm list instrumentation "$pkg" | tr -d '\r' | grep -Fx "instrumentation:$runner (target=$pkg)"
adb shell getprop ro.product.cpu.abi | tr -d '\r' | grep -Fx x86_64
result="$(adb shell am instrument -w -r -e mode silero-synthetic-canary-only -e expectedAbi x86_64 "$runner" 2>&1 | tr -d '\r')"
printf '%s\n' "$result"
grep -Fx 'INSTRUMENTATION_RESULT: stream=Silero VAD Android JNI synthetic canary passed.' <<<"$result"
grep -Fx 'INSTRUMENTATION_CODE: -1' <<<"$result"
grep -E '^INSTRUMENTATION_RESULT: proof=abi=x86_64 arch=(amd64|x86_64) sdk=34 ort=1\.23\.2 modelSha=f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31 silence=\[' <<<"$result"
