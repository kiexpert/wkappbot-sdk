#!/usr/bin/env bash
# Builds the exec shell (lib/<abi>/libwksh.so) from the core checkout in ./core into the APK's jniLibs tree.
# This log is public: nothing of the core's source or build output is printed, only results and digests.
# Usage: android-appbot-wksh-build.sh JNILIBS_DIR FIX_COMMIT
set -euo pipefail
if [ $# -lt 2 ]; then echo "usage: $0 JNILIBS_DIR FIX_COMMIT (nothing built)"; exit 0; fi
libs="$(mkdir -p "$1" && cd "$1" && pwd)"
fix="$2"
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
# .NET 8 (this job installs only that SDK).
printf '{ "sdk": { "version": "8.0.100", "rollForward": "latestMinor" } }\n' > "$src/global.json"
export ANDROID_NDK_HOME="${ANDROID_HOME:?}/ndk/27.2.12479018"
if [ ! -d "$ANDROID_NDK_HOME" ]; then
  quiet "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;27.2.12479018" || fail "NDK install"
fi
# temporary: the digests of the unpatched commit, to compare with the ones it was handed over with
for pair in "linux-bionic-arm64 arm64-v8a" "linux-bionic-x64 x86_64"; do
  set -- $pair
  quiet bash "$src/android/build-android.sh" "$1" "$work/base" || fail "base $1"
  echo "unpatched libwksh.so $2: sha256 $(sha256sum "$work/base/lib/$2/libwksh.so" | cut -d' ' -f1)"
done
rm -rf "$src"/android/obj "$src"/android/bin
quiet git -C core cherry-pick --no-commit "$fix" || fail "the byte-copy fix does not apply"
for pair in "linux-bionic-arm64 arm64-v8a" "linux-bionic-x64 x86_64"; do
  set -- $pair
  quiet bash "$src/android/build-android.sh" "$1" "$work/out" || fail "$1"
  mkdir -p "$libs/$2"
  cp "$work/out/lib/$2/libwksh.so" "$libs/$2/libwksh.so"
  digest="$(sha256sum "$libs/$2/libwksh.so" | cut -d' ' -f1)"
  echo "libwksh.so $2: $(stat -c %s "$libs/$2/libwksh.so") bytes, sha256 $digest"
  [ -z "${GITHUB_OUTPUT:-}" ] || echo "${2//-/_}=$digest" >> "$GITHUB_OUTPUT"
done
