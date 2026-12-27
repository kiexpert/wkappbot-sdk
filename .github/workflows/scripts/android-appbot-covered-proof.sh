#!/usr/bin/env bash
# Proves, over the app's own MCP server, what a11y_tree / a11y_windows / app_launch answer for a covered app.
# Runs after android-appbot-covered-probe.sh in the same emulator (both APKs installed).
set -eu
if ! command -v adb >/dev/null 2>&1; then echo "SKIP: no adb on PATH -- runs only inside android-appbot-covered.yml"; exit 0; fi
PKG=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
T=com.kakao.talk
FIX=$T/kr.kivilab.appbot.kakaofixture.FixtureActivity
enable_a11y() {
  adb shell settings delete secure enabled_accessibility_services >/dev/null
  sleep 1
  adb shell settings put secure enabled_accessibility_services "$PKG/$NS.AppBotA11yService"
  adb shell settings put secure accessibility_enabled 1
  sleep 4
}
front() { adb shell am start -W --display 0 -n "$FIX" --es screen exact-tree >/dev/null; sleep 3; }
cover() { adb shell am start -W --display 0 -a android.settings.SETTINGS >/dev/null; sleep 3; }
reset() { adb shell am force-stop $T; adb shell am force-stop com.android.settings; adb shell input keyevent HOME; sleep 2; }
fail() { echo "FAIL: $*"; exit 1; }

reset
enable_a11y
adb shell run-as $PKG touch files/gate-bypass
adb shell am broadcast -n "$PKG/$NS.DebugCoveredProbeReceiver" --es case serve >/dev/null
TOKEN="$(adb shell am broadcast -n "$PKG/$NS.DebugTokenReceiver" | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
[ -n "$TOKEN" ] || fail "no client token"
adb forward tcp:8765 tcp:8765
for i in $(seq 1 30); do curl -fsS http://127.0.0.1:8765/health >/dev/null 2>&1 && break; sleep 1; done
tool() {
  curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}" http://127.0.0.1:8765/mcp |
    python3 -c 'import json,sys; print(json.load(sys.stdin)["result"]["content"][0]["text"])'
}
# $1 label, $2 answer, $3 python assertions on d (the parsed answer)
check() {
  echo "-- $1: $(printf '%s' "$2" | head -c 900)"
  printf '%s' "$2" | python3 -c "import json,re,sys; d=json.JSONDecoder().raw_decode(sys.stdin.read())[0]; $3" || fail "$1"
  echo "PASS: $1"
}
# how often the synthetic editor text is in any file the app wrote
stored() { sleep 2; adb shell "run-as $PKG grep -r -o SYNTHETIC_EDITOR_VALUE . 2>/dev/null | wc -l" | tr -d '\r '; }

front
check "live read" "$(tool a11y_tree "{\"package\":\"$T\",\"compact\":true}")" \
  'assert d["obtained"]=="live-display-0",d; assert any("SYNTHETIC_EDITOR_VALUE" in x for x in d["lines"]),d'
cover
BEFORE="$(stored)"
CACHED='assert d["obtained"]=="cached" and d["live"] is False and d["ageMs"]>0 and "windowId" not in d,d; t="\n".join(d["lines"]); assert "SYNTHETIC_EDITOR_VALUE" in t,d; assert "SYNTHETIC_PASSWORD" not in t and "SYNTHETIC_HIDDEN" not in t and "secret field" in t,d; assert not any(re.match(r"0(\.\d+)* ",x) for x in d["lines"]),d'
check "covered read is cached and marked" "$(tool a11y_tree "{\"package\":\"$T\"}")" "$CACHED"
check "covered snapshot is cached and marked" "$(tool a11y_snapshot "{\"package\":\"$T\"}")" "$CACHED"
check "a11y_windows lists it apart from the live windows" "$(tool a11y_windows '{}')" \
  "assert not any(w['packageName']=='$T' for w in d['windows']),d; c=[x for x in d['covered'] if x['packageName']=='$T']; assert len(c)==1 and c[0]['obtained']=='cached' and c[0]['live'] is False and c[0]['ageMs']>0,d"
