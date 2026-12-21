#!/usr/bin/env bash
# Prints the identity facts of an APK for review (no signing, no secrets). usage: android-private-sign-facts.sh APK BUILD_TOOLS
set -euo pipefail
if [[ $# -eq 0 ]]; then echo "usage: $0 APK BUILD_TOOLS"; exit 0; fi
[[ $# -eq 2 && -f "$1" ]] || { echo "usage: $0 APK BUILD_TOOLS"; exit 2; }
apk="$1"; tools="$2"
if [[ -x "$tools/aapt2" ]]; then aapt="$tools/aapt2"; else aapt="$tools/aapt"; fi
badging="$("$aapt" dump badging "$apk")"
echo "file: $(basename "$apk")"
echo "apk_sha256: $(sha256sum "$apk" | cut -d' ' -f1)"
echo "package: $(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<< "$badging" | head -n 1)"
echo "versionCode: $(sed -n "s/^package: .*versionCode='\([0-9]*\)'.*/\1/p" <<< "$badging" | head -n 1)"
echo "debuggable: $(grep -q '^application-debuggable' <<< "$badging" && echo yes || echo no)"
echo "signature_files: $(unzip -Z1 "$apk" | grep -Eic '^META-INF/[^/]+\.(RSA|DSA|EC|SF)$' || true)"
echo "engine_lib_sha256: $(unzip -p "$apk" lib/arm64-v8a/libwk_dictation_whisper.so 2>/dev/null | sha256sum | cut -d' ' -f1) ($(unzip -Z1 "$apk" | grep -c 'libwk_dictation_whisper.so' || true) copies)"
