#!/usr/bin/env bash
# Runs inside the emulator job: installs the debug APK, starts the MCP service,
# and asserts tools/list (six tools) with the bearer token and HTTP 401 without it.
set -eu
# Guard for the generic cross-repo Script Self-Test harness (script-selftest.yml /
# script-selftest-artifact.yml), which runs every changed *.sh file standalone on a plain Windows
# runner to self-test it -- this script instead needs the emulator-runner job's adb and the
# apk/*.apk this repo's own build-apk job produces; neither exists outside that job. No-op
# successfully rather than fail self-test on an environment it was never meant to run in.
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml emulator-mcp job"
  exit 0
fi
# This script only ever installs the debug APK (build-apk / assembleDebug); debug now carries its
# own applicationIdSuffix (".debug", see app/build.gradle.kts) so it never collides with the
# stable-signed release package on signature. PKG is the installed package (what adb pm/dumpsys/
# run-as/appops/am -n's left side need); NS is the unsuffixed Kotlin/manifest namespace, which
# applicationIdSuffix does NOT change -- component class names (am -n's right side, and the
# accessibility-service id) must still resolve against NS, never PKG.
PKG=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
APK="$(ls apk/*.apk | head -n 1)"
adb wait-for-device
adb install -r "$APK"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

# Exec smoke test: the bundled cloudflared for THIS runner's ABI (x86_64) must actually run,
# in the app's own uid/SELinux context (run-as), independent of the app's own Kotlin logic --
# this is what the fetch-cloudflared CI job and app/build.gradle.kts jniLibs packaging exist for.
# dumpsys's legacyNativeLibraryDir does NOT reliably include the ABI subfolder (observed as just
# ".../lib", with no "/x86_64", on this emulator image) -- probe both shapes via run-as itself.
NATIVE_DIR="$(adb shell dumpsys package $PKG | tr -d '\r' | sed -n 's/.*legacyNativeLibraryDir=//p' | head -1)"
ABI="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
echo "legacyNativeLibraryDir: $NATIVE_DIR, device ABI: $ABI"
[ -n "$NATIVE_DIR" ] || { echo "FAIL: could not read legacyNativeLibraryDir"; exit 1; }
LIBPATH=""
for cand in "$NATIVE_DIR/libcloudflared.so" "$NATIVE_DIR/$ABI/libcloudflared.so"; do
  if adb shell run-as $PKG test -f "$cand" >/dev/null 2>&1; then LIBPATH="$cand"; break; fi
done
[ -n "$LIBPATH" ] || { echo "FAIL: libcloudflared.so not found at $NATIVE_DIR/libcloudflared.so or $NATIVE_DIR/$ABI/libcloudflared.so"; exit 1; }
echo "found cloudflared at: $LIBPATH"
VERSION_OUT="$(adb shell run-as $PKG "$LIBPATH" --version 2>&1)"
echo "cloudflared --version -> $VERSION_OUT"
echo "$VERSION_OUT" | grep -qi "cloudflared" || { echo "FAIL: bundled cloudflared did not exec from nativeLibraryDir"; exit 1; }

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
# The Compose UI sets testTagsAsResourceId = true (MainActivity.onCreate), so every
# Modifier.testTag("...") on a clickable element shows up here as that exact resource-id --
# a stable selector independent of the (now Korean) visible label text.
tap_by_resid() {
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
    if (n.get("resource-id") or "") == want:
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2)
        break
