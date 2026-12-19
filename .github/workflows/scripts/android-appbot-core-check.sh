#!/usr/bin/env bash
# Core hot-swap proof on its own emulator: starts the debug APK, then proves core A to B with no reinstall, a corrupt C, an unknown signature,
# a failing selftest and a too-new host API. Split from android-appbot-mcp-check.sh so the accessibility wizard flake cannot hide this proof.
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

# wake_and_unlock: the emulator screen can be off or behind the keyguard (PR 683 run e8dbfaa:
# mCurrentFocus=null for the whole focus wait). Wake, dismiss the keyguard, keep the screen on.
# Test-only; every adb call is non-fatal so a failed wake never aborts the check by itself.
wake_and_unlock() {
  echo "wake_and_unlock" >&2
  adb shell input keyevent KEYCODE_WAKEUP || true
  adb shell wm dismiss-keyguard || true
  adb shell svc power stayon true || true
  adb shell settings put system screen_off_timeout 2147483647 || true
  sleep 2
}
adb wait-for-device
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb install -r "$APK"
# Prevent a public-channel core from racing the bundled-A proof in this debug emulator.
# Explicit signed core_check calls still use the localhost fixture and real verification.
adb shell run-as "$PKG" mkdir -p files
adb shell run-as "$PKG" touch files/qa-offline-core-start
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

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
# The Home list is lazy: rows below the fold are not in the UI dump. Scroll down until the resource-id shows up.
tap_scroll_resid() {
  # Two passes: from where the list is now down to the bottom, then from the very top down again
  # (the row may be above the current scroll position).
  for pass in 1 2; do
    for _ in 1 2 3 4 5 6 7 8; do
      tap_by_resid "$1" && return 0
      adb shell input swipe 540 1700 540 700 300
      sleep 1
    done
    [ "$pass" -eq 1 ] && scroll_home_top
  done
  return 1
}
tap_scroll_required() {
  tap_scroll_resid "$1" && return 0
  echo "FAIL: resource-id not found in UI even after scrolling: $1" >&2
  cat ui.xml >&2 2>/dev/null
  exit 1
}
scroll_home_top() { for _ in 1 2 3 4 5 6; do adb shell input swipe 540 600 540 1800 200; done; sleep 1; }
# The Home screen keeps the service switches under a collapsed "Advanced" section: tap one of them,
# opening Advanced first when the switch is not on screen, and closing it again so the layout the
# rest of the script expects is restored.
tap_home_switch() {
  if tap_by_resid "$1"; then return 0; fi
  tap_scroll_required "home_advanced_toggle"
  sleep 2
  tap_scroll_required "$1"
  sleep 1
  tap_scroll_resid "home_advanced_toggle" || true
  scroll_home_top
}
# dismiss_anr_and_relaunch is defined in android-appbot-anr-guard.sh (sourced above) -- moved
# there 2026-11-29 (spokesman relay) since this script and android-appbot-dex-window-check.sh had
# grown identical local copies, diverging only in a --display argument the shared version now
# takes as an optional $1. See that file for the full escalation history.
# First launch generates the per-install bearer token(s). Step 7 (per-AI identity) replaced the
# single flat "token" prefs entry with a "named_tokens" JSON array (ClientSessions.kt); take the
# first entry's token, same as the app's own ClientSessions.ensureAtLeastOne() default.
adb shell am start -n $PKG/$NS.MainActivity --ez debug_skip_first_setup true
sleep 5
wake_and_unlock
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
dismiss_anr_and_relaunch

