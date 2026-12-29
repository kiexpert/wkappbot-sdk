#!/usr/bin/env bash
# A child started the way agy is started finds `bash` in its PATH and runs it (debug receiver, emulator).
# Sourced by android-appbot-mcp-check.sh (uses its $PKG and $NS); run alone it has nothing to do.
if [ -z "${PKG:-}" ]; then echo "PASS: nothing to run outside the emulator check"; else
  AGY_SHELL="$(adb shell am broadcast -n "$PKG/$NS.DebugTokenReceiver" --es agyshell 1 | tr -d '\r')"
  echo "agy shell -> $AGY_SHELL"
  printf '%s' "$AGY_SHELL" | grep -q 'exit=0 shell=' || { echo "FAIL: the child could not run bash"; exit 1; }
  printf '%s\n' "$AGY_SHELL" | grep -q '/shell-bin/bash$' || { echo "FAIL: bash was not the app's own link"; exit 1; }
  printf '%s\n' "$AGY_SHELL" | grep -q '^/system/bin/toybox' || { echo "FAIL: bash -c did not list toybox"; exit 1; }
  printf '%s\n' "$AGY_SHELL" | grep -q '/shell-bin/wkappbot$' || { echo "FAIL: wkappbot was not in the child's PATH"; exit 1; }
  printf '%s\n' "$AGY_SHELL" | grep -q 'usage: wkappbot' || { echo "FAIL: the app did not answer wkappbot --help"; exit 1; }
  echo "PASS: a child of agy's kind looks up bash in PATH and runs -c with it"
  echo "PASS: the same child finds wkappbot in PATH and the app answers it"
fi
