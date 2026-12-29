#!/usr/bin/env bash
set -euo pipefail
if command -v python3 >/dev/null 2>&1; then py=python3; else py=python; fi

# Pure parser path is also used by the generic Windows changed-script self-test.
# No device, APK, model, credentials or filesystem fixture is accessed without an API argument.
parse() {
  "$py" - "$@" <<'PY'
import json,sys,pathlib

def unique(pairs):
    result={}
    for key,value in pairs:
        if key in result: raise ValueError("duplicate field")
        result[key]=value
    return result

def check(payload,api):
    keys={"api","file_key_available","ctime_available","files_state","surrogate_created",
          "replacement_discarded","corruption_rejected","mic_permission","actual_jni_loaded","cleanup"}
    if set(payload)!=keys or type(payload["api"]) is not int or payload["api"]!=api:
        raise ValueError("API/schema mismatch")
    if any(type(payload[k]) is not bool for k in keys-{"api","files_state"}):
        raise ValueError("nonboolean field")
    strong=payload["file_key_available"] and payload["ctime_available"]
    if (payload["files_state"]!=("VERIFIED" if strong else "VERIFIED_IDENTITY_UNAVAILABLE")
            or payload["surrogate_created"] is not strong or payload["replacement_discarded"] is not strong
            or not payload["corruption_rejected"] or payload["mic_permission"]
            or payload["actual_jni_loaded"] or not payload["cleanup"]):
        raise ValueError("platform proof inconsistent or unsafe")
    return payload

def parse_log(text,api):
    lines=text.splitlines()
    if [x.strip() for x in lines if x.startswith("INSTRUMENTATION_CODE:")]!=["INSTRUMENTATION_CODE: -1"]:
        raise ValueError("instrumentation did not report success")
    if any("FAIL:" in x or "INSTRUMENTATION_FAILED" in x for x in lines):
        raise ValueError("instrumentation failure")
    marker="STREAM_MODEL_PLATFORM_PROOF_JSON: "
    payloads=[x.split(marker,1)[1] for x in lines if marker in x]
    if len(payloads)!=1: raise ValueError("missing/duplicate evidence")
    return check(json.loads(payloads[0],object_pairs_hook=unique),api)

if sys.argv[1]=="--self-test":
    def log(r):
        return "STREAM_MODEL_PLATFORM_PROOF_JSON: "+json.dumps(r)+"\nINSTRUMENTATION_CODE: -1\n"
    strong=dict(api=34,file_key_available=True,ctime_available=True,files_state="VERIFIED",
                surrogate_created=True,replacement_discarded=True,corruption_rejected=True,
                mic_permission=False,actual_jni_loaded=False,cleanup=True)
    weak=dict(strong,ctime_available=False,files_state="VERIFIED_IDENTITY_UNAVAILABLE",
              surrogate_created=False,replacement_discarded=False)
    if parse_log(log(strong),34)!=strong or parse_log(log(weak),34)!=weak:
        raise AssertionError("valid capability proof rejected")
    negatives=[log(dict(strong,cleanup=False)),log(dict(weak,surrogate_created=True)),
               log(dict(strong,actual_jni_loaded=True)),log(dict(strong,corruption_rejected=False)),
               log(dict(strong,api=36)),log(dict(strong,ctime_available="true")),
               log(strong)+log(strong),log(strong)+"FAIL: synthetic\n","INSTRUMENTATION_CODE: -1\n"]
    for text in negatives:
        try: parse_log(text,34)
        except (ValueError,TypeError): pass
        else: raise AssertionError("bad capability proof accepted")
    print("PASS pure platform-proof parser 2 valid / 9 rejected; no Android device accessed")
else:
    r=parse_log(pathlib.Path(sys.argv[2]).read_text(),int(sys.argv[1]))
    print("PASS disposable platform identity capability; actual JNI not loaded:",json.dumps(r,sort_keys=True))
PY
}
# A loaded emulator can lose its system server during an install. Only the install repeats, and only for that;
# a refused APK or a failed assertion is red at once.
package_service_up() { "${device[@]}" shell service check package 2>/dev/null | grep -q ': found'; }
wait_for_package_service() {
  local i
  for ((i = 0; i < 60; i++)); do
    if package_service_up; then return 0; fi
    sleep "${SERVICE_POLL_SECONDS:-2}"
  done
  echo 'package service did not come back' >&2
  return 1
}
install_apk() {
  local try out
  for try in 1 2 3; do
    wait_for_package_service || return 1
    if out=$("${device[@]}" install --no-streaming "$1" 2>&1); then printf '%s\n' "$out"; return 0; fi
    printf '%s\n' "$out" >&2
    grep -qE "Broken pipe|Can't find service: package|Failure calling service package" <<<"$out" || return 1
    echo "package service went away during install (try $try of 3)" >&2
  done
  return 1
}
install_self_test() {
  local want="" rc tries seen
  seen=$(mktemp) # the tries are counted in a file: install runs in a command substitution
  fake() {
    if [[ "$1" == shell ]]; then echo 'Service package: found'; return 0; fi
    printf x >>"$seen"
    if [[ $(wc -c <"$seen") -le $broken ]]; then echo "$failure"; return 1; fi
    echo Success
  }
  local device=(fake) broken failure
  for want in '0 pipe 0 1' '2 pipe 0 3' '3 pipe 1 3' '1 refused 1 1'; do
    read -r broken failure rc tries <<<"$want"
    [[ $failure == pipe ]] && failure='cmd: Failure calling service package: Broken pipe (32)' || failure='Failure [INSTALL_FAILED_VERSION_DOWNGRADE]'
    : >"$seen"
    local got=0
    install_apk app.apk >/dev/null 2>&1 || got=1
    [[ $got -eq $rc && $(wc -c <"$seen") -eq $tries ]] || { echo "FAIL: install case '$want' gave rc=$got after $(wc -c <"$seen") tries" >&2; rm -f "$seen"; return 1; }
  done
  rm -f "$seen"
  echo 'PASS install repeats only while the package service is gone, at most 3 times'
}
if [[ $# -eq 0 ]]; then parse --self-test; install_self_test; exit 0; fi
if [[ $# -ne 1 || ! "$1" =~ ^(34|36)$ ]]; then echo 'Require disposable emulator API 34 or 36' >&2;exit 2;fi
expected_api="$1"
app="android-appbot/app/build/outputs/apk/debug/app-debug.apk"
proof="android-appbot/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
test -f "$app" && test -f "$proof"
mapfile -t devices < <(adb devices | tr -d '\r' | awk 'NR>1 && NF')
[[ ${#devices[@]} -eq 1 && "${devices[0]}" =~ ^(emulator-[0-9]+)[[:space:]]+device$ ]] || { echo 'Require one disposable emulator, refuse physical ADB device' >&2;exit 2; }
serial="${BASH_REMATCH[1]}"
device=(adb -s "$serial")
[[ "$("${device[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == "1" ]]
[[ "$("${device[@]}" shell getprop ro.build.version.sdk | tr -d '\r')" == "$expected_api" ]]
install_apk "$app"
install_apk "$proof"
runner='kr.kivilab.appbot.debug.test/kr.kivilab.appbot.StreamModelIdentityInstrumentation'
"${device[@]}" shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$runner (target=kr.kivilab.appbot.debug)"
log=$(mktemp)
trap 'rm -f "$log"' EXIT
"${device[@]}" shell am instrument -w -r "$runner" | tee "$log"
parse "$expected_api" "$log"
