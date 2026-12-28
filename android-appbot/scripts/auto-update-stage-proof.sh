#!/usr/bin/env bash
# Sourced only by existing disposable emulator PR N+1 test. No physical phone.
auto_stage_status_matches() {
  python3 -c '
import json,sys
d=json.loads(sys.argv[1]); installed,newer,sessions=map(int,[sys.argv[2],sys.argv[3],sys.argv[5]])
assert d.get("installedVersionCode")==installed and d.get("latestVersionCode")==newer
assert d.get("latestSha256")==sys.argv[4] and d.get("installPhase")=="IDLE"
assert type(d.get("debugOwnInstallSessionCount")) is int and d["debugOwnInstallSessionCount"]==sessions
' "$@"
}
run_auto_stage_proof() {
  local installed="$1" newer="$2" digest="$3" port="$4" update_dir="$5" before sessions pid state got ok=0
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
  before="$(mcp_tool apk_update_status '{}')"
  sessions="$(printf '%s' "$before" | python3 -c 'import json,sys; d=json.load(sys.stdin); n=d.get("debugOwnInstallSessionCount"); assert type(n) is int; print(n)')"
  pid="$(adb shell pidof "$PKG" | tr -d '\r')"
  [ -n "$pid" ]
  # Explicit debug-only request exercises the same automatic staging branch.
  adb shell am start -n "$PKG/$NS.MainActivity" --es debug_update_base_url "http://10.0.2.2:$port/mcp.json" --ez debug_update_automatic_stage true
  for _ in $(seq 1 40); do
    if top_focus_line | grep -Eq ' (com\.(google\.)?android\.packageinstaller|com\.(google\.)?android\.permissioncontroller)/'; then
      echo "FAIL: automatic preparation opened an installer or permission window"; return 1
    fi
    state="$(mcp_tool apk_update_status '{}' 2>/dev/null || true)"
    if auto_stage_status_matches "$state" "$installed" "$newer" "$digest" "$sessions" 2>/dev/null; then
      if adb shell run-as "$PKG" test -f cache/appbot-auto-verified.apk; then
        got="$(adb exec-out run-as "$PKG" cat cache/appbot-auto-verified.apk | sha256sum | awk '{print $1}')"
        [ "$got" = "$digest" ] || { echo "FAIL: actual prepared cache digest mismatch"; return 1; }
        if adb shell dumpsys notification --noredact | grep -F 'WKAppBot 새 버전 준비 완료' >/dev/null; then ok=1; break; fi
      fi
    fi
    sleep 1
  done
  [ "$ok" = 1 ] && [ "$(adb shell pidof "$PKG" | tr -d '\r')" = "$pid" ]
  echo "PASS: automatic exact N+1 cache + ordinary owner notice, no installer session or process replacement"
  # Only the ordinary owner action requests the existing system confirmation.
  ensure_app_focus
  settings_open_required
  # The normal refresh link is visible only while no newer version is known.
  # Stage proof above used N+1; now give metadata-only a temporary installed-version response.
  # Restore exact N+1 server JSON without refreshing UI, then invoke ordinary visible refresh.
  cp "$update_dir/mcp.json" "$update_dir/mcp-stage-newer.json"
  python3 - "$update_dir/mcp.json" "$installed" <<'PYJSON'
import json,os,sys
path=sys.argv[1]
with open(path) as f: d=json.load(f)
d["versionCode"]=int(sys.argv[2])
with open(path+".next","w") as f: json.dump(d,f)
os.replace(path+".next",path)
PYJSON
  adb shell am start -n "$PKG/$NS.MainActivity" --es debug_update_base_url "http://10.0.2.2:$port/mcp.json" --ez debug_update_metadata_only true
  ok=0
  for _ in $(seq 1 20); do
    state="$(mcp_tool apk_update_status '{}' 2>/dev/null || true)"
    if auto_stage_status_matches "$state" "$installed" "$installed" "$digest" "$sessions" 2>/dev/null; then ok=1; break; fi
    sleep 1
  done
  [ "$ok" = 1 ] && [ "$(adb shell pidof "$PKG" | tr -d '\r')" = "$pid" ]
  ensure_app_focus
  settings_open_required
  mv "$update_dir/mcp-stage-newer.json" "$update_dir/mcp.json"
  # Refresh must neither create a session nor launch Android's installer.
  # Keep sampling beyond a fast IDLE response so a late callback cannot masquerade as success.
  tap_scroll_resid "settings_update_recheck_link"
  for _ in $(seq 1 10); do
    if top_focus_line | grep -Eq ' (com\.(google\.)?android\.packageinstaller|com\.(google\.)?android\.permissioncontroller)/'; then
      echo "FAIL: refresh opened an installer or permission window"; return 1
    fi
    state="$(mcp_tool apk_update_status '{}')"
    printf '%s' "$state" | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["installedVersionCode"]==int(sys.argv[1])
assert d["debugOwnInstallSessionCount"]==int(sys.argv[2])
assert d["installPhase"] not in ("AWAITING_CONFIRMATION","AWAITING_PERMISSION")
' "$installed" "$sessions"
    [ "$(adb shell pidof "$PKG" | tr -d '\r')" = "$pid" ]
    sleep 1
  done
  auto_stage_status_matches "$state" "$installed" "$newer" "$digest" "$sessions"
  echo "PASS: ordinary Settings refresh retains verified cache and creates no installer session"
  tap_scroll_resid "settings_update_install_button"
  ok=0
  for _ in $(seq 1 30); do
    if top_focus_line | grep -Eq ' (com\.(google\.)?android\.packageinstaller|com\.(google\.)?android\.permissioncontroller)/'; then
      state="$(mcp_tool apk_update_status '{}')"
      printf '%s' "$state" | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["installedVersionCode"]==int(sys.argv[1])
assert d["installPhase"]=="AWAITING_CONFIRMATION"
assert d["debugOwnInstallSessionCount"]>int(sys.argv[2])
' "$installed" "$sessions"
      ok=1; break
    fi
    sleep 1
  done
  [ "$ok" = 1 ]
  adb shell rm -f /sdcard/ui.xml
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null
  # Cancel the synthetic emulator installer. Never approve an install here.
  tap_by_resid "android:id/button2" || tap_if_present "Cancel" || tap_if_present "취소"
  ok=0
  for _ in $(seq 1 20); do
    state="$(mcp_tool apk_update_status '{}' 2>/dev/null || true)"
    if printf '%s' "$state" | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["installedVersionCode"]==int(sys.argv[1])
assert d["debugOwnInstallSessionCount"]==int(sys.argv[2])
assert d["installPhase"] not in ("VERIFYING","AWAITING_CONFIRMATION")
' "$installed" "$sessions" 2>/dev/null; then ok=1; break; fi
    sleep 1
  done
  [ "$ok" = 1 ]
  echo "PASS: explicit normal Settings action reached Android confirmation; canceled exact N+1 remained uninstalled"
}
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  # Pure local status parser self-test; no adb, network or actual install.
  set -euo pipefail
  sha="$(printf 'a%.0s' {1..64})"
  good="{\"installedVersionCode\":1,\"latestVersionCode\":2,\"latestSha256\":\"$sha\",\"installPhase\":\"IDLE\",\"debugOwnInstallSessionCount\":0}"
  auto_stage_status_matches "$good" 1 2 "$sha" 0
  if auto_stage_status_matches "$good" 1 2 "$sha" 1 >/dev/null 2>&1; then exit 1; fi
  if auto_stage_status_matches "$good" 2 2 "$sha" 0 >/dev/null 2>&1; then exit 1; fi
  echo "PASS: automatic-stage status parser positive and two negatives"
fi
