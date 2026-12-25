#!/usr/bin/env bash
# Pre-signing audit of the UNSIGNED direct-release APK for the one-time private signing job.
# Read-only: never signs, installs or publishes. Fails closed on any mismatch.
#   usage: android-private-sign-verify.sh UNSIGNED_APK BUILD_TOOLS APK_SHA256 NATIVE_SHA256 LAST_RELEASED_VERSION_CODE
set -euo pipefail
if [[ $# -eq 0 ]]; then
  echo "usage: $0 UNSIGNED_APK BUILD_TOOLS APK_SHA256 NATIVE_SHA256 LAST_RELEASED_VERSION_CODE"; exit 0
fi
[[ $# -eq 5 && -f "$1" && ( -x "$2/aapt2" || -x "$2/aapt" ) && "$3" =~ ^[a-f0-9]{64}$ && "$4" =~ ^[a-f0-9]{64}$ && "$5" =~ ^[0-9]+$ ]] \
  || { echo "bad arguments" >&2; exit 2; }
apk="$1"; tools="$2"; want_sha="$3"; native_sha="$4"; last_version="$5"
fail() { echo "FAIL: $*" >&2; exit 1; }

# 1. exactly the artifact the owner named
got_sha="$(sha256sum "$apk" | cut -d' ' -f1)"
[[ "$got_sha" == "$want_sha" ]] || fail "APK SHA-256 $got_sha differs from the requested $want_sha"

# 2. package, strictly newer versionCode, not debuggable
# Prefer the real build-tools aapt2; plain aapt is the fallback for older tool directories.
if [[ -x "$tools/aapt2" ]]; then aapt="$tools/aapt2"; else aapt="$tools/aapt"; fi
badging="$("$aapt" dump badging "$apk")"
grep -Fq "package: name='kr.kivilab.appbot'" <<< "$badging" || fail "package is not kr.kivilab.appbot"
version="$(sed -n "s/^package: .*versionCode='\([0-9][0-9]*\)'.*/\1/p" <<< "$badging" | head -n 1)"
[[ -n "$version" ]] || fail "no versionCode in badging"
(( version > last_version )) || fail "versionCode $version is not above the last release ($last_version)"
! grep -q '^application-debuggable' <<< "$badging" || fail "APK is debuggable"

# 3. really unsigned: this job is the only signer
if unzip -Z1 "$apk" | grep -Eiq '^META-INF/[^/]+\.(RSA|DSA|EC|SF)$'; then fail "APK already carries a signature"; fi

# 4. offline dictation engine present and exactly the reviewed library
actual="$(unzip -p "$apk" lib/arm64-v8a/libwk_dictation_whisper.so 2>/dev/null | sha256sum | cut -d' ' -f1)"
[[ "$actual" == "$native_sha" ]] || fail "offline engine library digest $actual differs from the reviewed $native_sha"
if unzip -Z1 "$apk" | grep -Eiq '(^|/)(ggml-(tiny|silero)|[^/]*\.(wav|pcm))'; then fail "bundled model or raw audio present"; fi

echo "PASS: unsigned APK verified (versionCode $version, last release $last_version)"
echo "$version"
