# Recorded flows, replayed without a model. Sourced by android-appbot-mcp-check.sh: needs its $PKG, $NS, $URL and mcp_tool.
# Run on its own (no emulator, no helpers) there is nothing to check.
if ! type mcp_tool >/dev/null 2>&1; then echo "SKIP: rows run from android-appbot-mcp-check.sh on the emulator"; return 0 2>/dev/null || exit 0; fi
echo "--- recorded flows: save, replay, stop where the screen no longer fits ---"
FLOW_WRONG=0
says() { # says <what> <answer> <text the answer must carry>
  if printf '%s' "$2" | grep -q "$3"; then echo "PASS: $1"; else echo "FAIL: $1: $2"; FLOW_WRONG=1; fi
}
silent() { # silent <what> <answer> <text the answer must not carry>
  if printf '%s' "$2" | grep -q "$3"; then echo "FAIL: $1: $2"; FLOW_WRONG=1; else echo "PASS: $1"; fi
}
flow() { mcp_tool wkappbot_cli "$(python3 -c 'import json,sys; print(json.dumps({"args":["flow"]+sys.argv[1:]}))' "$@")"; }
tool() { mcp_tool "$1" "$(python3 -c 'import json,sys; print(json.dumps(json.loads(sys.argv[1]) | {"package": sys.argv[2]}))' "$2" "$PKG")"; }
screen() { adb shell am start -W -n "$PKG/$NS.DebugFlowFixtureActivity" --activity-clear-task "$@" >/dev/null; }
shows() { tool a11y_wait "$(python3 -c 'import json,sys; print(json.dumps({"text":sys.argv[1],"timeoutMs":5000}))' "$1")"; }

screen
tool a11y_type '{"target":"flow name","text":"김철수"}' >/dev/null
tool a11y_type '{"target":"flow secret","text":"wk-secret-7731"}' >/dev/null
tool a11y_click '{"query":"저장","exact":true}' >/dev/null
says "the three calls can be saved as a flow" "$(flow save login --last 3 || true)" '"ok":true'
SHOWN="$(flow show login || true)"
says "the flow keeps Korean text" "$SHOWN" '김철수'
says "what was typed into the password field is a secret blank" "$SHOWN" '@blank password secret'
says "the step takes the blank" "$SHOWN" '${password}'
says "a step names its target on the phone" "$SHOWN" "phone:$PKG#"
silent "the secret is nowhere in the flow" "$SHOWN" 'wk-secret-7731'
silent "no node ref of one screen is kept" "$SHOWN" '"ref"'
silent "the secret is in no file of the app" "$(adb shell "run-as $PKG grep -rl wk-secret-7731 files/flows" 2>/dev/null || true)" 'files'

screen
says "a dry run lists the steps and does nothing" "$(flow run login --dry-run || true)" '"ok":true'
silent "a dry run changed the screen" "$(shows 'saved:' || true)" '"found":true'
says "a blank is asked for before anything runs" "$(flow run login || true)" '"ok":false,.*password'
silent "nothing ran without the blank" "$(shows 'saved:' || true)" '"found":true'
says "the flow replays with the blank given" "$(flow run login password=wk-secret-7731 || true)" '"ok":true'
says "the replay did it" "$(shows 'saved:김철수' || true)" '"found":true'
silent "the given secret is in no transcript" "$(adb shell "run-as $PKG grep -rl wk-secret-7731 files/sessions" 2>/dev/null || true)" 'files'
silent "the given secret was written down" "$(adb shell "run-as $PKG grep -rl wk-secret-7731 files/flows" 2>/dev/null || true)" 'files'

screen --ei delay 4000
says "a late target is waited for" "$(flow run login password=x || true)" '"ok":true'
screen --ez gone true
GONE="$(flow run login password=x || true)"
says "a gone target stops the run at its step" "$GONE" '"ok":false,.*"step":3'
says "it names what was expected" "$GONE" '저장'
screen
says "the run goes on from a given step" "$(flow run login password=x --from 3 || true)" '"ok":true'

screen
tool a11y_click '{"query":"다음","exact":true}' >/dev/null
tool a11y_click '{"query":"항목 B","exact":true}' >/dev/null
says "two clicks are saved" "$(flow save pick --last 2 || true)" '"ok":true'
screen --ez reorder true
says "a changed list order does not matter" "$(flow run pick || true)" '"ok":true'
says "the same item was picked" "$(shows 'picked:B' || true)" '"found":true'

screen
tool a11y_click '{"query":"삭제","exact":true}' >/dev/null
says "a delete step is saved" "$(flow save wipe --last 1 || true)" '"ok":true'
screen
says "a delete step needs a yes on that run" "$(flow run wipe || true)" '"ok":false,.*confirm'
silent "it deleted without a yes" "$(shows 'deleted' || true)" '"found":true'
says "with the yes it runs" "$(flow run wipe --confirm all || true)" '"ok":true'
says "and it did it" "$(shows 'deleted' || true)" '"found":true'

