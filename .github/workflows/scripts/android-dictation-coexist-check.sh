#!/usr/bin/env bash
# Emulator smoke: the installed AppBot (stand-in) and the dictation test variant side by side.
# Proves: both MCP servers healthy on SEPARATE ports, separate device identity and tokens, and the installed app's pairing unchanged
# before and after the variant starts. Needs adb, installed/*.apk and variant/*.apk.
set -eu
set -E
trap 'rc=$?; echo "FAIL: command failed (exit $rc) at line $LINENO: $BASH_COMMAND" >&2' ERR
if [[ $# -eq 0 && -z "$(command -v adb || true)" ]]; then echo "SKIP: no adb on PATH; this script only runs inside the emulator job"; exit 0; fi
ORIG=kr.kivilab.appbot.debug
VAR=kr.kivilab.appbot.dictationtest
NS=kr.kivilab.appbot
ORIG_APK="$(ls installed/*.apk | head -n 1)"; VAR_APK="$(ls variant/*.apk | head -n 1)"
adb wait-for-device
adb root >/dev/null 2>&1 || true; adb wait-for-device
[[ "$(adb shell id -u | tr -d '\\r')" == 0 ]] || { echo "FAIL: adb root unavailable on this image (needed to start the unexported service and read prefs)"; exit 1; }
adb shell input keyevent KEYCODE_WAKEUP || true; adb shell wm dismiss-keyguard || true
adb install -r "$ORIG_APK" >/dev/null; adb install -r "$VAR_APK" >/dev/null
for p in $ORIG $VAR; do adb shell pm grant $p android.permission.POST_NOTIFICATIONS || true; done
adb shell pm list packages | tr -d '\\r' | grep -qx "package:$ORIG"
adb shell pm list packages | tr -d '\\r' | grep -qx "package:$VAR"
echo "both packages installed side by side"
adb forward tcp:8765 tcp:8765; adb forward tcp:8865 tcp:8865

start_service() { adb shell am start-foreground-service -n "$1/$NS.McpServer" >/dev/null; }
health() { curl -fsS -m 3 "http://127.0.0.1:$1/health"; }
wait_health() {
  for _ in $(seq 1 40); do health "$1" >/dev/null 2>&1 && return 0; sleep 1; done
  echo "FAIL: no /health on port $1"; adb logcat -d -t 80 | grep -E "AppBot|kivilab|AndroidRuntime|FATAL" | tail -30; return 1
}
field() { python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }
pairing_of() { adb shell "cat /data/data/$1/shared_prefs/appbot.xml 2>/dev/null" | tr -d '\\r' | python3 -c "
import re,sys,hashlib
m=re.search(r'name=\\"named_tokens\\">(.*?)</string>', sys.stdin.read(), re.S)
print(hashlib.sha256((m.group(1) if m else '').encode()).hexdigest())"; }

start_service $ORIG; wait_health 8765
O_BEFORE="$(health 8765)"
O_PAIR_BEFORE="$(pairing_of $ORIG)"
O_ID_BEFORE="$(printf '%s' "$O_BEFORE" | field "d['deviceBridge']['id']")"
echo "installed app before: port 8765 tokenCount=$(printf '%s' "$O_BEFORE" | field "d['tokenCount']") deviceId=$O_ID_BEFORE pairing=$O_PAIR_BEFORE"

start_service $VAR; wait_health 8865
sleep 5
O_AFTER="$(health 8765)"; V_HEALTH="$(health 8865)"
O_PAIR_AFTER="$(pairing_of $ORIG)"; V_PAIR="$(pairing_of $VAR)"
V_ID="$(printf '%s' "$V_HEALTH" | field "d['deviceBridge']['id']")"
O_ID_AFTER="$(printf '%s' "$O_AFTER" | field "d['deviceBridge']['id']")"
echo "variant: port 8865 deviceId=$V_ID pairing=$V_PAIR; installed after: deviceId=$O_ID_AFTER pairing=$O_PAIR_AFTER"
[[ "$(printf '%s' "$O_AFTER" | field "d['mcpPortListening']")" == True ]] || { echo "FAIL: installed app's server not listening after the variant started"; exit 1; }
[[ "$(printf '%s' "$V_HEALTH" | field "d['mcpPortListening']")" == True ]] || { echo "FAIL: variant server not listening"; exit 1; }
[[ "$O_ID_BEFORE" == "$O_ID_AFTER" ]] || { echo "FAIL: installed app's device identity changed"; exit 1; }
[[ "$O_PAIR_BEFORE" == "$O_PAIR_AFTER" ]] || { echo "FAIL: installed app's pairing (named tokens) changed"; exit 1; }
[[ "$V_ID" != "$O_ID_AFTER" ]] || { echo "FAIL: variant shares the installed app's device identity"; exit 1; }
[[ "$V_PAIR" != "$O_PAIR_AFTER" ]] || { echo "FAIL: variant shares the installed app's pairing"; exit 1; }
# the two apps own different listeners
adb shell "ss -ltnp 2>/dev/null || netstat -ltnp 2>/dev/null" | tr -d '\\r' | grep -E ":(8765|8865)\\b" || true
echo "PASS: two MCP servers healthy on 8765 and 8865, separate device identity and pairing, installed app unchanged before and after"
