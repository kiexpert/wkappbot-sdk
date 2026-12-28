#!/usr/bin/env bash
# Runs inside the upgrade-proof job: proves a real adb install -r upgrade (same stable release
# key, higher versionCode) succeeds, and that the same install over a same-package APK signed
# with a DIFFERENT key is correctly rejected by Android itself. A fresh `adb install` is not an
# upgrade; this is what "same key, two versions, install -r" actually proves end to end.
set -eu
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml upgrade-proof job"
  exit 0
fi

V1="${V1_APK:?V1_APK not set}"
V2="${V2_APK:?V2_APK not set}"
CONTROL="${CONTROL_APK:?CONTROL_APK not set}"

adb wait-for-device
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle

echo "--- install v1 (first install, stable release key) ---"
OUT1="$(adb install "$V1" 2>&1)"
echo "$OUT1"
echo "$OUT1" | grep -q "^Success" || { echo "FAIL: first install of v1 did not succeed"; exit 1; }

echo "--- install -r v2 (real upgrade: same key, higher versionCode) ---"
OUT2="$(adb install -r "$V2" 2>&1)"
echo "$OUT2"
echo "$OUT2" | grep -q "^Success" || { echo "FAIL: upgrade install of v2 over v1 did not succeed -- real-world upgrade install is broken"; exit 1; }
echo "PASS: real upgrade install (same key, v1 -> v2, adb install -r) succeeded"

echo "--- control: install -r a same-package APK signed with a DIFFERENT key -- must fail ---"
OUT3="$(adb install -r "$CONTROL" 2>&1 || true)"
echo "$OUT3"
echo "$OUT3" | grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || { echo "FAIL: control install with a mismatched key did not fail as expected (wanted INSTALL_FAILED_UPDATE_INCOMPATIBLE)"; exit 1; }
echo "PASS: control install correctly rejected (INSTALL_FAILED_UPDATE_INCOMPATIBLE) -- confirms Android's own signature check still fires the way the original bug report measured"

# Debug package is a separately installed application ID. From this point on
# main publishes debug APKs signed by the SAME persisted release key. Prove
# that a .debug upgrade does not erase the app's existing private data.
if [ -n "${DEBUG_V1_APK:-}" ] && [ -n "${DEBUG_V2_APK:-}" ]; then
  echo "--- stable-key debug upgrade and app-data preservation ---"
  OUT_DEBUG1="$(adb install "$DEBUG_V1_APK" 2>&1)"
  echo "$OUT_DEBUG1"
  echo "$OUT_DEBUG1" | grep -q "^Success" || { echo "FAIL: debug v1 install"; exit 1; }
  # run-as is restricted to debuggable builds and writes as the app UID.
  # This sentinel is in private app storage, never external/cache data.
  adb shell run-as kr.kivilab.appbot.debug mkdir -p files
  adb shell run-as kr.kivilab.appbot.debug touch files/upgrade-preserve-marker
  OUT_DEBUG2="$(adb install -r "$DEBUG_V2_APK" 2>&1)"
  echo "$OUT_DEBUG2"
  echo "$OUT_DEBUG2" | grep -q "^Success" || { echo "FAIL: stable-key debug upgrade"; exit 1; }
  adb shell run-as kr.kivilab.appbot.debug ls files/upgrade-preserve-marker | grep -q 'upgrade-preserve-marker' || {
    echo "FAIL: app private data disappeared after debug upgrade"
    exit 1
  }
  echo "PASS: stable-key debug upgrade preserved private app data"
fi

echo "PASS: upgrade-install proof complete -- same-key upgrade succeeds, different-key upgrade is rejected"