adb shell settings put secure enabled_accessibility_services $PKG/$NS.AppBotA11yService
adb shell settings put secure accessibility_enabled 1
adb shell am start -n $PKG/$NS.MainActivity
sleep 3
dismiss_anr_and_relaunch
# First launch shows a non-cancelable first-run consent screen; dismiss it (best-effort: it may
# already be gone if this is a later launch of the singleTask activity, or was already dismissed
# above for the accessibility wizard proof).
tap_by_resid "consent_continue_button" || true
sleep 1
# Accessibility is already enabled above. Confirm Home is loaded and there are no wizard nodes.
scroll_home_top
adb shell uiautomator dump /sdcard/appbot-wizard-enabled.xml >/dev/null
adb shell cat /sdcard/appbot-wizard-enabled.xml > appbot-wizard-enabled.xml
python3 - <<'PY_WIZARD'
import xml.etree.ElementTree as ET
tags = {n.get("resource-id") for n in ET.parse("appbot-wizard-enabled.xml").iter("node")}
assert "home_advanced_toggle" in tags, "AppBot Home not visible"
assert not any((tag or "").startswith("home_a11y_wizard_") for tag in tags), "Guide still visible after enable"
PY_WIZARD
echo "PASS: accessibility setup guide is gone once the service is enabled"
# McpServer is not exported, so start it the way a user does: tap the MCP toggle on Home.
tap_home_switch "home_mcp_switch"
sleep 5
adb forward tcp:8765 tcp:8765
URL=http://127.0.0.1:8765/mcp
BODY='{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
mcp_tool() { curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}" "$URL" | python3 -c 'import json,sys; r=json.load(sys.stdin)["result"]; print(r["content"][0]["text"])'; }
# --- Core proof: start on core A, publish B and switch with no reinstall, refuse a corrupt C, a bad signature, a failing selftest, a too-new host API ---
CORE_PORT=8098
CORE_SRV_DIR="$(mktemp -d)"
CORE_KEYS="$(mktemp -d)"
openssl ecparam -name prime256v1 -genkey -noout -out "$CORE_KEYS/good.pem" 2>/dev/null
openssl ecparam -name prime256v1 -genkey -noout -out "$CORE_KEYS/other.pem" 2>/dev/null
CORE_PUB="$(openssl ec -in "$CORE_KEYS/good.pem" -pubout -outform DER 2>/dev/null | base64 -w0)"
CORE_A=android-appbot/app/src/main/assets/core/core.js
core_publish() {
  # core_publish VERSION MINHOST SCRIPT KEY: serve core-VERSION.js and a manifest signed with KEY over VERSION|MINHOST|sha256
  local ver="$1" min="$2" js="$3" key="$4" sha sig
  cp "$js" "$CORE_SRV_DIR/core-$ver.js"
  sha="$(sha256sum "$js" | cut -d' ' -f1)"
  sig="$(printf '%s' "$ver|$min|$sha" | openssl dgst -sha256 -sign "$key" | base64 -w0)"
  printf '{"version":"%s","minHostApi":%s,"sha256":"%s","signature":"%s"}' "$ver" "$min" "$sha" "$sig" > "$CORE_SRV_DIR/manifest.json"
}
core_check() {
  mcp_tool core_check "{\"url\":\"http://10.0.2.2:$CORE_PORT\",\"trustKey\":\"$CORE_PUB\"}"
}
core_expect() {
  # core_expect LABEL OUTPUT PATTERN: one PASS or FAIL line
  printf '%s' "$2" | grep -q "$3" || { echo "FAIL: $1 -> $2"; exit 1; }
  echo "PASS: $1 -> $2"
}
(cd "$CORE_SRV_DIR" && exec python3 -m http.server $CORE_PORT >/dev/null 2>&1) &
CORE_SRV_PID=$!
sleep 2

APK_VERSION="$(adb shell dumpsys package "$PKG" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p' | head -1)"
[ -n "$APK_VERSION" ] || { echo "FAIL: no installed APK versionName"; exit 1; }
INIT_VERSION="$(curl -fsS -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  --data '{"jsonrpc":"2.0","id":10,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}' "$URL" | \
  python3 -c 'import json,sys; print(json.load(sys.stdin)["result"]["serverInfo"]["version"])')"
