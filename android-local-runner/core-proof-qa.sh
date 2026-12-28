#!/usr/bin/env bash
set -euo pipefail
apk=android-appbot/app/build/outputs/apk/debug/app-debug.apk
testapk=android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install "$apk"
adb install "$testapk"
adb shell am instrument -w kr.kivilab.appbot.debug.test/kr.kivilab.appbot.GuardedCoreInstrumentation | tee /tmp/wk-core-guard-proof.log
grep -qF 'PASS: real bundled QuickJS core version after shell preflight; denied, unsupported and missing hook never call core' /tmp/wk-core-guard-proof.log
grep -qF 'PASS: public core gate rejects malformed, timeout and compound input with zero dispatches' /tmp/wk-core-guard-proof.log
