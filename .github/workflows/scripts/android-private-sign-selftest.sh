#!/usr/bin/env bash
# Selftest for android-private-sign-verify.sh. The fixture "APK" is a zip with the one native library the script
# reads; aapt is a stub that prints canned badging. This proves the script's decisions, not aapt's parsing.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
verify="$here/android-private-sign-verify.sh"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p "$work/tools" "$work/z/lib/arm64-v8a" "$work/z/META-INF"
printf 'reviewed-native-fixture' > "$work/z/lib/arm64-v8a/libwk_dictation_whisper.so"
native="$(sha256sum "$work/z/lib/arm64-v8a/libwk_dictation_whisper.so" | cut -d' ' -f1)"
cat > "$work/tools/aapt" <<'S'
#!/usr/bin/env bash
cat "$(dirname "$0")/badging.txt"
S
chmod +x "$work/tools/aapt"
badging() { printf "package: name='%s' versionCode='%s' versionName='7.13.1'\n%s\n" "$1" "$2" "${3:-}" > "$work/tools/badging.txt"; }
mkapk() { (cd "$work/z" && rm -f "$work/f.apk" && zip -qr "$work/f.apk" lib "${@}"); sha256sum "$work/f.apk" | cut -d' ' -f1; }
expect() { # name want_rc args...
  local name="$1" want="$2"; shift 2
  local rc=0; bash "$verify" "$work/f.apk" "$work/tools" "$@" >/dev/null 2>&1 || rc=$?
  [[ "$rc" == "$want" ]] || { echo "SELFTEST FAIL: $name (rc=$rc, want $want)"; exit 1; }
  echo "ok: $name"
}
badging kr.kivilab.appbot 500; sha="$(mkapk)"
expect "good unsigned APK passes" 0 "$sha" "$native" 450
expect "wrong APK sha rejected" 1 "$(printf 'x' | sha256sum | cut -d' ' -f1)" "$native" 450
expect "same versionCode as last release rejected" 1 "$sha" "$native" 500
expect "lower versionCode rejected" 1 "$sha" "$native" 900
expect "wrong native digest rejected" 1 "$sha" "$(printf 'y' | sha256sum | cut -d' ' -f1)" 450
badging com.other.app 500; expect "wrong package rejected" 1 "$sha" "$native" 450
badging kr.kivilab.appbot 500 "application-debuggable"; expect "debuggable rejected" 1 "$sha" "$native" 450
badging kr.kivilab.appbot 500; echo x > "$work/z/META-INF/CERT.RSA"; sha2="$(mkapk META-INF)"
expect "already-signed APK rejected" 1 "$sha2" "$native" 450
rm "$work/z/META-INF/CERT.RSA"; echo x > "$work/z/lib/arm64-v8a/ggml-tiny.bin"; sha3="$(mkapk)"
expect "bundled model rejected" 1 "$sha3" "$native" 450
echo "PASS: android-private-sign-verify selftest"
