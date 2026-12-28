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
echo "--- in-app browser: an open answers about its own page ---"
# A small site on the runner; the debug build may talk plain http to the emulator's host (10.0.2.2).
cat > browser-site.py <<'SITE'
import http.server, time
class Page(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        print("GET " + self.path, flush=True)
        if self.path.startswith("/redirect"):
            self.send_response(302); self.send_header("Location", "/landed"); self.end_headers(); return
        if self.path.startswith("/slow"):
            time.sleep(4)
        name = self.path.strip("/").split("?")[0] or "root"
        body = ("<title>site-%s</title>ok" % name).encode()
        self.send_response(200); self.send_header("Content-Type", "text/html"); self.send_header("Content-Length", str(len(body))); self.end_headers()
        self.wfile.write(body)
    def log_message(self, *a): pass
http.server.ThreadingHTTPServer(("127.0.0.1", 8791), Page).serve_forever()
SITE
python3 browser-site.py > browser-site.log 2>&1 &
SITE_PID=$!
SITE_URL=http://10.0.2.2:8791
for i in $(seq 1 50); do curl -s -o /dev/null http://127.0.0.1:8791/ready && break; sleep 0.2; done
says "cdp open in a numbered tab waits for the page" "$(cdp open "$SITE_URL/slow-tab" --tab 3 || true)" '"finished":true'
says "cdp open in a numbered tab names the page it got" "$(cdp open "$SITE_URL/slow-title" --tab 3 || true)" 'site-slow-title'
says "a redirect in a numbered tab says where it went" "$(cdp open "$SITE_URL/redirect" --tab 3 || true)" 'landed'
says "a redirect in the SDK tab says where it went" "$(b_open "$SITE_URL/redirect" || true)" '"redirectedTo":.*landed'
says "a page that cannot be reached is reported" "$(cdp open 'http://10.0.2.2:9/' --tab 3 || true)" '"error"'
# Two callers on one tab: the second starts once the site has seen the first one's request.
b_open "$SITE_URL/slow-first" > browser-first.txt 2>&1 &
FIRST=$!
for i in $(seq 1 50); do grep -q 'GET /slow-first' browser-site.log && break; sleep 0.2; done
SECOND="$(b_open "$SITE_URL/second" || true)"
wait "$FIRST" || true
says "the second caller gets its own page" "$SECOND" 'site-second'
says "the first caller is told its page was replaced" "$(cat browser-first.txt)" 'another call opened'
says "a jump inside the same page still answers" "$(b_open "$SITE_URL/second#part" || true)" '"finished":true'
kill "$SITE_PID" 2>/dev/null || true
echo "--- in-app browser: tabs ---"
TAB_PAGE='data:text/html,%3Ctitle%3Et%3C/title%3E'
for n in 2 3 4 5 6 7 8 9; do cdp open "$TAB_PAGE" --tab "$n" >/dev/null; done
cdp eval 1 --tab 2 >/dev/null # tab 2, opened first, is the one being used
says "when all tabs are taken, the one in use is not recycled" "$(cdp open "$TAB_PAGE" --tab 0 || true)" '"slot":3'
says "cdp close closes a tab" "$(cdp close --tab 9 || true)" '"ok":true'
says "a closed tab is gone" "$(cdp eval 1 --tab 9 || true)" 'no browser tab in slot 9'
says "closing a tab that is not there says so" "$(cdp close --tab 9 || true)" 'no browser tab in slot 9'
says "the SDK tab is never closed" "$(cdp close --tab 1 || true)" 'SDK tab'
says "a new tab takes the free number" "$(cdp open "$TAB_PAGE" --tab 0 || true)" '"slot":9'
for n in 3 4 5 6 7 8 9; do cdp close --tab "$n" >/dev/null 2>&1 || true; done
echo "--- in-app browser: a script that answers a promise ---"
b_open 'data:text/html,%3Ctitle%3Ep%3C/title%3E' >/dev/null
says "eval waits for a promise and answers its value" "$(b_eval 'new Promise(function(r){setTimeout(function(){r(6*7)},300)})' || true)" '"result":"42"'
says "an async function answers what it returns" "$(b_eval '(async function(){return {a:1}})()' || true)" '\\"a\\":1'
says "a rejected promise is a failure that says why" "$(b_eval 'Promise.reject(new Error("nope"))' || true)" '"ok":false,.*nope'
says "a promise that never settles is given up on" "$(b_eval 'new Promise(function(){})' || true)" '"ok":false,.*not settled'
says "a promise kept in a variable is not waited for" "$(b_eval 'var kept = new Promise(function(){}); 5' || true)" '"result":"5"'
says "cdp eval waits for a promise too" "$(cdp open 'data:text/html,%3Ctitle%3Eq%3C/title%3E' --tab 2 >/dev/null; cdp eval 'Promise.resolve("done")' --tab 2 || true)" '"result":"done"'
echo "--- in-app browser: snapshot and act by ref ---"
b_snap() { mcp_tool browser_snapshot "${1:-$NO_ARGS}"; }
NO_ARGS="{}"
b_act() { mcp_tool browser_act "$1"; }
# The members of an answer come in no fixed order: name each line as "ref role label", under its list.
b_lines() { python3 -c '
import json, sys
raw = sys.argv[1]
try:
    page = json.loads(json.loads(raw)["result"])
    print(" ".join(k + "[" + "; ".join(" ".join((l["ref"], l["role"], l["label"])) if isinstance(l, dict) else str(l) for l in page[k]) + "]" for k in ("lines", "added", "changed", "removed") if k in page))
except (ValueError, KeyError, TypeError):
    print(raw)
' "$1"; }
b_open 'data:text/html,%3Cinput%20aria-label=Name%3E%3Cbutton%20onclick=%22document.title=document.querySelector(String.fromCharCode(105,110,112,117,116)).value%22%3Ego%3C/button%3E' >/dev/null
says "a snapshot numbers the field and the button" "$(b_lines "$(b_snap || true)")" '^lines\[e1 textbox Name; e2 button go\]$'
says "typing by ref reads the value back" "$(b_act '{"op":"type","ref":"e1","text":"by \"ref\" 한글"}' || true)" 'by .*ref.* 한글'
says "a delta snapshot names only the changed field" "$(b_lines "$(b_snap '{"delta":true}' || true)")" '^added\[\] changed\[e1 textbox Name\] removed\[\]$'
says "a click by ref runs the page's handler" "$(b_act '{"op":"click","ref":"e2"}' >/dev/null; b_eval 'document.title' || true)" 'by .*ref'
says "expect waits for a text" "$(b_eval 'setTimeout(function(){document.body.append("arrived")},500); null' >/dev/null; b_act '{"op":"expect","kind":"text","value":"arrived","timeoutMs":5000}' || true)" 'result.*:.*"seen'
says "a ref that is gone says so" "$(b_act '{"op":"click","ref":"e99"}' || true)" 'stale_ref'
says "an unknown op is refused" "$(b_act '{"op":"drag","ref":"e1"}' || true)" '"ok":false,.*unknown op'
echo "--- in-app browser: Enter in a form does what the browser does ---"
b_form() { # b_form <html>: the page's title turns into what its form did
  b_open "$(python3 -c 'import sys, urllib.parse; print("data:text/html," + urllib.parse.quote(sys.argv[1]))' "<title>none</title>$1<script>addEventListener('submit',function(e){e.preventDefault();document.title='sent-'+(e.submitter?e.submitter.id:'alone')})</script>")" >/dev/null
  b_snap >/dev/null
  b_act '{"op":"press","ref":"e1","key":"Enter"}' > browser-press.txt || true
  b_eval 'document.title' || true
}
says "Enter submits through the first submit button" "$(b_form '<form><input><button id=one>a</button><button id=two>b</button></form>')" 'sent-one'
says "Enter finds a button tied to the form from outside" "$(b_form '<form id=f><input></form><button id=out form=f>a</button>')" 'sent-out'
says "a disabled first submit button stops Enter" "$(b_form '<form><input><button id=one disabled>a</button><button id=two>b</button></form>')" '"result":.*none'
says "Enter that submitted nothing says so" "$(cat browser-press.txt)" 'how[^a-z]*key'
says "a page that stops keypress keeps its form" "$(b_form '<form><input onkeypress="event.preventDefault()"><button id=one>a</button></form>')" '"result":.*none'
says "a page that stops keydown keeps its form" "$(b_form '<form><input onkeydown="event.preventDefault()"><button id=one>a</button></form>')" '"result":.*none'
python3 browser-site.py >> browser-site.log 2>&1 &
SITE_PID=$!
for i in $(seq 1 50); do curl -s -o /dev/null http://127.0.0.1:8791/ready && break; sleep 0.2; done
b_open "$SITE_URL/start" >/dev/null
# The site answers /slow... after 4 s, and Android reports a started page only then.
b_eval "document.body.innerHTML='<button>go</button>';document.querySelector('button').onclick=function(){var n=0,t=setInterval(function(){document.body.append('.');if(++n===12){clearInterval(t);location.href='/slow-late'}},50)};null" >/dev/null
b_snap >/dev/null
LATE="$(b_act '{"op":"click","ref":"e1"}' || true)"
says "a navigation that begins after the grace wait is reported" "$LATE" 'navigated[^a-z]*true'
says "a click that leads to a slow page answers with that page" "$LATE" 'site-slow-late'
kill "$SITE_PID" 2>/dev/null || true
b_open 'data:text/html,%3Cinput%20id=k%20type=password%3E' >/dev/null
b_eval 'document.getElementById("k").value = "wk-leak-5512"; document.getElementById("k").type = "password"; null' >/dev/null
HIDDEN="$(b_snap || true)"
says "a password value is hidden in the snapshot" "$HIDDEN" 'hidden'
if printf '%s' "$HIDDEN" | grep -q 'wk-leak-5512'; then echo "FAIL: the snapshot shows the password value"; WRONG=1; fi
says "a screenshot of a page with a password field is refused" "$(mcp_tool browser_screenshot '{}' || true)" '"ok":false,.*browser_need_human'
[ "$WRONG" = 0 ] || { adb logcat -d | grep -E 'AppBotBrowser|CONSOLE' | tail -20; exit 1; }
