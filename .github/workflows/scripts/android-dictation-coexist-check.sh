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
[[ "$(adb shell id -u | tr -d '\r')" == 0 ]] || { echo "FAIL: adb root unavailable on this image (needed to start the unexported service and read prefs)"; exit 1; }
adb shell input keyevent KEYCODE_WAKEUP || true; adb shell wm dismiss-keyguard || true
adb install -r "$ORIG_APK" >/dev/null; adb install -r "$VAR_APK" >/dev/null
for p in $ORIG $VAR; do adb shell pm grant $p android.permission.POST_NOTIFICATIONS || true; done
adb shell pm list packages | tr -d '\r' | grep -qx "package:$ORIG"
adb shell pm list packages | tr -d '\r' | grep -qx "package:$VAR"
echo "both packages installed side by side"
adb forward tcp:8765 tcp:8765; adb forward tcp:8865 tcp:8865

start_service() { adb shell am start-foreground-service -n "$1/$NS.McpServer" >/dev/null; }
health() { curl -fsS -m 3 "http://127.0.0.1:$1/health"; }
wait_health() {
  for _ in $(seq 1 40); do health "$1" >/dev/null 2>&1 && return 0; sleep 1; done
  echo "FAIL: no /health on port $1"; adb logcat -d -t 80 | grep -E "AppBot|kivilab|AndroidRuntime|FATAL" | tail -30; return 1
}
field() { python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }
pairing_of() { adb shell "cat /data/data/$1/shared_prefs/appbot.xml 2>/dev/null" | tr -d '\r' | python3 -c "
import re,sys,hashlib
m=re.search(r'name=\"named_tokens\">(.*?)</string>', sys.stdin.read(), re.S)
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
# Real credential isolation (not a digest of two possibly empty stores): each app's own bearer token must authenticate on its own
# port and be refused (401) by the other app. Without any token both refuse.
token_of() { adb shell "cat /data/data/$1/shared_prefs/appbot.xml" | tr -d '\r' | python3 -c "
import sys,re,json,html
m=re.search(r'name=\"named_tokens\">(.*?)</string>', sys.stdin.read(), re.S)
t=json.loads(html.unescape(m.group(1))) if m else []
print(t[0]['token'] if t else '', end='')"; }
T_ORIG="$(token_of $ORIG)"; T_VAR="$(token_of $VAR)"
[[ -n "$T_ORIG" && -n "$T_VAR" ]] || { echo "FAIL: an app has no pairing token (orig:${#T_ORIG} variant:${#T_VAR} chars)"; exit 1; }
[[ "$T_ORIG" != "$T_VAR" ]] || { echo "FAIL: both apps share one token"; exit 1; }
BODY='{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
code() { curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' ${2:+-H "Authorization: Bearer $2"} --data "$BODY" "http://127.0.0.1:$1/mcp"; }
c1="$(code 8765 "$T_ORIG")"; c2="$(code 8865 "$T_VAR")"; c3="$(code 8865 "$T_ORIG")"; c4="$(code 8765 "$T_VAR")"; c5="$(code 8765)"; c6="$(code 8865)"
echo "tools/list: orig-token@8765=$c1 variant-token@8865=$c2 orig-token@8865=$c3 variant-token@8765=$c4 no-token@8765=$c5 no-token@8865=$c6"
[[ "$c1" == 200 && "$c2" == 200 ]] || { echo "FAIL: an app refused its own token"; exit 1; }
[[ "$c3" == 401 && "$c4" == 401 && "$c5" == 401 && "$c6" == 401 ]] || { echo "FAIL: a foreign or missing token was accepted"; exit 1; }
echo "PASS: each app's own token works only on its own port (pairing credentials are isolated); installed app's tokens unchanged before and after"
echo "NOTE: this proves port/launch isolation, identity and credential isolation; a full new-client pairing flow on the variant is part of the Fold5 check"