PY
)"
  [ -n "$coords" ] || return 1
  adb shell input tap $coords
}
tap_by_resid_required() {
  tap_by_resid "$1" && return 0
  echo "FAIL: resource-id not found in UI: $1" >&2
  echo "--- ui.xml ---" >&2
  cat ui.xml >&2 2>/dev/null
  exit 1
}
# A loaded CI runner can trigger a Pixel Launcher ANR ("isn't responding") between launches --
# the launcher's own dialog, unrelated to this app, but it blocks all input until dismissed.
# Detect it and retry the launch rather than letting one flaky boot fail the whole check.
dismiss_anr_and_relaunch() {
  # Real run 46243485109 (2026-11-29, post-merge main build): the ANR fired again right after
  # "Wait" was tapped, twice in a row -- a sustained-load runner keeps re-tripping the launcher's
  # own watchdog faster than 3 attempts can clear, not a single blip. Raised to 5 attempts with a
  # longer settle sleep (3s instead of 2s) before the next check -- still not enough on PR 664's
  # run 46252957748: the whole 5-attempt budget was exhausted TWICE back to back ("Warning:
  # Activity not started, intent has been delivered to currently running top-most instance" on
  # every relaunch shows tapping "Wait" never actually reaches our app -- the launcher itself
  # stays wedged). Force-stopping the launcher process (not just dismissing its dialog) gives it
  # an actual clean restart instead of repeatedly re-showing the same stuck ANR.
  for i in 1 2 3 4 5; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    grep -q "isn.t responding" ui.xml 2>/dev/null || return 0
    echo "ANR dialog detected (attempt $i/5), dismissing and relaunching..."
    tap_if_present "Wait" || tap_if_present "Close app" || true
    adb shell am force-stop com.google.android.apps.nexuslauncher 2>/dev/null || true
    sleep 3
    adb shell am start -n $PKG/$NS.MainActivity
    sleep 3
  done
}
# First launch generates the per-install bearer token(s). Step 7 (per-AI identity) replaced the
# single flat "token" prefs entry with a "named_tokens" JSON array (ClientSessions.kt); take the
# first entry's token, same as the app's own ClientSessions.ensureAtLeastOne() default.
adb shell am start -n $PKG/$NS.MainActivity
sleep 5
dismiss_anr_and_relaunch
PREFS_XML="$(adb shell run-as $PKG cat shared_prefs/appbot.xml | tr -d '\r')"
TOKEN="$(printf '%s' "$PREFS_XML" | python3 -c "
import sys, re, json, html
xml = sys.stdin.read()
m = re.search(r'name=\"named_tokens\">(.*?)</string>', xml, re.DOTALL)
if not m:
    sys.exit(0)
tokens = json.loads(html.unescape(m.group(1)))
print(tokens[0]['token'] if tokens else '', end='')
")"
[ -n "$TOKEN" ] || { echo "FAIL: no token found in app prefs"; echo "$PREFS_XML"; exit 1; }
adb shell settings put secure enabled_accessibility_services $PKG/$NS.AppBotA11yService
adb shell settings put secure accessibility_enabled 1
adb shell am start -n $PKG/$NS.MainActivity
sleep 3
dismiss_anr_and_relaunch
# First launch shows a non-cancelable first-run consent screen; dismiss it (best-effort: it may
# already be gone if this is a later launch of the singleTask activity) before using the real UI.
tap_by_resid "consent_continue_button" || true
sleep 1
# McpServer is not exported, so start it the way a user does: tap the MCP toggle on Home.
tap_by_resid_required "home_mcp_switch"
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

# Per-AI identity (step 7): add a second named token through the real Settings UI, prove it gets
# its own named session in /health, then revoke it through the same UI and prove it now gets 401.
tap_by_resid_required "home_settings_button"
sleep 1
tap_by_resid "settings_add_token_field" || { echo "FAIL: settings_add_token_field not found"; exit 1; }
adb shell input text "proof-second"
tap_by_resid_required "settings_add_token_button"
sleep 1
PREFS_XML2="$(adb shell run-as $PKG cat shared_prefs/appbot.xml | tr -d '\r')"
TOKEN2="$(printf '%s' "$PREFS_XML2" | python3 -c "
import sys, re, json, html
xml = sys.stdin.read()
m = re.search(r'name=\"named_tokens\">(.*?)</string>', xml, re.DOTALL)
tokens = json.loads(html.unescape(m.group(1))) if m else []
matches = [t['token'] for t in tokens if t['name'] == 'proof-second']
print(matches[0] if matches else '', end='')
")"
[ -n "$TOKEN2" ] || { echo "FAIL: second named token (proof-second) not found after adding it"; exit 1; }
echo "second named token added: proof-second"

