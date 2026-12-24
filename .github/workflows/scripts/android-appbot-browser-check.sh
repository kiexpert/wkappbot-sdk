# In-app browser rows. Sourced by android-appbot-mcp-check.sh: needs its $PKG, mcp_tool and cdp.
# Run on its own (no emulator, no helpers) there is nothing to check.
if ! type mcp_tool >/dev/null 2>&1; then echo "SKIP: rows run from android-appbot-mcp-check.sh on the emulator"; return 0 2>/dev/null || exit 0; fi
echo "--- in-app browser: a page process that dies ---"
b_eval() { mcp_tool browser_eval "$(python3 -c 'import json,sys; print(json.dumps({"js":sys.argv[1]}))' "$1")"; }
b_open() { mcp_tool browser_open "$(python3 -c 'import json,sys; print(json.dumps({"url":sys.argv[1]}))' "$1")"; }
app_pid() { adb shell pidof "$PKG" | tr -d '\r'; }
renderer_pids() { adb shell ps -A -o PID,NAME | tr -d '\r' | awk '$2 ~ /webview.*sandboxed_process/ {print $1}'; }
CRASH_PAGE='data:text/html,%3Ctitle%3Ealive%3C/title%3E'
b_open "$CRASH_PAGE" >/dev/null
cdp open "$CRASH_PAGE" --tab 2 >/dev/null
for i in $(seq 1 15); do [ "$(cdp eval document.title --tab 2 | cdp_field result)" = "alive" ] && break; sleep 1; done
[ "$(cdp eval document.title --tab 2 | cdp_field result)" = "alive" ] || { echo "FAIL: the page on slot 2 did not load"; exit 1; }
APP_BEFORE="$(app_pid)"
# Only root may kill a renderer (it runs as an isolated user); adbd restarts, so the port forward is made again.
adb root >/dev/null; adb wait-for-device; adb forward tcp:8765 tcp:8765 >/dev/null
RENDERERS="$(renderer_pids)"
[ -n "$RENDERERS" ] || { echo "FAIL: no WebView renderer process found"; adb shell ps -A -o PID,NAME; exit 1; }
# One eval is still running when the renderer dies.
b_eval 'while(true){}' > browser-crash-inflight.txt 2>&1 &
INFLIGHT=$!
sleep 2
for p in $RENDERERS; do adb shell kill -9 "$p"; done
wait "$INFLIGHT" || true
adb unroot >/dev/null 2>&1 || true; adb wait-for-device; adb forward tcp:8765 tcp:8765 >/dev/null
[ "$(app_pid)" = "$APP_BEFORE" ] || { echo "FAIL: the app died with the page process (pid '$APP_BEFORE' -> '$(app_pid)')"; adb logcat -d -t 200 | grep -iE 'chromium|render|AndroidRuntime|am_proc_died' | tail -20; exit 1; }
grep -q 'page process died' browser-crash-inflight.txt || { echo "FAIL: the eval that was running does not say the page died: $(cat browser-crash-inflight.txt)"; exit 1; }
GONE_TAB="$(cdp eval document.title --tab 2 || true)"
printf '%s' "$GONE_TAB" | grep -q 'page process died' || { echo "FAIL: slot 2 does not say its page died: $GONE_TAB"; exit 1; }
GONE_SDK="$(b_eval document.title || true)"
printf '%s' "$GONE_SDK" | grep -q 'page process died' || { echo "FAIL: the SDK tab does not say its page died: $GONE_SDK"; exit 1; }
b_open "$CRASH_PAGE" | grep -q 'alive' || { echo "FAIL: the SDK tab did not open again after the crash"; exit 1; }
cdp open "$CRASH_PAGE" --tab 2 >/dev/null
for i in $(seq 1 15); do [ "$(cdp eval document.title --tab 2 | cdp_field result)" = "alive" ] && break; sleep 1; done
[ "$(cdp eval document.title --tab 2 | cdp_field result)" = "alive" ] || { echo "FAIL: slot 2 did not open again after the crash"; exit 1; }
[ "$(b_eval document.title)" != "" ] && [ "$(app_pid)" = "$APP_BEFORE" ] || { echo "FAIL: the app did not stay up"; exit 1; }
echo "PASS: a dead page process leaves the app running, running and later calls say so, and both tabs open again"

echo "--- in-app browser: what did nothing says so ---"
WRONG=0
says() { # says <what> <answer> <text the answer must carry>
  if printf '%s' "$2" | grep -q "$3"; then echo "PASS: $1"; else echo "FAIL: $1: $2"; WRONG=1; fi
}
b_click() { mcp_tool browser_click "$(python3 -c 'import json,sys; print(json.dumps({"selector":sys.argv[1]}))' "$1")"; }
b_type() { mcp_tool browser_type "$(python3 -c 'import json,sys; print(json.dumps({"selector":sys.argv[1],"text":sys.argv[2]}))' "$1" "$2")"; }
b_open 'data:text/html,%3Cdiv%20id=d%3Ex%3C/div%3E%3Cinput%20id=i%3E' >/dev/null
says "a click on nothing is refused" "$(b_click '#nope' || true)" '"ok":false,.*no element matches'
says "a click with a broken selector is refused" "$(b_click '[' || true)" '"ok":false,.*not a CSS selector'
says "typing into nothing is refused" "$(b_type '#nope' hi || true)" '"ok":false,.*no element matches'
says "typing into a plain box is refused" "$(b_type '#d' hi || true)" '"ok":false,.*not a text field'
says "a thrown error is reported" "$(b_eval "throw new Error('boom')" || true)" '"ok":false,.*boom'
says "a syntax error is reported" "$(b_eval 'foo(' || true)" '"ok":false,.*SyntaxError'
says "a null result is still a success" "$(b_eval 'null')" '"ok":true'
says "typing Korean arrives whole" "$(b_type '#i' '한글 입력 ✓' >/dev/null; b_eval 'document.getElementById("i").value')" '한글 입력 ✓'
says "cdp click on nothing is refused" "$(cdp click '#nope' --tab 2 || true)" '"ok":false,.*no element matches'
says "cdp eval reports a thrown error" "$(cdp eval "throw new Error('boom')" --tab 2 || true)" '"ok":false,.*boom'
# The page's own handler throws while our script runs: that is the page's error, not a failure of the call.
b_open 'data:text/html,%3Cbutton%20id=b%20onclick=%22throw%20new%20Error(1)%22%3Ego%3C/button%3E' >/dev/null
says "a page's own error does not fail our call" "$(b_eval "document.getElementById('b').click(); null" || true)" '"ok":true'
says "a const from one call is there in the next" "$(b_eval 'const wkKept = 41' >/dev/null; b_eval 'wkKept + 1' || true)" '"result":"42"'
says "a script ending in a comment still answers its value" "$(b_eval '6 * 7 // the answer' || true)" '"result":"42"'
says "a script that navigates away answers ok" "$(b_eval "location.href = 'about:blank'; null" || true)" '"ok":true'
[ "$WRONG" = 0 ] || { adb logcat -d | grep -E 'AppBotBrowser|CONSOLE' | tail -20; exit 1; }