check "a named display is never answered from the cache" "$(tool a11y_tree "{\"package\":\"$T\",\"displayId\":0}")" 'assert d["error"]=="no_window",d'
AFTER="$(stored)"
echo "stored copies of the editor text before/after the cached answers: $BEFORE/$AFTER"
[ "$BEFORE" = "$AFTER" ] || fail "a cached answer was written to disk"
adb shell "run-as $PKG grep -r -l 'cached tree of a covered app' ." | grep -q . || fail "the session log did not record the cached call's placeholder"
echo "PASS: cached text is not logged"
enable_a11y
check "restarting the accessibility service drops the cache" "$(tool a11y_tree "{\"package\":\"$T\"}")" 'assert d["error"]=="no_window",d'

# A system-owned second display (what a11y can see; see android-appbot-mcp-check.sh)
reset
adb emu multidisplay add 1 1080 1920 320 0
sleep 5
enable_a11y
DISP="$(adb shell dumpsys display | tr -d '\r' | python3 -c 'import re,sys; ids=sorted(set(int(i) for i in re.findall(r"mDisplayId=(\d+)",sys.stdin.read()))-{0}); print(ids[-1] if ids else "")')"
[ -n "$DISP" ] || fail "no second display"
focus() { adb shell dumpsys window | tr -d '\r' | grep -o 'mTopFocusedDisplayId=[0-9]*' | head -1; }
front
check "an app on screen is not moved" "$(tool app_launch "{\"packageName\":\"$T\",\"displayId\":$DISP}")" 'assert d["error"]=="already_visible" and d["displayId"]==0,d'
cover
settings_window() { tool a11y_windows '{}' | python3 -c 'import json,sys; d=json.JSONDecoder().raw_decode(sys.stdin.read())[0]; print([(w["displayId"],w["bounds"]) for w in d["windows"] if w["packageName"]=="com.android.settings"])'; }
W0="$(settings_window)"; F0="$(focus)"
check "covered app opened on the empty second display" "$(tool app_launch "{\"packageName\":\"$T\",\"displayId\":$DISP}")" \
  "assert d['ok'] and d['displayId']==$DISP and d['obtained']=='live-display-$DISP',d"
W1="$(settings_window)"; F1="$(focus)"
echo "foreground window before/after: $W0 / $W1 ; focus before/after: $F0 / $F1"
[ "$W0" = "$W1" ] || fail "the foreground window changed"
check "its tree is live there" "$(tool a11y_tree "{\"package\":\"$T\",\"displayId\":$DISP,\"compact\":true}")" "assert d['obtained']=='live-display-$DISP',d"
OTHER="$(tool app_list '{}' | python3 -c 'import json,sys; d=json.JSONDecoder().raw_decode(sys.stdin.read())[0]; have={a["package"] for a in d["apps"]}; print(next((p for p in ["com.google.android.deskclock","com.google.android.contacts","com.google.android.apps.messaging","com.android.chrome"] if p in have),""))')"
[ -n "$OTHER" ] || fail "no third app to test a busy display"
check "a display showing an app is not covered ($OTHER)" "$(tool app_launch "{\"packageName\":\"$OTHER\",\"displayId\":$DISP}")" 'assert d["error"]=="display_busy",d'
check "unknown display" "$(tool app_launch "{\"packageName\":\"$OTHER\",\"displayId\":99}")" 'assert d["error"]=="no_such_display",d'
adb emu multidisplay del 1 >/dev/null 2>&1 || true
sleep 3

# Split screen: AppBot cannot enter it (probe above). Try the shell's own command to see how a split is labelled.
reset; enable_a11y; front; cover
TASK="$(adb shell am stack list | tr -d '\r' | sed -n "s/.*taskId=\([0-9]*\): $T\/.*/\1/p" | head -1)"
adb shell dumpsys activity service SystemUIService WMShell splitscreen moveToSideStage "$TASK" 1 || true
sleep 5
SPLIT="$(tool a11y_tree "{\"package\":\"$T\",\"compact\":true}")"
if printf '%s' "$SPLIT" | grep -q '"obtained":"split"'; then echo "PASS: split screen is labelled split"
else echo "SPLIT NOT PROVEN (task '$TASK'): $(printf '%s' "$SPLIT" | head -c 300)"; fi
reset
