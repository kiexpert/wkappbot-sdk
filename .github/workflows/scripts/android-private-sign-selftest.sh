#!/usr/bin/env bash
# Selftest for android-private-sign-verify.sh. The fixture "APK" is a zip with the one native library the script
# reads; aapt is a stub that prints canned badging. This proves the script's decisions, not aapt's parsing.
set -euo pipefail
command -v zip >/dev/null || { echo "SKIP: zip is not installed on this machine (the private-sign workflow runs this on ubuntu)"; exit 0; }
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

# ---- real build-tools aapt2, when the runner has one: a genuine minimal APK, not a stub ----
real_tools="$(ls -d "${ANDROID_HOME:-/usr/local/lib/android/sdk}"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1 || true)"
if [[ -n "$real_tools" && -x "${real_tools}aapt2" ]]; then
  jar="$(ls "${ANDROID_HOME:-/usr/local/lib/android/sdk}"/platforms/android-*/android.jar | sort -V | tail -n 1)"
  cat > "$work/AndroidManifest.xml" <<'M'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="kr.kivilab.appbot"><application/></manifest>
M
  "${real_tools}aapt2" link -I "$jar" --manifest "$work/AndroidManifest.xml" --version-code 777 --version-name 7.13.1 -o "$work/real.apk"
  (cd "$work/z" && rm -rf META-INF lib/arm64-v8a/ggml-tiny.bin && zip -qr "$work/real.apk" lib)
  rsha="$(sha256sum "$work/real.apk" | cut -d' ' -f1)"
  rc=0; bash "$verify" "$work/real.apk" "${real_tools%/}" "$rsha" "$native" 450 >/dev/null 2>&1 || rc=$?
  [[ "$rc" == 0 ]] || { echo "SELFTEST FAIL: real aapt2 rejected a good minimal APK (rc=$rc)"; bash "$verify" "$work/real.apk" "${real_tools%/}" "$rsha" "$native" 450 || true; exit 1; }
  rc=0; bash "$verify" "$work/real.apk" "${real_tools%/}" "$rsha" "$native" 777 >/dev/null 2>&1 || rc=$?
  [[ "$rc" == 1 ]] || { echo "SELFTEST FAIL: real aapt2 accepted a versionCode that is not above the last release"; exit 1; }
  echo "ok: real aapt2 ($(basename "${real_tools%/}")) agrees on a real minimal APK"
else
  echo "note: no real build-tools aapt2 on this machine; stub-only run"
fi

# ---- approval binding ----
recip="age1$(printf 'a%.0s' $(seq 1 58))"
fp="$(printf '%s' "$recip" | sha256sum | cut -d' ' -f1)"
appr="$work/approval.json"
printf '{"approvals":[]}' > "$appr"
approve() { bash "$here/android-private-sign-approve.sh" "$appr" "$@" >/dev/null 2>&1; }
! approve 123 "$sha" "$recip" || { echo "SELFTEST FAIL: empty approval file approved a dispatch"; exit 1; }
printf '{"approvals":[{"run_id":"123","apk_sha256":"%s","recipient_sha256":"%s"}]}' "$sha" "$fp" > "$appr"
approve 123 "$sha" "$recip" || { echo "SELFTEST FAIL: matching approval refused"; exit 1; }
! approve 124 "$sha" "$recip" || { echo "SELFTEST FAIL: other run id approved"; exit 1; }
! approve 123 "$(printf z | sha256sum | cut -d' ' -f1)" "$recip" || { echo "SELFTEST FAIL: other APK sha approved"; exit 1; }
! approve 123 "$sha" "age1$(printf 'b%.0s' $(seq 1 58))" || { echo "SELFTEST FAIL: other recipient approved"; exit 1; }
echo "ok: approval binds run id, APK SHA-256 and recipient fingerprint"

# ---- no-credential regression: the dispatch path with the environment secret absent exits before any signing step ----
shim="$work/shim"; mkdir -p "$shim/tools"
for t in zipalign apksigner; do printf '#!/usr/bin/env bash\ntouch "%s/CALLED-%s"\n' "$shim" "$t" > "$shim/tools/$t"; chmod +x "$shim/tools/$t"; done
printf '#!/usr/bin/env bash\ntouch "%s/CALLED-age"\n' "$shim" > "$shim/age"; chmod +x "$shim/age"
common=(RUN_ID=123 APK_SHA="$sha" RECIP="$recip" APPROVAL_FILE="$appr" BUILD_TOOLS="$shim/tools" UNSIGNED_APK="$work/f.apk" BASELINE_SIGNER_SHA256=00 WORK="$work/w")
mkdir -p "$work/w"
for mode in gate sign; do
  rc=0; env -i PATH="$shim:$PATH" "${common[@]}" bash "$here/android-private-sign-run.sh" "$mode" >/dev/null 2>&1 || rc=$?
  [[ "$rc" == 1 ]] || { echo "SELFTEST FAIL: $mode without secrets did not exit 1 (rc=$rc)"; exit 1; }
done
rc=0; env -i PATH="$shim:$PATH" KS="" KP="x" "${common[@]}" bash "$here/android-private-sign-run.sh" sign >/dev/null 2>&1 || rc=$?
[[ "$rc" == 1 ]] || { echo "SELFTEST FAIL: sign with an empty keystore did not exit 1"; exit 1; }
ls "$shim"/CALLED-* >/dev/null 2>&1 && { echo "SELFTEST FAIL: a signing tool ran without the environment secret"; ls "$shim"/CALLED-*; exit 1; }
[[ ! -e "$work/w/release.keystore" ]] || { echo "SELFTEST FAIL: keystore file written without a secret"; exit 1; }
# gate with secrets but no approval: still stops before any key step
rc=0; env -i PATH="$shim:$PATH" KS="a2V5" KP="x" "${common[@]}" APPROVAL_FILE="$work/approval-empty.json" bash "$here/android-private-sign-run.sh" gate >/dev/null 2>&1 || rc=$?
[[ "$rc" != 0 ]] || { echo "SELFTEST FAIL: gate passed without an approval file"; exit 1; }
echo "ok: with the secret absent (or approval missing) the signer path exits before any signing tool or key file"
echo "PASS: android-private-sign selftest"
