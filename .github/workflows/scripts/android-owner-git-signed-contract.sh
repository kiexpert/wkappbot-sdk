#!/usr/bin/env bash
# Non-mutating APK audit. Cannot sign, publish, install, or contact a device.
set -euo pipefail
if [[ $# -eq 0 ]]; then echo "usage: $0 SIGNED_APK ANDROID_BUILD_TOOLS EXPECTED_VERSION_CODE"; exit 0; fi
[[ $# -eq 3 && -f "$1" && -x "$2/aapt" && -x "$2/apksigner" && "$3" =~ ^[0-9]+$ ]]
apk="$1"
tools="$2"
version="$3"
# Baseline package / persistent official signing identity, independently verified from the live signed release.
[[ "$version" -gt 450 ]]
expected=25ba015503b7de8e55a018d0756923afbf17a851aa0d461825ddb75926519f02
certs="$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/.*Signer #[0-9][0-9]* certificate SHA-256 digest: //p')"
[[ "$certs" == "$expected" ]] || { echo 'Unexpected official signing certificate' >&2; exit 1; }
badging="$("$tools/aapt" dump badging "$apk")"
grep -Fq "package: name='kr.kivilab.appbot' versionCode='$version'" <<< "$badging"
! grep -q '^application-debuggable' <<< "$badging"
decoded="$("$tools/aapt" dump xmltree "$apk" AndroidManifest.xml)"
grep -q 'OwnerGitEnrollmentActivity' <<< "$decoded"
! grep -Eq 'DebugSkipAdFixtureActivity|DebugImeFixtureActivity|GitLabLauncherActivity' <<< "$decoded"
dir="$(mktemp -d)"
trap 'rm -rf "$dir"' EXIT
for name in SOURCE.txt libgit2-COPYING libgit2-AUTHORS mbedtls-LICENSE everest-NOTICE.md p256-m-NOTICE.md; do
    unzip -p "$apk" "assets/native-git/$name" > "$dir/$name"
    [[ -s "$dir/$name" ]]
done
grep -Fq '49e408b3208bc3093757a1c2db938d3590f3f412' "$dir/SOURCE.txt"
grep -Fq 'mbedtls-3.6.8.tar.bz2' "$dir/SOURCE.txt"
grep -Fq 'LINKING EXCEPTION' "$dir/libgit2-COPYING"
grep -Fq 'Apache License' "$dir/mbedtls-LICENSE"
for abi in arm64-v8a x86_64; do
    so="$dir/$abi.so"
    unzip -p "$apk" "lib/$abi/libwk_git_android.so" > "$so"
    readelf --dyn-syms -W "$so" > "$dir/exports"
    grep -q 'Java_kr_kivilab_appbot_OwnerGitWorkspace_nativeOperation' "$dir/exports"
    readelf -h "$so" > "$dir/header"
    if [[ "$abi" == arm64-v8a ]]; then grep -q 'AArch64' "$dir/header"; else grep -q 'X86-64' "$dir/header"; fi
    strings "$so" > "$dir/strings"
    if grep -Eq 'WKAPPBOT_SYNTHETIC_ONLY|https://127[.]0[.]0[.]1:|/fixture[.]git' "$dir/strings"; then
        echo "Fixture capability present in official $abi library" >&2
        exit 1
    fi
done
echo "PASS: signed official package/version, unchanged signer and both genuine fixture-free Android JNI ABIs"
