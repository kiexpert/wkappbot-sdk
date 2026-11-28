#!/usr/bin/env bash
# Runs inside the emulator job: installs the debug APK, starts the MCP service,
# and asserts tools/list (six tools) with the bearer token and HTTP 401 without it.
set -eu
PKG=kr.kivilab.appbot
APK="$(ls apk/*.apk | head -n 1)"
adb wait-for-device
adb install -r "$APK"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true
# First launch generates the per-install bearer token.
adb shell am start -n $PKG/.MainActivity
sleep 5
TOKEN="$(adb shell run-as $PKG cat shared_prefs/appbot.xml | sed -n 's/.*name="token">\([0-9a-f]*\)<.*/\1/p' | tr -d '\r')"
[ -n "$TOKEN" ] || { echo "FAIL: no token found in app prefs"; exit 1; }
adb shell settings put secure enabled_accessibility_services $PKG/$PKG.AppBotA11yService
adb shell settings put secure accessibility_enabled 1
# McpServer is not exported, so start it the way a user does: tap the "Start MCP server" button.
tap_button() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null
  python3 - "$1" <<'PY' > tap.txt
import re, sys, xml.etree.ElementTree as ET
want = sys.argv[1]
for n in ET.parse("ui.xml").iter("node"):
    if (n.get("text") or "").strip().lower() == want.lower():
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2)
        break
else:
    print("--- ui.xml ---", file=sys.stderr)
    print(open("ui.xml", encoding="utf-8").read(), file=sys.stderr)
    sys.exit("button not found: " + want)
PY
  adb shell input tap $(cat tap.txt)
}
adb shell am start -n $PKG/.MainActivity
sleep 3
# First launch shows a non-cancelable first-run disclosure dialog; dismiss it (best-effort: it may
# already be gone if this is a later launch of the singleTask activity) before using the real UI.
tap_if_present() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 1
  coords="$(python3 - "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
want = sys.argv[1]
try:
    tree = ET.parse("ui.xml")
except Exception:
    sys.exit(1)
for n in tree.iter("node"):
    if (n.get("text") or "").strip().lower() == want.lower():
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2)
        break
PY
)"
  [ -n "$coords" ] || return 1
  adb shell input tap $coords
}
tap_if_present "I understand" || true
sleep 1
tap_button "Start MCP server"
sleep 5
adb forward tcp:8765 tcp:8765
URL=http://127.0.0.1:8765/mcp
BODY='{"jsonrpc":"2.0","id":1,"method":"tools/list"}'

CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST --data "$BODY" "$URL")"
echo "tools/list without token -> HTTP $CODE"
[ "$CODE" = "401" ] || { echo "FAIL: expected 401 without a bearer token"; exit 1; }

OUT="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$BODY" "$URL")"
echo "tools/list with token -> $OUT"
COUNT="$(printf '%s' "$OUT" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["result"]["tools"]))')"
NAMES="$(printf '%s' "$OUT" | python3 -c 'import json,sys; print(",".join(sorted(t["name"] for t in json.load(sys.stdin)["result"]["tools"])))')"
echo "tools: $NAMES"
[ "$COUNT" = "6" ] || { echo "FAIL: expected 6 tools, got $COUNT"; exit 1; }
[ "$NAMES" = "a11y_click,a11y_find,a11y_scroll,a11y_tree,a11y_type,global_action" ] || { echo "FAIL: unexpected tool names"; exit 1; }

# /health needs no token and must never leak the bearer token itself.
HEALTH="$(curl -s "http://127.0.0.1:8765/health")"
echo "GET /health -> $HEALTH"
HEALTH="$HEALTH" TOKEN="$TOKEN" python3 -c "
import json, os
h = json.loads(os.environ['HEALTH'])
assert h['accessibilityServiceEnabled'] is True, h
assert h['foregroundServiceAlive'] is True, h
assert h['mcpPortListening'] is True, h
assert isinstance(h['uptimeSeconds'], int) and h['uptimeSeconds'] >= 0, h
assert os.environ['TOKEN'] not in json.dumps(h), 'token leaked in /health response'
print('health check ok:', h)
"
echo "PASS: 401 without token, six tools with token, /health ok and token-free"