INIT_BODY='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"proof-client","version":"1.0"}}}'
curl -s -X POST -H "Authorization: Bearer $TOKEN2" -H 'Content-Type: application/json' --data "$INIT_BODY" "$URL" >/dev/null
HEALTH2="$(curl -s "http://127.0.0.1:8765/health")"
echo "GET /health (after second token's session starts) -> $HEALTH2"
echo "$HEALTH2" | python3 -c "
import json, sys
h = json.load(sys.stdin)
names = [s['name'] for s in h.get('sessions', [])]
assert 'proof-second' in names, ('expected a named session for proof-second', names)
assert h['tokenCount'] >= 2, h['tokenCount']
print('PASS: two tokens show as two named sessions ->', names)
"

tap_by_resid_required "token_revoke_proof-second"
sleep 1
REVOKED_CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $TOKEN2" --data "$INIT_BODY" "$URL")"
echo "tools call with revoked second token -> HTTP $REVOKED_CODE"
[ "$REVOKED_CODE" = "401" ] || { echo "FAIL: expected 401 for a revoked token, got $REVOKED_CODE"; exit 1; }
echo "PASS: a revoked token gets 401"
tap_by_resid_required "settings_back_button"
sleep 1

# Remote connection: toggle the switch via the real UI (the same ProcessBuilder/parsing path a
# real phone uses), then prove the public tunnel end to end from the runner (outside the emulator).
tap_by_resid_required "home_tunnel_switch"
TUNNEL_URL=""
for i in $(seq 1 40); do
  H="$(curl -s "http://127.0.0.1:8765/health")"
  STATE="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("tunnel",{}).get("state",""))' 2>/dev/null || true)"
  TUNNEL_URL="$(printf '%s' "$H" | python3 -c 'import json,sys; u=json.load(sys.stdin).get("tunnel",{}).get("url"); print(u or "")' 2>/dev/null || true)"
  echo "tunnel state: ${STATE:-?}"
  [ "$STATE" = "RUNNING" ] && [ -n "$TUNNEL_URL" ] && break
  if [ "$STATE" = "ERROR" ]; then
    ERR="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("tunnel",{}).get("error"))')"
    echo "FAIL: tunnel reported ERROR: $ERR"
    exit 1
  fi
  sleep 1
done
[ -n "$TUNNEL_URL" ] || { echo "FAIL: no tunnel URL within 40s"; exit 1; }
echo "tunnel URL: $TUNNEL_URL"

# A freshly minted trycloudflare.com subdomain can take a moment to become resolvable from the
# runner's own (real, non-Android) network -- wait for that before the curl-through-tunnel checks,
# rather than letting the first curl's exit 6 (couldn't resolve host) kill the whole script.
TUNNEL_HOST="$(printf '%s' "$TUNNEL_URL" | sed -E 's#^https?://##; s#/.*##')"
for i in $(seq 1 20); do
  python3 -c "import socket; socket.gethostbyname('$TUNNEL_HOST')" 2>/dev/null && break
  echo "waiting for $TUNNEL_HOST to resolve from the runner ($i/20)..."
  sleep 1
done

# Cloudflare can serve the new hostname before the tunnel's own edge connection has finished
# registering (observed: HTTP 530, Cloudflare's own "origin unreachable" response) -- retry the
# first real request through it for a few seconds. If it never clears, dump cloudflared's own live
# output (/health's tunnel.lastOutput) so a real connection failure is diagnosable instead of
# guessed at -- reaching RUNNING only means the URL line matched, not that the edge connection
# cloudflared needs is actually up yet.
CODE=""
for i in $(seq 1 15); do
  CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST --data "$BODY" "$TUNNEL_URL/mcp")"
  [ "$CODE" = "401" ] && break
  echo "tools/list through tunnel -> HTTP $CODE, retrying ($i/15)..."
  sleep 1
done
if [ "$CODE" != "401" ]; then
  echo "--- cloudflared live output (tunnel.lastOutput) ---"
  curl -s "http://127.0.0.1:8765/health" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("tunnel",{}).get("lastOutput",""))'
  echo "--- end cloudflared live output ---"
