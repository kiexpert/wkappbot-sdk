#!/usr/bin/env bash
# Builds the exec shell (lib/<abi>/libwksh.so) from the core checkout in ./core into the APK's jniLibs tree.
# This log is public: nothing of the core's source or build output is printed, only results and digests.
# Usage: android-appbot-wksh-build.sh JNILIBS_DIR
# The digests in WKSH_SHA256_ARM64_V8A / WKSH_SHA256_X86_64 pin what ships: a build with other bytes fails. They are the
# digests of this workflow's builder (the runner image, .NET SDK and NDK named in it); a build of the same commit
# elsewhere gave other bytes, so change a pin only together with the commit or one of those tools.
set -euo pipefail
if [ $# -lt 1 ]; then echo "usage: $0 JNILIBS_DIR (nothing built)"; exit 0; fi
libs="$(mkdir -p "$1" && cd "$1" && pwd)"
work="${RUNNER_TEMP:?}/wksh"
mkdir -p "$work"
trap 'rm -rf "$work"' EXIT
quiet() { "$@" >>"$work/log" 2>&1; }
fail() {
  echo "::error::shell build failed: $1"
  grep -oE 'error [A-Z]+[0-9]+' "$work/log" 2>/dev/null | sort | uniq -c || true
  exit 1
}
src=core/csharp/src/WKAppBot.Wksh
# The exact SDK this job installs: another patch level may give other bytes.
printf '{ "sdk": { "version": "8.0.428", "rollForward": "disable" } }\n' > "$src/global.json"
export ANDROID_NDK_HOME="${ANDROID_HOME:?}/ndk/27.2.12479018"
if [ ! -d "$ANDROID_NDK_HOME" ]; then
  # a broken SDK download is tried again, 3 times in all, without what the failed try left behind
  for try in 1 2 3; do
    quiet "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;27.2.12479018" && [ -d "$ANDROID_NDK_HOME" ] && break
    rm -rf "$ANDROID_NDK_HOME"
    [ "$try" != 3 ] || fail "NDK install (3 tries)"
    echo "NDK install failed (try $try of 3)"
    sleep "${PAUSE:-20}"
  done
fi
for pair in "linux-bionic-arm64 arm64-v8a" "linux-bionic-x64 x86_64"; do
  set -- $pair
  quiet bash "$src/android/build-android.sh" "$1" "$work/out" || fail "$1"
  mkdir -p "$libs/$2"
  cp "$work/out/lib/$2/libwksh.so" "$libs/$2/libwksh.so"
  digest="$(sha256sum "$libs/$2/libwksh.so" | cut -d' ' -f1)"
  echo "libwksh.so $2: $(stat -c %s "$libs/$2/libwksh.so") bytes, sha256 $digest"
  abi="${2//-/_}"; pin="WKSH_SHA256_${abi^^}"
  [ -z "${!pin:-}" ] || [ "${!pin}" = "$digest" ] || { echo "::error::libwksh.so $2 is not the pinned ${!pin}"; exit 1; }
  [ -z "${GITHUB_OUTPUT:-}" ] || echo "${2//-/_}=$digest" >> "$GITHUB_OUTPUT"
done
