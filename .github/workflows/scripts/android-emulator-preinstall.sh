#!/usr/bin/env bash
# android-emulator-preinstall.sh API TARGET [ARCH]: install emulator, platform-tools and the job's system image before the
# emulator action, because a broken download there kills the job with no retry. Only a broken download is retried (3 tries,
# 20 s apart, a loud failure after the third); anything else is logged and left to the action, as before.
# Run with no argument it checks itself with a stand-in sdkmanager.
set -eu
BROKEN='Premature EOF|Error reading Zip content|Connection reset'

preinstall() {
  local api=$1 target=$2 arch=${3:-x86_64} root sdkm="${SDKMANAGER:-}" c out try
  root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
  # sdkmanager is usually not on PATH on the runner image: the SDK command-line tools are looked at by full path first
  if [ -z "$sdkm" ]; then
    for c in "$root/cmdline-tools/latest/bin/sdkmanager" "$root"/cmdline-tools/*/bin/sdkmanager "$root/tools/bin/sdkmanager"; do
      [ -x "$c" ] && { sdkm="$c"; break; }
    done
    [ -n "$sdkm" ] || sdkm="$(command -v sdkmanager || true)"
  fi
  if [ -z "$sdkm" ]; then echo "no sdkmanager found; leaving the install to the emulator action"; return 0; fi
  yes | "$sdkm" --licenses >/dev/null 2>&1 || true
  for try in 1 2 3; do
    out="$(yes | "$sdkm" --install emulator platform-tools "system-images;android-$api;$target;$arch" 2>&1 || true)"
    printf '%s\n' "$out" | tail -5
    if printf '%s' "$out" | grep -qE "$BROKEN"; then
      echo "broken SDK download (try $try of 3)"
      [ "$try" = 3 ] || sleep "${PAUSE:-20}"
      continue
    fi
    echo "SDK pre-install ran (try $try)"
    return 0
  done
  echo "::error::the emulator packages for android-$api $target hit a broken download on all 3 tries (network, not code)"
  return 1
}

self_test() {
  local d
  d="$(mktemp -d)"
  cat > "$d/sdkmanager" <<'STUB'
#!/bin/sh
[ "$1" = --licenses ] && exit 0
n=$(($(cat "$D/n") + 1)); echo "$n" > "$D/n"; echo "$*" > "$D/args"
if [ "$n" -le "$BAD" ]; then echo "Warning: An error occurred while preparing SDK package Android Emulator: $SAY"; exit 1; fi
echo "done"
STUB
  chmod +x "$d/sdkmanager"
  row() { # row <what> <broken tries> <message> <wanted result> <wanted tries>
    local rc=0
    echo 0 > "$d/n"
    D="$d" BAD=$2 SAY=$3 PAUSE=0 SDKMANAGER="$d/sdkmanager" preinstall 34 google_apis >"$d/log" 2>&1 || rc=1
    [ "$rc" = "$4" ] && [ "$(cat "$d/n")" = "$5" ] || { cat "$d/log"; echo "FAIL: $1"; exit 1; }
    echo "PASS: $1"
  }
  row "a good download runs once" 0 - 0 1
  row "a broken zip is tried again" 1 "Error reading Zip content from a SeekableByteChannel." 0 2
  row "a premature end twice, then good" 2 "Premature EOF" 0 3
  row "broken three times fails" 9 "Connection reset" 1 3
  row "another error is left to the action" 9 "no space left" 0 1
  grep -q 'emulator platform-tools system-images;android-34;google_apis;x86_64' "$d/args" || { echo "FAIL: packages"; exit 1; }
  echo "PASS: asks for the emulator, platform-tools and the job's image"
}

if [ $# -eq 0 ]; then self_test; else preinstall "$@"; fi