[ "$INIT_VERSION" = "$APK_VERSION" ] || { echo "FAIL: MCP initialize differs from installed APK version"; exit 1; }
check_cli_version() {
  local args="$1" version="$2" actual
  actual="$(mcp_tool wkappbot_cli "$args")"
  [ "$actual" = "appbot-android $APK_VERSION; core $version (host API 1)" ] || {
    echo "FAIL: unexpected CLI version: $actual (expected core $version)"; exit 1;
  }
}
CORE_STATUS_A="$(mcp_tool core_status '{}')"
CORE_A_VER="$(adb shell dumpsys package "$PKG" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p' | head -1)"
[ -n "$CORE_A_VER" ] || { echo "FAIL: no installed APK versionName for bundled core proof"; exit 1; }
CORE_EXPECTED_VERSION="$CORE_A_VER" python3 -c 'import json,os,sys; d=json.load(sys.stdin); assert d["coreVersion"]==os.environ["CORE_EXPECTED_VERSION"] and d["coreOrigin"]=="bundled", d' <<< "$CORE_STATUS_A"
# The bundled core's version is stamped by android-core-version.sh (desktop base.patch.run), so it moves: the channel versions of this
# test are relative to it. B..F = A+1..A+5; the stamp must never be the old fixed 1.0.0.
[ "$CORE_A_VER" != "1.0.0" ] || { echo "FAIL: the bundled core still reports the unstamped version 1.0.0"; exit 1; }
core_ver() { python3 -c 'import sys; v=sys.argv[1].split("."); print(".".join(v[:-1]+[str(int(v[-1])+int(sys.argv[2]))]))' "$CORE_A_VER" "$1"; }
V_B="$(core_ver 1)"; V_C="$(core_ver 2)"; V_D="$(core_ver 3)"; V_E="$(core_ver 4)"; V_F="$(core_ver 5)"
core_expect "the app starts on the APK-bundled core A" "$CORE_STATUS_A" "\"coreVersion\":\"$CORE_A_VER\".*\"coreOrigin\":\"bundled\""
printf '%s' "$CORE_STATUS_A" | grep -q '"hostApi":1' || { echo "FAIL: host API version is not 1: $CORE_STATUS_A"; exit 1; }

check_cli_version '{"args":["version"]}' "$CORE_A_VER"
check_cli_version '{"args":"--version"}' "$CORE_A_VER"

# Core B: core A plus one tool that answers without any host call.
CORE_B_JS="$CORE_SRV_DIR/b-src.js"
cp "$CORE_A" "$CORE_B_JS"
cat >> "$CORE_B_JS" <<'JS'
CORE_VERSION = "1.0.1";
TOOLS.push({ name: "core_b_marker", description: "Core B marker tool", props: {} });
HANDLERS.core_b_marker = function () { return reply("core B answers", false); };
JS
sed -i "s/^CORE_VERSION = \"1.0.1\";/CORE_VERSION = \"$V_B\";/" "$CORE_B_JS"
core_publish "$V_B" 1 "$CORE_B_JS" "$CORE_KEYS/good.pem"
CORE_SWITCH="$(core_check)"
core_expect "core B is signed, verified and switched to with no reinstall" "$CORE_SWITCH" "\"outcome\":\"switched\",\"version\":\"$V_B\""
OUT_B="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$BODY" "$URL")"
printf '%s' "$OUT_B" | grep -q 'core_b_marker' || { echo "FAIL: tools/list does not show the B-only tool"; exit 1; }
echo "PASS: tools/list shows the B-only tool core_b_marker"
core_expect "the B-only tool answers from the new core" "$(mcp_tool core_b_marker '{}')" 'core B answers'
core_expect "status reads core B from the installed package" "$(mcp_tool core_status '{}')" "\"coreVersion\":\"$V_B\".*\"coreOrigin\":\"installed\""

check_cli_version '{"args":["--version"]}' "$V_B"

