#!/usr/bin/env bash
# RED/GREEN smoke of the iOS AppBot MCP server through the simulator's shared loopback. usage: smoke.sh [port]
set -u
PORT="${1:-8765}"; BASE="http://127.0.0.1:$PORT"; fail=0; n=0
ok()  { n=$((n+1)); echo "PASS: $1"; }
bad() { n=$((n+1)); fail=$((fail+1)); echo "FAIL: $1 $2"; }
rpc() { curl -s --max-time 20 -X POST "$BASE/mcp" -H 'Content-Type: application/json' -d "$1"; }
call() { rpc "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}"; }
pj() { python3 -c "import json,sys; d=json.load(sys.stdin); $1" 2>/dev/null; }
inner() { pj "print(d['result']['content'][0]['text'])"; }

for i in $(seq 1 30); do curl -s --max-time 2 "$BASE/health" >/dev/null && break; sleep 1; done
h=$(curl -s --max-time 5 "$BASE/health")
[ "$(echo "$h" | pj "print(d['ok'])")" = "True" ] && ok "GET /health answers ok ($h)" || bad "GET /health" "$h"
r=$(rpc '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}')
[ "$(echo "$r" | pj "print(d['result']['serverInfo']['name'])")" = "wkappbot-ios" ] && ok "initialize names the server" || bad "initialize" "$r"
r=$(rpc '{"jsonrpc":"2.0","id":2,"method":"tools/list"}')
names=$(echo "$r" | pj "print(' '.join(t['name'] for t in d['result']['tools']))")
for t in ios_status ios_parity ios_speak ios_clipboard_write ios_clipboard_read ios_open_url ios_app_snapshot; do
  case " $names " in *" $t "*) ok "tools/list has $t";; *) bad "tools/list has $t" "$names";; esac
done
rows=$(echo "$r" | pj "print(len(d['result']['_meta']['wkappbot/parity']))")
[ "${rows:-0}" -ge 10 ] && ok "tools/list _meta carries the parity table ($rows rows)" || bad "parity table in tools/list" "rows=$rows"
r=$(call ios_status '{}'); st=$(echo "$r" | inner | pj "print(d['os'], d['applicationState'])")
[ -n "$st" ] && ok "ios_status ($st)" || bad "ios_status" "$r"
r=$(call ios_clipboard_write '{"text":"앱봇 clipboard 1211"}'); echo "$r" | inner | grep -q '"ok": *true' && ok "ios_clipboard_write" || bad "ios_clipboard_write" "$r"
r=$(call ios_clipboard_read '{}'); t=$(echo "$r" | inner | pj "print(d['text'])")
[ "$t" = "앱봇 clipboard 1211" ] && ok "clipboard round trip is byte-identical (Korean)" || bad "clipboard round trip" "got=[$t]"
r=$(call ios_app_snapshot '{}'); echo "$r" | inner | grep -q 'AppBot' && ok "ios_app_snapshot sees the AppBot title" || bad "ios_app_snapshot" "$(echo "$r" | head -c 300)"
r=$(call ios_speak '{"text":"AppBot smoke","wait":false}'); ev=$(echo "$r" | inner | pj "print(d.get('event') or d.get('error'))")
case "$ev" in started|finished|cancelled) ok "ios_speak answers $ev";; *) bad "ios_speak" "$ev (the platform answered this)";; esac
r=$(call ios_open_url '{"url":"appbot-nonexistent-scheme://x"}'); echo "$r" | inner | grep -q '"opened": *false' && ok "ios_open_url reports iOS's answer for an unknown scheme" || bad "ios_open_url" "$r"
r=$(call ios_nope '{}'); echo "$r" | inner | grep -q unknown_tool && ok "unknown tool answers unknown_tool" || bad "unknown tool" "$r"
echo "RESULT $((n-fail))/$n ios-appbot-smoke"
[ "$fail" -eq 0 ]
