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
if [[ $# -eq 0 ]]; then parse --self-test; exit 0; fi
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
"${device[@]}" install --no-streaming "$app"
"${device[@]}" install --no-streaming "$proof"
runner='kr.kivilab.appbot.debug.test/kr.kivilab.appbot.StreamModelIdentityInstrumentation'
"${device[@]}" shell pm list instrumentation | tr -d '\r' | grep -Fx "instrumentation:$runner (target=kr.kivilab.appbot.debug)"
log=$(mktemp)
trap 'rm -f "$log"' EXIT
"${device[@]}" shell am instrument -w -r "$runner" | tee "$log"
parse "$expected_api" "$log"