# C: signed properly, then altered after signing -> sha256 mismatch.
core_publish "$V_C" 1 "$CORE_B_JS" "$CORE_KEYS/good.pem"
echo "// tampered after signing" >> "$CORE_SRV_DIR/core-$V_C.js"
core_expect "a corrupt core C is refused" "$(core_check)" '"outcome":"refused".*sha256 mismatch'
# unknown signature: a valid script signed by a key nobody trusts.
core_publish "$V_D" 1 "$CORE_B_JS" "$CORE_KEYS/other.pem"
core_expect "a bundle signed by an unknown key is refused" "$(core_check)" '"outcome":"refused".*signature does not match a trusted key'
# a properly signed core whose own selftest fails is refused before it is switched to.
CORE_BAD_JS="$CORE_SRV_DIR/bad-src.js"
cp "$CORE_B_JS" "$CORE_BAD_JS"
echo 'core.selftest = function () { return "broken on purpose"; };' >> "$CORE_BAD_JS"
core_publish "$V_E" 1 "$CORE_BAD_JS" "$CORE_KEYS/good.pem"
core_expect "a signed core that fails its selftest is refused" "$(core_check)" '"outcome":"refused".*selftest said: broken on purpose'
# The signature covers the manifest and source, but does not by itself prove the JS reports that version.
# This signs the unchanged core B implementation (reports $V_B) as another version; the running core must stay at $V_B.
V_MIS="$(core_ver 8)"
core_publish "$V_MIS" 1 "$CORE_B_JS" "$CORE_KEYS/good.pem"
core_expect "signed mismatched core version is refused" "$(core_check)" '"outcome":"refused".*runtime version does not match verified bundle manifest'
check_cli_version '{"args":["version"]}' "$V_B"
echo "PASS: downloaded signed core reports its own exact version; inconsistent manifest is refused"