fi
echo "tools/list through tunnel without token -> HTTP $CODE"
[ "$CODE" = "401" ] || { echo "FAIL: expected 401 through the tunnel without a bearer token"; exit 1; }

TOUT="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$BODY" "$TUNNEL_URL/mcp")"
TCOUNT="$(printf '%s' "$TOUT" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["result"]["tools"]))')"
[ "$TCOUNT" = "6" ] || { echo "FAIL: expected 6 tools through the tunnel, got $TCOUNT"; exit 1; }

THEALTH="$(curl -s "$TUNNEL_URL/health")"
echo "GET /health through tunnel -> $THEALTH"
printf '%s' "$THEALTH" | TOKEN="$TOKEN" python3 -c "
import json, os, sys
h = json.load(sys.stdin)
assert os.environ['TOKEN'] not in json.dumps(h), 'token leaked in /health through the tunnel'
"
echo "PASS: remote connection proven end to end through the public tunnel URL (401 without token, six tools and token-free /health with it)"

# Auto-update: prove the real Android-side mechanics (version compare, download, sha256 verify,
# installer-trigger) without depending on a real "newer" GitHub release existing. The already-
# installed debug APK itself is reused as the "fake N+1" payload -- a real, validly-signed APK
# (matching the installed app's own signing cert since it IS that app) so PackageInstaller accepts
# it and shows its real confirmation screen, with a fake version.json claiming a higher versionCode
# served from a tiny local server on the runner. 10.0.2.2 is the Android emulator's standard alias
# for the host machine, not the emulator's own 127.0.0.1.
echo "--- Auto-update proof: fake N+1 release ---"
adb shell appops set $PKG REQUEST_INSTALL_PACKAGES allow
UPDATE_DIR="$(mktemp -d)"
cp "$APK" "$UPDATE_DIR/appbot-release.apk"
FAKE_SHA256="$(sha256sum "$UPDATE_DIR/appbot-release.apk" | awk '{print $1}')"
UPDATE_PORT=8899
python3 -c "
import json
json.dump(
    {'versionCode': 999999, 'versionName': 'fake-n-plus-1', 'sha256': '$FAKE_SHA256', 'url': 'http://10.0.2.2:$UPDATE_PORT/appbot-release.apk'},
    open('$UPDATE_DIR/version.json', 'w'),
)
"
(cd "$UPDATE_DIR" && exec python3 -m http.server $UPDATE_PORT >/dev/null 2>&1) &
HTTP_SERVER_PID=$!
# A backgrounded server left running past this script's own exit can make the emulator-runner
# step hang waiting on the full process tree (observed: the whole job stuck for 45 minutes until
# its own hard timeout killed the orphaned python3) -- always kill it before leaving, pass or fail.
trap 'kill "$HTTP_SERVER_PID" 2>/dev/null || true' EXIT
sleep 1
adb shell am start -n $PKG/$NS.MainActivity --es debug_update_base_url "http://10.0.2.2:$UPDATE_PORT/version.json"
sleep 2
dismiss_anr_and_relaunch

FOUND_INSTALL_SCREEN=""
for i in $(seq 1 20); do
  H="$(curl -s http://127.0.0.1:8765/health)"
  LATEST="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("update",{}).get("latestVersionCode",""))' 2>/dev/null || true)"
  ERR="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("update",{}).get("lastError",""))' 2>/dev/null || true)"
  echo "update check ($i/20): latestVersionCode=$LATEST lastError=$ERR"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui_update.xml >/dev/null 2>&1 || true
  if grep -qi "install" ui_update.xml 2>/dev/null; then
    FOUND_INSTALL_SCREEN=1
    break
  fi
  sleep 1
done
[ -n "$FOUND_INSTALL_SCREEN" ] || { echo "FAIL: system install-confirmation screen never appeared"; cat ui_update.xml 2>/dev/null; exit 1; }
echo "PASS: auto-update detected the fake N+1 release (versionCode 999999) and the installer intent fired (system install-confirmation screen appeared)"
