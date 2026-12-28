#!/usr/bin/env bash
# The a11y and Skip Ad suite for a REAL phone (or any AppBot MCP endpoint): one PASS/FAIL line per case with the latency of the call.
# No secret in the repo: the endpoint and the bearer token come from the environment of whoever runs it (the owner's PC or any machine that can reach the phone).
#   APPBOT_URL    the MCP endpoint, e.g. http://127.0.0.1:8765/mcp (adb forward tcp:8765 tcp:8765) or the phone's tunnel URL ending in /mcp
#   APPBOT_TOKEN  a bearer token of that app (Settings -> a named pairing)
#   SKIP_AD_WAIT  seconds to wait for a REAL YouTube ad to be skipped (default 0 = skip that case); play a video with ads on the phone first
#   LATENCY_MS    soft latency limit per call (default 2000); a slower call is reported as SLOW and counts as a failure
# It reads the screen and scrolls once; it never types, taps or launches anything, so it is safe on the owner's phone. Exit 0 only when every case passed.
set -u
if [ -z "${APPBOT_URL:-}" ] || [ -z "${APPBOT_TOKEN:-}" ]; then
  echo "SKIP: set APPBOT_URL and APPBOT_TOKEN to run the real-phone suite (see the header of this script)"
  exit 0
fi
LIMIT="${LATENCY_MS:-2000}"
BASE="${APPBOT_URL%/mcp}"
FAILS=0; N=0
line() { # line STATUS NAME MS DETAIL
  N=$((N + 1)); [ "$1" = PASS ] || FAILS=$((FAILS + 1))
  printf '%s: %s (%s ms)%s\n' "$1" "$2" "$3" "${4:+ -- $4}"
}
# rpc METHOD PARAMS_JSON -> body in $BODY, latency in $MS, http code in $CODE
rpc() {
  local out
  out="$(curl -s -m 30 -o /tmp/phone-suite.body -w '%{http_code} %{time_total}' -X POST -H "Authorization: Bearer $APPBOT_TOKEN" -H 'Content-Type: application/json' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":$2}" "$APPBOT_URL")" || out="000 0"
  CODE="${out%% *}"; MS="$(python3 -c 'import sys; print(int(float(sys.argv[1])*1000))' "${out##* }")"; BODY="$(cat /tmp/phone-suite.body 2>/dev/null)"
}
tool() { rpc tools/call "{\"name\":\"$1\",\"arguments\":${2:-{\}}}"; }
check() { # check NAME 'python assertion over d (the parsed JSON of the reply body)'
  local name="$1" py="$2" st=PASS detail=""
  if [ "$CODE" != 200 ]; then st=FAIL; detail="HTTP $CODE"
  else
    detail="$(printf '%s' "$BODY" | python3 -c "
import json, sys
try:
    d = json.load(sys.stdin)
    $py
except Exception as e:
    print('assertion: ' + str(e)[:160]); sys.exit(1)
" 2>&1)" || st=FAIL
  fi
  if [ "$st" = PASS ] && [ "$MS" -gt "$LIMIT" ]; then st=SLOW; detail="over ${LIMIT} ms"; fi
  line "$st" "$name" "$MS" "$detail"
}
inner() { echo 'r = d["result"]; j = json.loads(r["content"][0]["text"]); assert not r.get("isError") and j.get("ok", True) is not False, j'; }

t0=$(date +%s%N); code="$(curl -s -m 15 -o /tmp/phone-suite.health -w '%{http_code}' "$BASE/health" || echo 000)"; ms=$(( ($(date +%s%N) - t0) / 1000000 ))
if [ "$code" = 200 ] && python3 -c 'import json; h=json.load(open("/tmp/phone-suite.health")); assert h["accessibilityServiceBound"] is True' 2>/dev/null; then line PASS "health: service bound" "$ms"; else line FAIL "health: accessibility service is not bound (turn it on in Android settings)" "$ms" "HTTP $code"; fi
t0=$(date +%s%N); nocode="$(curl -s -m 15 -o /dev/null -w '%{http_code}' -X POST --data '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' "$APPBOT_URL" || echo 000)"; ms=$(( ($(date +%s%N) - t0) / 1000000 ))
[ "$nocode" = 401 ] && line PASS "no token is refused (401)" "$ms" || line FAIL "no token is refused (401)" "$ms" "got $nocode"
rpc tools/list '{}'; check "tools/list with the token" 'ts = d["result"]["tools"]; assert len(ts) >= 30, len(ts); assert all("annotations" in t for t in ts)'
tool core_status; check "core_status" "$(inner); assert j.get('coreVersion'), j"
tool a11y_tree; check "a11y_tree reads the current screen" 'r = d["result"]; t = r["content"][0]["text"]; assert not r.get("isError") and len(t) > 50, t[:80]'
tool a11y_windows; check "a11y_windows lists the windows" 'r = d["result"]; j = json.loads(r["content"][0]["text"]); assert not r.get("isError") and j.get("windows"), j'
tool a11y_snapshot; check "a11y_snapshot returns refs" 'r = d["result"]; t = r["content"][0]["text"]; assert not r.get("isError") and len(t) > 20, t[:80]'
tool a11y_find '{"query":"a"}'; check "a11y_find answers (a hit or a structured miss)" 'r = d["result"]; t = r["content"][0]["text"]; assert len(t) > 2, t'
tool a11y_scroll '{"forward":true}'; check "a11y_scroll answers (scrolled, or a structured end/none)" 'r = d["result"]; t = r["content"][0]["text"]; assert len(t) > 2, t'
tool session_list; check "session_list shows this client's session file" "$(inner); assert j['sessions'], j"

if [ "${SKIP_AD_WAIT:-0}" -gt 0 ]; then
  before="$(curl -s -m 10 "$BASE/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["skipAd"]["pressCount"])' 2>/dev/null || echo -1)"
  echo "INFO: waiting up to ${SKIP_AD_WAIT} s for a real YouTube ad to be skipped (press count now $before); play a video with an ad on the phone"
  got=-1; t0=$(date +%s)
  while [ $(( $(date +%s) - t0 )) -lt "$SKIP_AD_WAIT" ]; do
    now="$(curl -s -m 10 "$BASE/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["skipAd"]["pressCount"])' 2>/dev/null || echo -1)"
    [ "$now" -gt "$before" ] 2>/dev/null && { got=$now; break; }; sleep 1
  done
  if [ "$got" -gt "$before" ] 2>/dev/null; then line PASS "real Skip Ad: the press count went $before -> $got" "$(( ($(date +%s) - t0) * 1000 ))" "time from start of the wait, not from the ad"
  else line FAIL "real Skip Ad: no press within ${SKIP_AD_WAIT} s (was an ad shown, and is auto skip on?)" "$(( SKIP_AD_WAIT * 1000 ))"; fi
fi
printf 'RESULT %d/%d cases passed\n' "$((N - FAILS))" "$N"
[ "$FAILS" -eq 0 ]