# a core that needs a newer host API is skipped.
core_publish "$V_F" 99 "$CORE_B_JS" "$CORE_KEYS/good.pem"
core_expect "a core needing a newer host API is skipped and asks for an APK update" "$(core_check)" '"outcome":"skipped".*update the APK'
core_expect "core B is still the running core after every refusal" "$(mcp_tool core_status '{}')" "\"coreVersion\":\"$V_B\""
core_expect "the B-only tool still answers after every refusal" "$(mcp_tool core_b_marker '{}')" 'core B answers'
check_cli_version '{"args":["version"]}' "$V_B"
echo "PASS: APK, MCP and CLI versions agree before and after signed Android runtime update"
echo "PASS: core A to B with no reinstall, corrupt C, unknown signature, failing selftest and too-new host API all refused or skipped"
# The harness gate rides the signed core (owner order): a core OTA with a NEW rule changes the verdict with no APK reinstall, and a core whose harness
# throws makes the host fall back to the compiled stub, recorded as verdictSource=fallback.
gate_call() { # gate_call ID TOOL ARGS -> raw tools/call reply
  curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":$1,\"method\":\"tools/call\",\"params\":{\"name\":\"$2\",\"arguments\":$3}}" "$URL"
}
verdict_row() { # verdict_row TOOLUSEID -> the harness_verdict row for that call, from the most recently written session file
  local f first client file
  first="$(mcp_tool session_list '{}' | python3 -c 'import json,sys; s=max(json.load(sys.stdin)["sessions"], key=lambda x: x["modifiedAt"]); print(s["client"]+" "+s["file"])')"
  client="${first%% *}"; file="${first#* }"
  mcp_tool session_read "$(python3 -c 'import json,sys; print(json.dumps({"client":sys.argv[1],"file":sys.argv[2],"maxBytes":262144}))' "$client" "$file")" | python3 -c '
import json,sys
want=sys.argv[1]
rows=[json.loads(l) for l in json.load(sys.stdin)["text"].splitlines() if l.strip()]
v=[r for r in rows if r.get("subtype")=="harness_verdict" and r.get("toolUseId")==want]
print(json.dumps(v[-1]) if v else "")' "$1"
}
V_G="$(core_ver 6)"; V_H="$(core_ver 7)"
# core G: B plus a NEW harness rule that blocks speak. The same call that was allowed before is now refused, decided by the core, no APK reinstall.
G_JS="$CORE_SRV_DIR/g-src.js"; cp "$CORE_B_JS" "$G_JS"
cat >> "$G_JS" <<'JS'
var __origDecide = harnessCore.decide;
harnessCore.version = "core-g-rule";
harnessCore.decide = function (i) {
  if (i.tool === "speak") return { verdict: "block", text: "core G rule: speak is blocked", skill: "core-g" };
  return __origDecide(i);
};
JS
sed -i "s/^CORE_VERSION = .*/CORE_VERSION = \"$V_G\";/" "$G_JS"
core_publish "$V_G" 1 "$G_JS" "$CORE_KEYS/good.pem"
core_expect "core G (new harness rule) is signed, verified and switched to" "$(core_check)" "\"outcome\":\"switched\",\"version\":\"$V_G\""
GATE_G="$(gate_call 5151 speak '{"text":"core G must refuse this"}')"
printf '%s' "$GATE_G" | python3 -c 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] is True and "core G rule" in r["content"][0]["text"], r' || { echo "FAIL: the new core rule did not refuse the call: $GATE_G"; exit 1; }
VG="$(verdict_row 5151)"
printf '%s' "$VG" | python3 -c 'import json,sys; v=json.loads(sys.stdin.read()); assert v["verdict"]=="block" and v["verdictSource"]=="core" and v["coreVersion"]==sys.argv[1] and v["skill"]=="core-g", v' "$V_G" || { echo "FAIL: verdict row after core G: $VG"; exit 1; }
echo "PASS: a core OTA changed the gate without reinstalling the APK: refused with verdictSource=core coreVersion=$V_G"
# core H: signed, loads, but its harness throws -> the host falls back to the compiled stub (which still blocks the test rule).
H_JS="$CORE_SRV_DIR/h-src.js"; cp "$CORE_B_JS" "$H_JS"
cat >> "$H_JS" <<'JS'
core.harness = function () { throw new Error("harness broken on purpose"); };
JS
sed -i "s/^CORE_VERSION = .*/CORE_VERSION = \"$V_H\";/" "$H_JS"
core_publish "$V_H" 1 "$H_JS" "$CORE_KEYS/good.pem"
core_expect "core H (throwing harness) is switched to" "$(core_check)" "\"outcome\":\"switched\",\"version\":\"$V_H\""
GATE_H="$(gate_call 5252 speak '{"text":"x","__harness_test_block":true}')"
printf '%s' "$GATE_H" | python3 -c 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] is True and "harness-core test rule" in r["content"][0]["text"], r' || { echo "FAIL: the compiled fallback did not refuse: $GATE_H"; exit 1; }
VH="$(verdict_row 5252)"
printf '%s' "$VH" | python3 -c 'import json,sys; v=json.loads(sys.stdin.read()); assert v["verdict"]=="block" and v["verdictSource"]=="fallback" and "coreVersion" not in v, v' || { echo "FAIL: fallback verdict row: $VH"; exit 1; }
echo "PASS: a core whose harness throws falls back to the compiled stub, recorded as verdictSource=fallback"
# a warn is recorded and the call still runs (the ONE warn: repo or work files in a path Android may purge or replace).
GATE_W="$(gate_call 5353 saf_write '{"path":"/data/user/0/kr.kivilab.appbot.debug/cache/tmp/proj/a.txt","text":"x"}')"
VW="$(verdict_row 5353)"
printf '%s' "$VW" | python3 -c 'import json,sys; v=json.loads(sys.stdin.read()); assert v["verdict"]=="warn" and v["skill"]=="storage-purgeable-path", v' || { echo "FAIL: warn verdict row: $VW ($GATE_W)"; exit 1; }
printf '%s' "$GATE_W" | grep -q "harness-core test rule" && { echo "FAIL: a warn blocked the call"; exit 1; }
echo "PASS: a purgeable-path write is warned, recorded, and not blocked"
# storage: session files live under filesDir/sessions; nothing session-shaped is in cacheDir.
adb shell run-as $PKG ls files/sessions | grep -q . || { echo "FAIL: no files/sessions"; exit 1; }
[ -z "$(adb shell run-as $PKG find cache -name '*.jsonl' 2>/dev/null | tr -d '\r')" ] || { echo "FAIL: a jsonl session file is in cacheDir"; exit 1; }
echo "PASS: session files are under filesDir/sessions and none is in cacheDir"
kill "$CORE_SRV_PID" 2>/dev/null || true