# the second client of the earlier rows was revoked by them: a new one
STRANGER="$(adb shell am broadcast -n "$PKG/$NS.DebugTokenReceiver" --es add flow-other | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
curl -s -X POST -H "Authorization: Bearer $STRANGER" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"flow-other","version":"1"}}}' "$URL" >/dev/null
OTHER="$(curl -s -w ' HTTP %{http_code}' -X POST -H "Authorization: Bearer $STRANGER" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"wkappbot_cli","arguments":{"args":["flow","run","pick"]}}}' "$URL" || true)"
says "another client may not run this client's flow without consent" "$OTHER" 'consent'

adb shell locksettings set-pin 1234 >/dev/null
screen
adb shell input keyevent 223 # sleep: the keyguard comes up
for i in $(seq 1 20); do adb shell dumpsys window | grep -q 'mDreamingLockscreen=true\|isKeyguardShowing=true\|mShowingLockscreen=true' && break; sleep 0.5; done
says "a locked screen stops the run" "$(flow run pick || true)" '"ok":false,.*locked'
adb shell input keyevent 224
adb shell locksettings clear --old 1234 >/dev/null
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true

# -- what must never reach a file or a transcript: a web password, a one-time code, a card number
# A third argument is the pattern to look for instead of the fixed text. A file that matches prints the text around the hit.
absent() {
  local mode=F pat="$2" hit
  if [ -n "${3:-}" ]; then mode=E pat="$3"; fi
  hit="$(adb shell "run-as $PKG grep -rl$mode '$pat' files/flows files/sessions" 2>/dev/null || true)"
  if [ -n "$hit" ]; then adb shell "run-as $PKG grep -rohE '.{0,80}$2.{0,40}' files/flows files/sessions" 2>/dev/null | head -5 | sed 's/^/NOTE: around the hit: /' || true; fi
  silent "$1 is in no flow and no transcript" "$hit" 'files'
}
web() { mcp_tool "$1" "$(python3 -c 'import json,sys; print(json.dumps(dict(zip(sys.argv[1::2], sys.argv[2::2]))))' "${@:2}")"; }
web browser_open url 'data:text/html,%3Cinput%20id=pw%20type=password%3E%3Cinput%20id=otp%20autocomplete=one-time-code%3E%3Cinput%20id=q%3E' >/dev/null
web browser_type selector '#pw' text 'wk-web-secret-7731' >/dev/null
web browser_type selector '#otp' text 'otp-K7Q9' >/dev/null
web browser_type selector '#q' text 'plain words' >/dev/null
says "web typing is saved" "$(flow save web --last 3 || true)" '"ok":true'
SHOWN="$(flow show web || true)"
says "an ordinary web field keeps its words" "$SHOWN" 'plain words'
says "a web password and a one-time code are two blanks" "$SHOWN" '@blank password2 secret'
absent "the web password" wk-web-secret-7731
absent "the one-time code" otp-K7Q9
screen
tool a11y_type '{"target":"flow name","text":"4111 1111 1111 1111"}' >/dev/null
tool a11y_type '{"target":"flow name","text":"736204"}' >/dev/null
says "key-like text is saved as blanks" "$(flow save card --last 2 || true)" '"ok":true'
says "the card number and the code are secret blanks" "$(flow show card || true)" '@blank password2 secret'
absent "the card number" '4111 1111 1111 1111'
# six digits also turn up inside longer numbers and hashes (epoch milliseconds, ids): only a run of its own is the code
absent "the six-digit code" 736204 '(^|[^0-9A-Fa-f])736204($|[^0-9A-Fa-f])' # not the code an earlier step posts as a notification

# a plain type into the same field answers with the line it replaced: that answer is not logged either
screen
tool a11y_type '{"target":"flow name","text":"5500 0000 0000 0004"}' >/dev/null
tool a11y_type '{"target":"flow name","text":"plain again"}' >/dev/null
absent "a card number replaced by plain text" '5500 0000 0000 0004'

# -- a step that sends must ask, however the button is named
screen
tool a11y_click '{"query":"→","exact":true}' >/dev/null
says "a send button named only by its id is saved by that id" "$(flow save arrow --last 1 >/dev/null; flow show arrow || true)" '#btn_send'
says "and asks for a yes" "$(flow show arrow || true)" '@confirm'
screen
tool a11y_type '{"target":"flow name","text":"hello"}' >/dev/null
tool a11y_click '{"query":"확인","exact":true}' >/dev/null
says "an OK right after typing asks too" "$(flow save okay --last 2 >/dev/null; flow show okay || true)" '@confirm'

# -- the owner takes the phone while a run waits
screen --ei delay 8000
( sleep 3; adb shell am start -a android.settings.SETTINGS >/dev/null 2>&1 ) &
OWNER_TAKES_IT=$!
says "a run stops when another app comes to the front" "$(flow run login password=x || true)" '"ok":false,.*came to the front'
wait "$OWNER_TAKES_IT" # only this one: the check script has other jobs running
adb shell am force-stop com.android.settings >/dev/null 2>&1 || true

says "the flows are listed" "$(flow list || true)" 'login'
says "a flow can be removed" "$(flow rm pick || true)" '"ok":true'
silent "a removed flow is still listed" "$(flow list || true)" 'pick'
adb shell am start -W -n "$PKG/$NS.MainActivity" >/dev/null
[ "$FLOW_WRONG" = 0 ] || exit 1
