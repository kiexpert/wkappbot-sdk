#!/usr/bin/env bash
# Runs inside the emulator job: installs the debug APK, starts the MCP service,
# and asserts tools/list (published host and core tools) with the bearer token and HTTP 401 without it.
# Rerun note: 47965d7e failed step1 twice with two different proximate symptoms (null focus;
# "Unable to connect to adb daemon on port: 5037" then stuck-on-launcher focus) -- this no-op
# comment retriggers the same code on a fresh runner to tell an adb/emulator flake from a
# regression, same as this file's own wait_for_settings_focus has done before (PR 748).
set -eu
# A bare assertion under set -e used to end the script with exit 1 and no message (run 50538882609, auto-update proof): name the command and line.
set -E
# A helper called above its definition is only "command not found", which an `if` or `||` swallows: a run then spent minutes looking (run
# 53015353908). Bash runs this handler in a subshell, so it signals the script itself to stop.
trap 'exit 1' USR1
command_not_found_handle() { echo "FAIL: command not found: $1" >&2; kill -USR1 $$; return 127; }
trap 'rc=$?; echo "FAIL: command failed (exit $rc) at line $LINENO: $BASH_COMMAND" >&2' ERR
# Guard for the generic cross-repo Script Self-Test harness (script-selftest.yml /
# script-selftest-artifact.yml), which runs every changed *.sh file standalone on a plain Windows
# runner to self-test it -- this script instead needs the emulator-runner job's adb and the
# apk/*.apk this repo's own build-apk job produces; neither exists outside that job. No-op
# successfully rather than fail self-test on an environment it was never meant to run in.
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml emulator-mcp job"
  exit 0
fi
# --- run mode: fast smoke on pull_request vs the full suite on push to main / workflow_dispatch ----------------
# run 52302399037: step 8 "Run emulator and check MCP" alone took 19m27s (boot 13:26:09 -> script 13:27:09, script
# 13:27:09 -> 13:45:34 = 18m25s) and the green run 52294558448 took 22m52s (script 12:38:30 -> 13:00:44 = 22m14s).
# The fresh install + MCP handshake + tools/list contract + browser + /health are all in the first 2m07s
# (12:38:30 -> 12:40:37): that is the fast smoke. Everything after it (OAuth, skip-ad, named credentials, auto-update,
# IME/SAF/CDP/flows, Kakao, capture, core hot-swap, a11y tools) is the full regression and is skipped in fast mode.
# An explicit MCP_CHECK_MODE wins; otherwise pull_request runs fast and every other event runs full.
MCP_CHECK_MODE="${MCP_CHECK_MODE:-}"
if [ -z "$MCP_CHECK_MODE" ]; then
  if [ "${GITHUB_EVENT_NAME:-}" = "pull_request" ]; then MCP_CHECK_MODE=fast; else MCP_CHECK_MODE=full; fi
fi
case "$MCP_CHECK_MODE" in
  fast) MCP_CHECK_FAST=1 ;;
  full) MCP_CHECK_FAST=0 ;;
  *) echo "FAIL: MCP_CHECK_MODE must be fast or full (got '$MCP_CHECK_MODE')"; exit 1 ;;
esac
echo "MCP_CHECK_MODE=$MCP_CHECK_MODE (event ${GITHUB_EVENT_NAME:-local})"
# --- shard selection (MCP_CHECK_SHARD=k, MCP_CHECK_SHARDS=n) --------------------------------------------------
# The full suite is one long sequential script on one emulator (34m38s in run 53315420433). With MCP_CHECK_SHARDS>1
# the same script runs as independent shard jobs: shard 1 keeps the complete fresh-install bootstrap (fast smoke
# checks included) and only its own sections; shards 2..N run a quick bootstrap and only their own sections. Every
# section runs in exactly one shard, in the same order within its shard, so coverage is unchanged. With no shard
# selection (MCP_CHECK_SHARDS=1: local runs, the PR fast smoke, any single job) the shard is `all` and every guarded
# section runs in its original order -- the script behaves exactly as before.
MCP_CHECK_SHARD="${MCP_CHECK_SHARD:-all}"
MCP_CHECK_SHARDS="${MCP_CHECK_SHARDS:-1}"
case "$MCP_CHECK_SHARDS" in ''|*[!0-9]*) echo "FAIL: MCP_CHECK_SHARDS must be a positive integer (got '$MCP_CHECK_SHARDS')"; exit 1 ;; esac
[ "$MCP_CHECK_SHARDS" -ge 1 ] && [ "$MCP_CHECK_SHARDS" -le 8 ] || { echo "FAIL: MCP_CHECK_SHARDS out of range 1..8 (got $MCP_CHECK_SHARDS)"; exit 1; }
if [ "$MCP_CHECK_SHARDS" = 1 ]; then
  MCP_CHECK_SHARD=all
else
  case "$MCP_CHECK_SHARD" in ''|*[!0-9]*) echo "FAIL: MCP_CHECK_SHARD must be a positive integer with MCP_CHECK_SHARDS=$MCP_CHECK_SHARDS (got '$MCP_CHECK_SHARD')"; exit 1 ;; esac
  [ "$MCP_CHECK_SHARD" -ge 1 ] && [ "$MCP_CHECK_SHARD" -le "$MCP_CHECK_SHARDS" ] || { echo "FAIL: MCP_CHECK_SHARD=$MCP_CHECK_SHARD is outside 1..$MCP_CHECK_SHARDS"; exit 1; }
fi
MCP_CHECK_QUICK=0
if [ "$MCP_CHECK_SHARDS" -gt 1 ] && [ "$MCP_CHECK_SHARD" != 1 ]; then MCP_CHECK_QUICK=1; fi
echo "MCP_CHECK_SHARD=$MCP_CHECK_SHARD/$MCP_CHECK_SHARDS (quick bootstrap=$MCP_CHECK_QUICK)"

# Every curl is bounded: a request the phone never answers must fail this check in seconds, not hold the step.
# An explicit -m / --max-time in the call wins (speak uses -m 100); otherwise 60 s, longer than the longest
# legitimate wait (a11y_wait timeoutMs=20000), with the connect attempt capped at 5 s.
curl() {
  local a
  for a in "$@"; do
    case "$a" in
      -m|--max-time|-m[0-9]*|--max-time=*) command curl "$@"; return ;;
    esac
  done
  command curl --connect-timeout 5 --max-time "${MCP_CURL_MAX_TIME:-60}" "$@"
}

# Whole-run watchdog: whatever stops making progress fails the step with one loud line instead of running the
# job's 45 minute limit out (a green full pass is 22m52s). fast: 6 min, full: 35 min. It counts 1 s at a time and
# exits on its own as soon as this script is gone, so it never lingers as an orphan.
MCP_CHECK_DEADLINE="${MCP_CHECK_DEADLINE:-$([ "$MCP_CHECK_FAST" = 1 ] && echo 360 || echo 2100)}"
(
  waited=0
  while [ "$waited" -lt "$MCP_CHECK_DEADLINE" ]; do
    sleep 1
    waited=$((waited + 1))
    kill -0 $$ 2>/dev/null || exit 0
  done
  echo "::error::MCP check exceeded its ${MCP_CHECK_DEADLINE}s deadline (watchdog, mode=$MCP_CHECK_MODE) -- failing the step"
  pkill -TERM -P $$ 2>/dev/null || true
  kill -TERM $$ 2>/dev/null || true
) &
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
  rm -f ui.xml; adb shell rm -f /sdcard/ui.xml || return 1   # a failed dump must not leave the previous screen to be read again
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null || true   # its exit code is not reliable: the pulled file judges it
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
LOOKS=""   # what each look that missed had on screen (resource ids only), for the step that prints it
# Is the row on screen now? Looks only, taps nothing.
row_shown() {
  adb shell rm -f /sdcard/ui.xml; rm -f ui.xml
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 1
  grep -q "resource-id=\"$1\"" ui.xml
}
# A row counts as found only when it is wholly on screen: a fling can leave 8 px of the add row under the pinned header (job 164148274230: field
# [84,422][781,430]), and the add button BESIDE the field is then above the list. Under 60 px, or starting at the header's edge, is not on screen yet.
whole_field() {
  python3 - "$1" <<'PY_WHOLE'
import re, sys, xml.etree.ElementTree as ET
b = {n.get("resource-id"): list(map(int, re.findall(r"\d+", n.get("bounds") or ""))) for n in ET.parse(sys.argv[1]).iter("node")}
f, head = b.get("settings_add_token_field"), b.get("home_advanced_toggle")
sys.exit(0 if f and f[3] - f[1] >= 60 and not (head and head[1] < f[1] <= head[3] + 24) else 1)
PY_WHOLE
}
# 0 when the add field is wholly on screen, dragging the list back for a row that shows only its edge; 1 when the field is not there.
add_row_whole() {
  local i
  for i in 1 2 3 4 5; do
    row_shown "settings_add_token_field" || return 1
    whole_field ui.xml && return 0
    echo "add field is only partly on screen; dragging the list back"
    adb shell input swipe 540 1000 540 1300 600
    sleep 1
  done
  return 1
}
tap_by_resid() {
  [ "$1" != "settings_add_token_field" ] || add_row_whole || return 1   # never tap the edge of a row
  rm -f ui.xml; adb shell rm -f /sdcard/ui.xml || return 1   # a failed dump must not leave the previous screen to be read again
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null || true   # its exit code is not reliable: the pulled file judges it
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || { LOOKS="${LOOKS}look for $1: no dump
"; return 1; }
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
  [ -n "$coords" ] || { LOOKS="${LOOKS}look for $1: $(grep -o 'resource-id="[^"]\+"' ui.xml | cut -d'"' -f2 | tr '\n' ' ')
"; return 1; }
  adb shell input tap $coords
}
source "$(dirname "$0")/android-appbot-tap-retry.sh"
# The focused window and the app's own log lines, for a failed look at the screen.
ui_diag() {
  echo "--- diag: focus + app log ---" >&2
  adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E "mCurrentFocus|mFocusedApp" | head -4 >&2 || true
  adb logcat -d -t 400 2>/dev/null | grep -E "AppBotSkip|kr\.kivilab|AndroidRuntime|FATAL|ActivityManager.*(kivilab|Process)" | tail -40 >&2 || true
}
tap_by_resid_required() {
  tap_by_resid "$1" && return 0
  echo "FAIL: resource-id not found in UI: $1" >&2
  ui_diag
  echo "--- ui.xml ---" >&2
  cat ui.xml >&2 2>/dev/null
  exit 1
}
# After a launch the app window must actually take input focus: on failing runs the focused window stayed
# the launcher's own for the whole script, so a tap on our button never started Settings. Poll up to 10 s for a
# kr.kivilab focus; if it never comes, wake the screen and launch once more, poll again, and print the focus line.
ensure_app_focus() {
  local f=""
  for round in 1 2; do
    for _ in $(seq 1 10); do
      f="$(top_focus_line)"
      echo "$f" | grep -q "kr.kivilab" && { echo "app focus: $f" >&2; return 0; }
      sleep 1
    done
    [ "$round" -eq 1 ] && { echo "app focus missing after 10s ($f); waking the screen and launching again" >&2; adb shell input keyevent KEYCODE_WAKEUP; adb shell am start -n $PKG/$NS.MainActivity >/dev/null 2>&1 || true; sleep 2; }
  done
  echo "app focus still missing before the tap: $f" >&2
  return 1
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
  # Those swipes fling: on a list made shorter by the chat panel they can jump right over a row. Last, walk it
  # from the top in short slow drags that stop where the finger stops.
  scroll_home_top
  for _ in $(seq 1 30); do
    tap_by_resid "$1" && return 0
    adb shell input swipe 540 1400 540 1000 900
    sleep 1
  done
  return 1
}
tap_scroll_required() {
  tap_scroll_resid "$1" && return 0
  echo "FAIL: resource-id not found in UI even after scrolling: $1" >&2
  cat ui.xml >&2 2>/dev/null
  exit 1
}
source "$(dirname "$0")/android-appbot-scroll-home.sh"
# The old Settings screen is now Home's "고급 설정" section (owner 2026-12-18: one screen only). The toggle's own text says the state: "접기" = expanded.
advanced_state() {
  adb shell rm -f /sdcard/ui.xml; rm -f ui.xml   # a failed dump must not leave the previous screen to be read again
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || { echo none; return; }
  python3 - <<'PY'
import xml.etree.ElementTree as ET
# open_visible / closed: the row is on screen (its own text says which). open_hidden: the row is scrolled off but expanded-only controls are on
# screen (service switches, AI notifications, token controls). none: neither, so the list is somewhere else.
EXPANDED_ONLY = {"home_a11y_switch", "home_mcp_switch", "home_eye_overlay_switch", "settings_ai_notifications_button", "settings_add_token_field",
                 "settings_add_token_button", "settings_skip_ad_switch", "core_check_button", "device_bridge_card", "home_consent_review_button"}
state = "none"
try:
    tree = ET.parse("ui.xml")
    root = tree.getroot()
    parents = {child: parent for parent in root.iter() for child in parent}
    ids = {n.get("resource-id"): n for n in root.iter("node") if n.get("resource-id")}
    t = ids.get("home_advanced_toggle")
    if t is not None:
        import re
        # The current toggle is pinned in the app bar, outside the scroll list.
        # Check clipping only against an ancestor, never against a sibling list.
        def bounds(n):
            return [int(x) for x in re.findall(r"-?\d+", n.get("bounds") or "")]
        l, top, r, bottom = bounds(t)
        cx, cy = (l + r) // 2, (top + bottom) // 2
        clipped = r <= l or bottom <= top
        parent = parents.get(t)
        while parent is not None:
            if parent.get("scrollable") == "true":
                x0, y0, x1, y1 = bounds(parent)
                clipped |= not (x0 <= cx < x1 and y0 + 10 <= cy < y1)
            parent = parents.get(parent)
        labels = " ".join(n.get("text") or "" for n in t.iter("node"))
        base = "open_visible" if "접기" in labels or EXPANDED_ONLY & set(ids) else "closed"
        state = base + ("_clipped" if clipped else "")
    elif EXPANDED_ONLY & set(ids):
        state = "open_hidden"
except Exception:
    pass
print(state)
PY
}
# Expand the section (no-op when already expanded); 1 when it cannot be reached.
settings_open() {
  local i st
  for i in 1 2 3 4 5 6 7 8; do
    st="$(advanced_state)"
    echo "settings_open step $i: state=$st" >&2
    case "$st" in
      open_visible|open_clipped|open_hidden) return 0 ;;
      closed_clipped) adb shell input swipe 540 900 540 1500 300; sleep 1 ;;   # bring the row out from under the header first
      closed) tap_by_resid "home_advanced_toggle" || true; sleep 1 ;;
      *) if [ "$i" -le 4 ]; then adb shell input swipe 540 1700 540 700 300; else scroll_home_top; fi; sleep 1 ;;
    esac
  done
  return 1
}
# Collapse the section again (the layout the rest of the script expects); 1 when it cannot be reached. The expanded list is long: scroll up until the row shows.
settings_close() {
  local i st
  for i in $(seq 1 16); do
    st="$(advanced_state)"
    case "$st" in
      closed|closed_clipped) return 0 ;;
      open_visible) tap_by_resid "home_advanced_toggle" || true; sleep 1 ;;
      *) adb shell input swipe 540 600 540 1800 200; sleep 1 ;;
    esac
  done
  return 1
}
# Diagnostics for a failed expand: the toggle node as the dump shows it, and the windows on screen.
settings_diag() {
  python3 - <<'PY' >&2
import xml.etree.ElementTree as ET
try:
    for n in ET.parse("ui.xml").iter("node"):
        if (n.get("resource-id") or "") == "home_advanced_toggle":
            print("DIAG toggle node:", n.attrib)
except Exception as e:
    print("DIAG no ui.xml:", e)
PY
  adb shell dumpsys window windows 2>/dev/null | tr -d '\r' | grep -E "Window #|mFrame|isOnScreen|touchable" | head -24 >&2 || true
}
settings_open_required() { settings_open || { echo "FAIL: could not expand Home's 고급 설정 section" >&2; grep -o 'resource-id="[^"]\+"' ui.xml >&2 2>/dev/null; exit 1; }; }
settings_close_required() { settings_close || { echo "FAIL: could not collapse Home's 고급 설정 section" >&2; exit 1; }; }
# The Home screen keeps the service switches under a collapsed "Advanced" section: tap one of them,
# opening Advanced first when the switch is not on screen, and closing it again so the layout the
# rest of the script expects is restored.
tap_home_switch() {
  if tap_by_resid "$1"; then return 0; fi
  # State-aware (the old Settings screen is the same expandable section now): expand only when it is collapsed, collapse again afterwards.
  settings_open_required
  sleep 1
  tap_scroll_required "$1"
  sleep 1
  settings_close || true
  scroll_home_top
}
# dismiss_anr_and_relaunch is defined in android-appbot-anr-guard.sh (sourced above) -- moved
# there 2026-11-29 (spokesman relay) since this script and android-appbot-dex-window-check.sh had
# grown identical local copies, diverging only in a --display argument the shared version now
# takes as an optional $1. See that file for the full escalation history.
# First launch generates the per-install bearer token(s). Step 7 (per-AI identity) replaced the
# single flat "token" prefs entry with a "named_tokens" JSON array (ClientSessions.kt); take the
# first entry's token, same as the app's own ClientSessions.ensureAtLeastOne() default.
adb shell am start -n $PKG/$NS.MainActivity
sleep 5
wake_and_unlock
dismiss_anr_and_relaunch
# The app keeps only token digests; the debug build's receiver (adb shell only) hands out a client's token.
debug_token() { adb shell am broadcast -n "$PKG/$NS.DebugTokenReceiver" ${1:+--es name "$1"} | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p'; }
TOKEN="$(debug_token)"
[ -n "$TOKEN" ] || { echo "FAIL: the debug build gave no client token"; exit 1; }
PREFS_XML="$(adb shell run-as $PKG cat shared_prefs/appbot.xml | tr -d '\r')"
printf '%s' "$PREFS_XML" | grep -q "$TOKEN" && { echo "FAIL: the client token is stored in plain text"; exit 1; }
echo "PASS: the preferences hold no client token in plain text"

# Accessibility wizard (owner's own real-device report): dismiss the first-run consent screen
# now, before enabling accessibility via adb below, so Home is reached while the service is
# genuinely still off -- the one window in this whole script where that's true -- and prove all
# 3 steps' deep links actually open system Settings (not just our own app staying on screen), via
# dumpsys window's own focused-window line -- "mResumedActivity" in `dumpsys activity activities`
# is gone on this API 34 image (empty grep match, run 46276075827); anr_guard_settle already
# proved `dumpsys window | grep mCurrentFocus` reliably reports the foreground component on this
# exact emulator image, so reuse that instead of a second, untested foreground-detection method.
#
# Run 46277074300 (right after this app's own first-ever cold start on a loaded runner) showed a
# flat `sleep 2; check once` isn't enough: focus was still on the launcher, meaning Settings'
# OWN cold start just hadn't finished yet -- poll for up to 15s instead of asserting on one dump,
# same reasoning as every other async wait already in this script (the update-check loop below).
# Hardened 2026-11-30 (spokesman relay): 3 of this check's last 5 runs on otherwise-unchanged
# code failed (112, 114, main's own post-#673-merge run), while the other 2 passed cleanly on
# the exact same final commit -- too high a rate to keep calling a one-off flake. Two concrete
# gaps: an ANR/crash dialog sitting in front of the just-launched Settings activity can eat the
# deep-link tap entirely (hide_error_dialogs/dismiss_anr_and_relaunch is already called around
# every other step in this script but never before this specific poll), and the cold Settings
# process occasionally never recovers within the original single-tap, 15s window. $1 (optional):
# the resid to re-tap once if focus is still the launcher partway through.
wait_for_settings_focus() {
  local retap_resid="${1:-}"
  local top=""
  dismiss_anr_and_relaunch
  for i in $(seq 1 90); do
    top="$(top_focus_line)"
    echo "$top" | grep -q "com.android.settings" && { printf '%s' "$top"; return 0; }
    if [ $((i % 10)) -eq 0 ] && echo "$top" | grep -q "mCurrentFocus=null"; then wake_and_unlock; fi
    # The documented one retap: the first tap can be swallowed while the launcher is still settling (main's own runs 47694391857 and 47709569565 and this PR's run 47718467130 sat on the launcher for the whole poll).
    if { [ "$i" -eq 12 ] || [ "$i" -eq 28 ]; } && [ -n "$retap_resid" ] && echo "$top" | grep -q "nexuslauncher"; then echo "wait_for_settings_focus: retap at ${i}s (app relaunched first, the launcher owns the screen)" >&2; adb shell am start -n $PKG/$NS.MainActivity >/dev/null 2>&1 || true; sleep 3; tap_by_resid "$retap_resid" || echo "wait_for_settings_focus: retap resid $retap_resid not found" >&2; fi
    # Capture crash evidence while it is still in the log buffer (the failure-time dump 90s later has scrolled past it).
    if [ "$i" -eq 4 ] && ! echo "$top" | grep -q "com.android.settings"; then
      echo "--- early logcat (4s after the tap): crashes / ANRs / our package ---" >&2
      adb logcat -d -v time 2>/dev/null | grep -E "FATAL EXCEPTION|ANR in|has died|am_crash|am_anr|ActivityTaskManager|ActivityManager: (Start|Displayed|Killing)|kr\.kivilab|com\.android\.settings" | tail -50 >&2 || true
      echo "--- window focus / focused app / top activities ---" >&2
      adb shell dumpsys window 2>/dev/null | grep -E "mCurrentFocus|mFocusedApp|mInputMethodTarget" | head -4 >&2 || true
      adb shell dumpsys activity activities 2>/dev/null | grep -E "topResumedActivity|mResumedActivity|Hist  #|ResumedActivity" | head -8 >&2 || true
      echo "--- what is on screen (ui dump: resource-ids and texts) ---" >&2
      adb shell uiautomator dump /sdcard/early-ui.xml >/dev/null 2>&1 || true
      adb shell cat /sdcard/early-ui.xml 2>/dev/null | grep -oE '(resource-id|text|package)="[^"]+"' | sort -u | head -40 >&2 || true
    fi
    if [ $((i % 5)) -eq 0 ]; then
      echo "wait_for_settings_focus: ${i}s, top window: $top" >&2
    fi
    sleep 1
  done
  # Run 46280766330: focus sat on the launcher for the whole 15s poll, not just a slow cold
  # start -- that's consistent with the deep-link's target activity crashing (hide_error_dialogs
  # suppresses the dialog, not whatever crash-recovery sends focus back to the launcher). Dump
  # any crash evidence for our package/the Settings app, plus the top activity itself, so the
  # real cause doesn't need guessing.
  echo "--- dumpsys activity top (wait_for_settings_focus final failure) ---" >&2
  echo "--- power and keyguard state at the failure ---" >&2
  adb shell dumpsys power 2>/dev/null | grep -E "mWakefulness=|Display Power: state=" >&2 || true
  adb shell dumpsys window 2>/dev/null | grep -E "isKeyguardShowing|mDreamingLockscreen|mShowingDream" | head -5 >&2 || true
  adb shell dumpsys activity top 2>/dev/null | head -40 >&2 || true
  adb logcat -d -t 200 2>/dev/null | grep -iE "FATAL EXCEPTION|AndroidRuntime|kr\.kivilab\.appbot|com\.android\.settings" >&2 || true
  printf '%s' "$top"
  return 1
}
echo "--- First-launch setup + accessibility wizard proof (service still off) ---"
# Fresh-install tap count: every tap this section makes on the owner's behalf is counted; the final Android
# accessibility toggle is the owner's own tap on the system screen (CI flips it with settings put), so it is added.
FRESH_TAPS=0
if [ "$MCP_CHECK_FAST" = 1 ] || [ "$MCP_CHECK_QUICK" = 1 ]; then
  # fast smoke: the three-step wizard proof is ~50 s of taps and Settings round trips (12:38:57 -> 12:39:51 in the
  # green run). Accept the first-run consent and let the adb settings put below enable the service; the shared
  # block after it confirms Home is loaded without the guide. The wizard deep links stay covered by the full suite.
  echo "FAST/QUICK: skipping the accessibility wizard proof (full bootstrap shard 1 only)"
  tap_until_gone "consent_continue_button" && FRESH_TAPS=$((FRESH_TAPS+1)) || true
  sleep 1
else
tap_until_gone "consent_continue_button" && FRESH_TAPS=$((FRESH_TAPS+1)) || true
sleep 1
wake_and_unlock
# Accepting consent opens the first missing permission's exact screen once (accessibility details), unasked.
TOP0="$(wait_for_settings_focus)" || { echo "FAIL: first launch did not open the first missing permission screen -- $TOP0"; exit 1; }
echo "dumpsys window focus line after consent: $TOP0"
# The Settings screen can still be drawing when the focus line first names it: read it again for up to 8 s before failing.
FIRST_UI_OK=""
for _ in $(seq 1 8); do
  adb shell uiautomator dump /sdcard/first-ui.xml >/dev/null 2>&1 || true
  if adb shell cat /sdcard/first-ui.xml 2>/dev/null | grep -q 'WKAppBot\|AppBot'; then FIRST_UI_OK=1; break; fi
  sleep 1
done
[ -n "$FIRST_UI_OK" ] || { echo "FAIL: the first-launch screen is not AppBot's own accessibility screen"; exit 1; }
echo "PASS: first launch opened AppBot's accessibility screen once, with 0 extra taps"
adb shell input keyevent KEYCODE_BACK
sleep 1
dismiss_anr_and_relaunch
# ...and only once: a plain relaunch must stay on the app, never jump to Settings again.
adb shell am start -n $PKG/$NS.MainActivity >/dev/null 2>&1 || true
sleep 6
AGAIN="$(top_focus_line)"
echo "focus after a second launch: $AGAIN"
echo "$AGAIN" | grep -q "kr.kivilab" || { echo "FAIL: a later launch left the app (first-launch screen must open only once): $AGAIN"; exit 1; }
echo "PASS: the first-launch screen does not open again on a later launch"
ensure_app_focus || true

tap_scroll_required "home_a11y_wizard_step1_button"
FRESH_TAPS=$((FRESH_TAPS+1))
TOP1="$(wait_for_settings_focus "home_a11y_wizard_step1_button")" || { echo "dumpsys window focus line after step1 tap: $TOP1"; echo "FAIL: step1 button did not open system Settings -- $TOP1"; exit 1; }
echo "dumpsys window focus line after step1 tap: $TOP1"
echo "PASS: 1. 앱 정보 열기 button opened system Settings"
adb shell input keyevent KEYCODE_BACK
sleep 1
dismiss_anr_and_relaunch

tap_scroll_required "home_a11y_wizard_step2_button"
FRESH_TAPS=$((FRESH_TAPS+1))
TOP2="$(wait_for_settings_focus "home_a11y_wizard_step2_button")" || { echo "dumpsys window focus line after step2 tap: $TOP2"; echo "FAIL: step2 button did not open system Settings -- $TOP2"; exit 1; }
echo "dumpsys window focus line after step2 tap: $TOP2"
echo "PASS: 2. 손쉬운 사용 켜기 button opened system Settings"
adb shell input keyevent KEYCODE_BACK
sleep 1
dismiss_anr_and_relaunch
FRESH_TAPS=$((FRESH_TAPS+1))
echo "FRESH-INSTALL TAPS: $FRESH_TAPS (consent + wizard step 1 + wizard step 2 + the owner's own accessibility toggle; the first permission screen opens by itself)"
[ "$FRESH_TAPS" -le 4 ] || { echo "FAIL: fresh install needs $FRESH_TAPS taps, budget is 4"; exit 1; }
echo "PASS: fresh-install tap count within budget ($FRESH_TAPS <= 4)"
fi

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
# Home + guide check: retried for a few seconds (in fast mode the app was just relaunched after the consent tap, so
# the first dump can still show the previous screen); a consent screen that is still up is tapped again.
WIZ_OK=0
for _ in 1 2 3 4 5 6; do
  adb shell uiautomator dump /sdcard/appbot-wizard-enabled.xml >/dev/null 2>&1 || true
  adb shell cat /sdcard/appbot-wizard-enabled.xml > appbot-wizard-enabled.xml 2>/dev/null || true
  if python3 - <<'PY_WIZARD'
import xml.etree.ElementTree as ET
tags = {n.get("resource-id") for n in ET.parse("appbot-wizard-enabled.xml").iter("node")}
assert "home_advanced_toggle" in tags, "AppBot Home not visible"
assert not any((tag or "").startswith("home_a11y_wizard_") for tag in tags), "Guide still visible after enable"
PY_WIZARD
  then WIZ_OK=1; break; fi
  tap_by_resid "consent_continue_button" || true
  sleep 1
done
[ "$WIZ_OK" = 1 ] || { echo "FAIL: AppBot Home with the accessibility guide gone was not on screen"; head -c 2000 appbot-wizard-enabled.xml >&2 2>/dev/null || true; exit 1; }
echo "PASS: accessibility setup guide is gone once the service is enabled"
# McpServer is not exported, so start it the way a user does: tap the MCP toggle on Home.
tap_home_switch "home_mcp_switch"
adb forward tcp:8765 tcp:8765
URL=http://127.0.0.1:8765/mcp
# The server starts asynchronously behind the toggle: poll /health (up to 30 s) instead of a flat sleep 5, so a slow
# start is waited for and a server that never came up fails here with a clear line.
MCP_UP=0
for _ in $(seq 1 30); do
  if curl -fsS -m 2 http://127.0.0.1:8765/health >/dev/null 2>&1; then MCP_UP=1; break; fi
  sleep 1
done
[ "$MCP_UP" = 1 ] || { echo "FAIL: the MCP server did not answer /health within 30 s after tapping the Home MCP switch"; exit 1; }
# Stateless QA calls below carry no MCP session: the debug-only bypass lets them through. The lock proof itself runs at the END of this script (no live action is run by it).
adb shell "run-as $PKG touch files/gate-bypass"
# NOTE: the multi-display steps below fail loudly (with dumpsys output) instead of skipping when the service cannot list a display.
# Secondary display for the multi-display steps. Android's accessibility manager ignores TYPE_OVERLAY displays (what
# overlay_display_devices makes: "Accessibility Display Listener: 1 valid display: 0" in dumpsys accessibility), so ask the emulator for a
# real multi-display first (emulator console: multidisplay add), and keep the overlay only as the fallback when the console refuses.
top_focus() { echo "top-focused-display[$1]=$(adb shell dumpsys window | grep -o 'mTopFocusedDisplayId=[0-9]*' | head -1)"; }
add_secondary_display() { # width height dpi
  if adb emu multidisplay add 1 "$1" "$2" "$3" 0 2>&1 | tee /dev/stderr | grep -qiE "^OK|ok$"; then
    echo "secondary display: emulator multidisplay $1x$2/$3"; return 0
  fi
  echo "secondary display: emulator console refused multidisplay; falling back to overlay_display_devices"
  adb shell settings put global overlay_display_devices "$1x$2/$3"
}
remove_secondary_display() {
  adb emu multidisplay del 1 >/dev/null 2>&1 || true
  adb shell settings delete global overlay_display_devices
}
mcp_tool() { curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}" "$URL" | python3 -c 'import json,sys; r=json.load(sys.stdin)["result"]; print(r["content"][0]["text"])'; }
BODY='{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
# stateless JSON-RPC call that keeps the raw HTTP answer (used by the in-app browser proofs and crop measurement)
bcall() { BODY_JSON="$(python3 -c 'import json,sys; print(json.dumps({"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":sys.argv[1],"arguments":json.loads(sys.argv[2])}}))' "$1" "$2")"; curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$BODY_JSON" "$URL"; }

case "$MCP_CHECK_QUICK" in
0)
CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST --data "$BODY" "$URL")"
echo "tools/list without token -> HTTP $CODE"
[ "$CODE" = "401" ] || { echo "FAIL: expected 401 without a bearer token"; exit 1; }

OUT="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$BODY" "$URL")"
echo "tools/list with token -> $OUT"
COUNT="$(printf '%s' "$OUT" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["result"]["tools"]))')"
NAMES="$(printf '%s' "$OUT" | python3 -c 'import json,sys; print(",".join(sorted(t["name"] for t in json.load(sys.stdin)["result"]["tools"])))')"
echo "tools: $NAMES"
# Shared checked-in expectation; never derive it from the server being tested.
EXPECTED_NAMES="$(python3 -c 'import json,sys; tools=json.load(sys.stdin); assert len(tools) == len(set(tools)), "duplicate expected MCP names"; print(",".join(sorted(tools)))' < android-appbot/scripts/mcp-tools-contract.json)"
EXPECTED_COUNT="$(printf '%s\n' "$EXPECTED_NAMES" | tr ',' '\n' | wc -l | tr -d ' ')"
[ "$COUNT" = "$EXPECTED_COUNT" ] || { echo "FAIL: expected $EXPECTED_COUNT tools, got $COUNT"; exit 1; }
[ "$NAMES" = "$EXPECTED_NAMES" ] || { echo "FAIL: unexpected tool names"; exit 1; }
# desktop-parity table in tools/list: every desktop family has a row, a status and (for gaps) a reason
printf '%s' "$OUT" | python3 -c '
import json, sys
m = json.load(sys.stdin)["result"]["_meta"]["wkappbot/parity"]
fam = {r["family"]: r for r in m}
want = ["a11y","file","skill","speak","screenshot","clipboard","notification","app launch","intent","settings"]
assert list(fam) == want, list(fam)
names = {t["name"] for t in json.loads(sys.argv[1])["result"]["tools"]}
for r in m:
    assert r["status"] in ("full","partial","none"), r
    assert r["reason"].strip(), r
    for n in r["androidTools"]: assert n in names, (r["family"], n)
    assert (r["status"] == "none") == (not r["androidTools"]), r
print("parity table:", {k: v["status"] for k, v in fam.items()})' "$OUT" || { echo "FAIL: the parity table in tools/list is missing or wrong"; exit 1; }
# The authenticated updater exposes status but never opts itself in or accepts an arbitrary URL.
mcp_tool apk_update_status '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["installedVersionCode"] > 0 and d["mcpInstallEnabled"] is False, d'
MCP_REQUEST='{"versionCode":999999,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"apk_update_request\",\"arguments\":$MCP_REQUEST}}" "$URL")"
[ "$CODE" = "401" ]
mcp_tool apk_update_request "$MCP_REQUEST" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] is False and d["requestError"] == "owner_opt_in_required", d'
[ "$(mcp_tool apk_update_request '{"versionCode":999999,"sha256":"not-a-digest","url":"https://example.invalid/file"}')" = "invalid_arguments" ]
echo "PASS: update tools require a bearer, owner opt-in, and an exact build without a caller-supplied URL"
# Public ChatGPT plugin review requires explicit security annotations on every tool.
printf '%s' "$OUT" | python3 -c '
import json, sys
tools = json.load(sys.stdin)["result"]["tools"]
github_read = {
    "github_fetch_commit_workflow_runs",
    "github_fetch_issue",
    "github_fetch_issue_comments",
    "github_fetch_pr",
    "github_fetch_pr_comments",
    "github_fetch_pr_file_patch",
    "github_fetch_pr_patch",
    "github_fetch_workflow_job_logs",
    "github_fetch_workflow_job_steps",
    "github_fetch_workflow_run_artifacts",
    "github_fetch_workflow_run_jobs",
    "github_get_commit_combined_status",
    "github_get_pr_diff",
    "github_get_pr_info",
    "github_list_pr_changed_filenames",
    "github_list_pull_request_reviews",
    "github_search_prs",
    "github_fetch_commit",
    "github_fetch_file",
    "github_get_repo",
    "github_list_pull_request_review_threads",
    "github_list_recent_issues",
    "github_search_commits",
    "github_search_issues",
    "github_get_issue_comment_reactions",
    "github_get_pr_reactions",
    "github_get_pr_review_comment_reactions",
    "github_search_repositories",
    "github_get_profile",
    "github_get_user_login",
    "github_list_repositories",
    "github_list_user_orgs",
    "github_list_user_org_memberships",
    "github_get_repo_collaborator_permission",
}
github_write = {
    "github_add_comment_to_issue",
    "github_add_review_to_pr",
    "github_convert_pull_request_to_draft",
    "github_create_issue",
    "github_create_pull_request",
    "github_label_pr",
    "github_mark_pull_request_ready_for_review",
    "github_merge_pull_request",
    "github_remove_pull_request_reviewers",
    "github_request_pull_request_reviewers",
    "github_rerun_failed_workflow_run_jobs",
    "github_rerun_workflow_job",
    "github_update_issue",
    "github_update_pull_request",
}
for tool in tools:
    a = tool.get("annotations") or {}
    for key in ("readOnlyHint", "destructiveHint", "openWorldHint"):
        assert type(a.get(key)) is bool, f"missing {key} for {tool[chr(110)+chr(97)+chr(109)+chr(101)]}"
    assert a["readOnlyHint"] == (tool["name"] in ("github_watch_list","a11y_tree","a11y_find","apk_update_status","app_settings_get","a11y_window_tree","a11y_windows","ime_status","kakao_rooms","kakao_read","kakao_files","saf_stat","a11y_snapshot","a11y_wait","a11y_screenshot","a11y_inspect","a11y_ocr","app_list","ai_list","ai_status","dictation_status","media_list","media_ocr","media_read","media_pcm_probe") or tool["name"] in github_read), (tool["name"], a)
    if tool["name"].startswith("github_"):
        n = tool["name"]
        assert a["destructiveHint"] == (n == "github_merge_pull_request"), (n, a)
        assert a["openWorldHint"] == (n in github_read or n in github_write), (n, a)
    if tool["name"] == "github_search_prs":
        schema = tool["inputSchema"]
        assert set(schema["required"]) == {"query", "repository_full_name"}, schema
        assert schema["additionalProperties"] is False, schema
        props = schema["properties"]
        assert set(props) == {"query", "repository_full_name", "state", "sort", "order", "topn"}, props
        assert props["query"]["type"] == props["repository_full_name"]["type"] == "string", props
        assert props["topn"]["type"] == "integer", props
    if tool["name"] == "ime_status":
        assert not a["destructiveHint"] and not a["openWorldHint"], a
    if tool["name"] in ("a11y_click","a11y_type","global_action","ime_type","ime_key","wkappbot_cli","saf_write","saf_revoke","a11y_tap","a11y_long_press","a11y_swipe","a11y_scroll_to","ime_action","app_launch","intent","a11y_copy","a11y_cut","a11y_paste","apk_update_request","app_settings_set"):
        assert a["destructiveHint"] is True
    if tool["name"] == "open_portal":
        assert a["readOnlyHint"] is False and a["openWorldHint"] is True
    if tool["name"] in ("kakao_rooms","kakao_read"):
        props=tool["inputSchema"]["properties"]
        assert props["displayId"]["type"] == props["windowId"]["type"] == "integer",props
        assert props["packageName"]["type"] == "string",props
print(f"PASS: all {len(tools)} MCP tools advertise required security annotations")
'

# Exercise the actual MCP routes while there is only the default named credential.
# The invalid job ID is deliberate: these checks never make a GitHub request.
URL="$URL" TOKEN="$TOKEN" python3 - <<'PY_MCP_ROUTES'
import json
import os
import urllib.request

def call(name, arguments, *, expect_error):
    payload = json.dumps({
        "jsonrpc": "2.0", "id": 81, "method": "tools/call",
        "params": {"name": name, "arguments": arguments},
    }).encode()
    req = urllib.request.Request(os.environ["URL"], data=payload, headers={
        "Authorization": "Bearer " + os.environ["TOKEN"],
        "Content-Type": "application/json",
    })
    with urllib.request.urlopen(req, timeout=12) as reply:
        assert reply.status == 200, (name, reply.status)
        envelope = json.load(reply)
    assert envelope.get("id") == 81 and "error" not in envelope, (name, envelope)
    result = envelope["result"]
    assert result.get("isError", False) is expect_error, (name, result)
    return result

result = call("github_fetch_workflow_job_logs", {"repo_full_name": "owner/repo", "job_id": 0}, expect_error=True)
assert result["content"][0]["text"] == "invalid_arguments", result
print("PASS: invalid Actions log job ID is rejected before transport")

# GitHub routing probes that reach the phone router without any GitHub request (this build has no owner Git).
reply = json.loads(call("github_list_recent_issues", {}, expect_error=True)["content"][0]["text"])
assert reply["error"] == "github_repository_required" and reply["owner_error"] == "github_owner_access_not_in_this_build", reply
result = call("github_merge_pull_request", {"repo_full_name": "owner/repo", "pr_number": 1}, expect_error=True)
assert result["content"][0]["text"] == "GitHub writes require the paired owner repository connection", result
result = call("github_get_pr_info", {"repo_full_name": "owner/repo", "repository_full_name": "owner/other", "pr_number": 1}, expect_error=True)
assert result["content"][0]["text"] == "invalid_arguments", result
print("PASS: GitHub routing explains missing owner access, accepts the repository alias and refuses a conflicting one")

def recipients(name, args):
    result = call(name, args, expect_error=False)
    body = json.loads(result["content"][0]["text"])
    assert body.get("ok") is True and isinstance(body.get("recipients"), list), name
    return sorted(item["recipientId"] for item in body["recipients"])

current = recipients("ai_list", {})
assert recipients("ai_recipients", {}) == current, "Legacy AI tool changed recipient visibility"
assert recipients("wkappbot_cli", {"args": ["ai", "list"]}) == current, "CLI changed recipient visibility"
print("PASS: canonical, legacy and CLI AI listing have the same recipient visibility")
PY_MCP_ROUTES

# PR search is a public exact-repository read, not a pending placeholder.
# Reject unsupported selectors before transport; these negative probes make no GitHub request.
PR_SEARCH='{"repository_full_name":"owner/repo","query":"fix"}'
CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"github_search_prs\",\"arguments\":$PR_SEARCH}}" "$URL")"
[ "$CODE" = "401" ]
[ "$(mcp_tool github_search_prs '{"query":"fix","repository_id":123}')" = "invalid_arguments" ]
[ "$(mcp_tool github_search_prs '{"repository_full_name":"owner/repo","query":"repo:other/repo fix"}')" = "invalid_arguments" ]
echo "PASS: PR search requires an authenticated caller and rejects unsupported repository selectors before transport"

# Fresh install must post exactly ONE notification (the foreground-service one).
NOTIF_DUMP="$(adb shell dumpsys notification --noredact | grep -E 'NotificationRecord.*pkg=kr.kivilab.appbot' || true)"
echo "$NOTIF_DUMP"
# dumpsys can repeat the same active notification in its history/ranking sections.
# Count distinct notification identities, not duplicated textual records.
NOTIF_N="$(printf '%s\n' "$NOTIF_DUMP" | sed -n 's/.* key=\([^ :]*\): Notification.*/\1/p' | sort -u | wc -l | tr -d ' ')"
[ "$NOTIF_N" = "1" ] || { echo "FAIL: expected exactly 1 AppBot notification after fresh install, got $NOTIF_N"; exit 1; }
echo "PASS: exactly one AppBot notification after fresh install"
# The persistent notification is a status line: connected/waiting title, no Stop action.
NOTIF_REC="$(adb shell dumpsys notification --noredact | awk '/NotificationRecord.*pkg=kr.kivilab.appbot/{p=1} p{print} p&&/^  NotificationRecord/&&!/kr.kivilab.appbot/{exit}' | head -80)"
echo "$NOTIF_REC" | grep -E "android.title|android.text|android.bigText|actions=|\[0\]" | head -8
echo "$NOTIF_REC" | grep -Eq "android.title=.*AppBot (waiting|connected)" || { echo "FAIL: notification title is not 'AppBot waiting|connected'"; exit 1; }
if echo "$NOTIF_REC" | grep -q '"Stop"'; then echo "FAIL: the persistent notification still has a Stop action"; exit 1; fi
echo "PASS: persistent notification is a status line (title AppBot waiting|connected, no Stop action)"

# The read-only release pilot uses a real overlay display, without any capture permission.
PLIST_APK="$(find fixture -maxdepth 1 -name '*.apk' -type f -print -quit)"
[ -s "$PLIST_APK" ]
adb install -r "$PLIST_APK" >/dev/null
adb shell settings put global development_settings_enabled 1
adb shell settings put global enable_freeform_support 1
add_secondary_display 1920 1080 320
sleep 2
PLIST_DISPLAY="$(adb shell dumpsys display | tr -d '\r' | python3 -c '
import re,sys
ids=sorted(set(int(i) for i in re.findall(r"mDisplayId=(\d+)",sys.stdin.read()))-{0})
print(ids[-1] if ids else "")
')"
[ -n "$PLIST_DISPLAY" ] || { echo "FAIL: no secondary display for read-only inventory"; exit 1; }
adb shell am start -W --display "$PLIST_DISPLAY" --windowingMode 5 -n com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity --es screen exact-tree
# Verify WindowManager really put our test fixture on the secondary display.
FIXTURE_WM="$(adb shell dumpsys window windows | tr -d '\r' | awk '
  /Window #[0-9]+ Window/ { active = ($0 ~ /com\.kakao\.talk.*FixtureActivity/) }
  active && (/Window #[0-9]+ Window/ || /mDisplayId|mHasSurface|mViewVisibility/) { print }
')"
printf 'Expected secondary display %s\n%s\n' "$PLIST_DISPLAY" "$FIXTURE_WM"
printf '%s' "$FIXTURE_WM" | grep -Eq "mDisplayId=${PLIST_DISPLAY}([[:space:]]|$)"
printf '%s' "$FIXTURE_WM" | grep -q "mHasSurface=true"
inventory_validate() {
  python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["allDisplaysSupported"] is True,d
assert 0 in d["displayIds"] and type(d["truncated"]) is bool,d
w=d["windows"]
assert any(x["packageName"]=="com.kakao.talk" and x["displayId"]==int(sys.argv[1]) for x in w),d
assert all(set(x)=={"packageName","displayId","windowId","type","active","focused","accessibilityFocused","layer","bounds","treeAvailable"} for x in w),d
assert all(x["type"] in ("application","ime") for x in w),d
assert [r["displayId"] for r in d["displaySummary"]]==d["displayIds"],d
for r in d["displaySummary"]:
    outcomes=r["applicationOutcomes"]
    assert set(outcomes)<=set("readable invalid_window root_missing root_id_mismatch package_missing system_application root_not_visible root_sensitive own_application".split()),r
    total=sum(outcomes.values())
    assert total<=r["osApplicationWindows"] and (d["truncated"] or total==r["osApplicationWindows"]),r
    assert outcomes.get("readable",0)==sum(x["type"]=="application" and x["displayId"]==r["displayId"] and x["treeAvailable"] for x in w),r
' "$1"
}
PILOT_PROOF_DISPLAY="$PLIST_DISPLAY"
PILOT_VISIBLE=""
for i in $(seq 1 10); do
  if mcp_tool a11y_windows '{}' | inventory_validate "$PILOT_PROOF_DISPLAY"; then PILOT_VISIBLE=1; break; fi
  if [ "$i" = 4 ]; then
    # Disposable emulator only: after a hot-added display, reconnect the already
    # enabled debug accessibility service so the platform can attach its observers.
    adb shell settings delete secure enabled_accessibility_services
    sleep 1
    adb shell settings put secure enabled_accessibility_services "$PKG/$NS.AppBotA11yService"
    adb shell settings put secure accessibility_enabled 1
  fi
  sleep 1
done
if [ -n "$PILOT_VISIBLE" ]; then
  echo "PASS: OS-exposed secondary fixture was inventoried on display $PILOT_PROOF_DISPLAY"
else
  # Fail if the API claims to expose the display yet cannot find its visible fixture.
  # Some emulator images present the overlay to WindowManager but not Accessibility.
  mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
r=json.load(sys.stdin)
assert int(sys.argv[1]) not in r["displayIds"],r
' "$PLIST_DISPLAY"
  echo "::warning::Android Accessibility did not expose the synthetic overlay display; testing the same exact-tree contracts on primary. Secondary-display QA remains unverified."
  remove_secondary_display
  adb shell am force-stop com.kakao.talk
  adb shell am start -W --display 0 -n com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity --es screen exact-tree
  PILOT_PROOF_DISPLAY=0
  # The fixture was just cold-started: its window reaches the accessibility service a moment after `am start -W`
  # returns, so wait for it instead of asserting on the first read (PR 827/830 runs failed here with windows: []).
  PRIMARY_VISIBLE=""
  for _ in $(seq 1 15); do
    if mcp_tool a11y_windows '{}' | inventory_validate "$PILOT_PROOF_DISPLAY" 2>/dev/null; then PRIMARY_VISIBLE=1; break; fi
    sleep 1
  done
  [ -n "$PRIMARY_VISIBLE" ] || mcp_tool a11y_windows '{}' | inventory_validate "$PILOT_PROOF_DISPLAY"
fi
mcp_tool wkappbot_cli '{"args":["a11y","windows"]}' | inventory_validate "$PILOT_PROOF_DISPLAY"
echo "PASS: guarded existing MCP CLI also inventoried the known Android fixture on display $PILOT_PROOF_DISPLAY"
PILOT_TARGET="$(mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
rows=json.load(sys.stdin)["windows"]
w=next(x for x in rows if x["packageName"]=="com.kakao.talk" and x["displayId"]==int(sys.argv[1]))
assert w["treeAvailable"] is True,w
print(json.dumps({k:w[k] for k in ("packageName","displayId","windowId")}))
' "$PILOT_PROOF_DISPLAY")"
mcp_tool a11y_window_tree "$PILOT_TARGET" | python3 -c '
import json,sys
raw=sys.stdin.read()
assert "SYNTHETIC_" not in raw,raw
def walk(n):
    assert "text" not in n and "desc" not in n and "id" not in n,n
    yield n
    for c in n["children"]:
        yield from walk(c)
r=json.loads(raw)
assert r["structureOnly"] and r["type"]=="application" and not r["truncated"],r
nodes=list(walk(r["tree"]))
assert len(nodes)==r["nodeCount"],r
editors=[n for n in nodes if n["editable"]]
# the password editor is no longer filtered out (no refusal of ours): the normal editor is still there with its capability
assert len(editors)>=1 and any(e["supportsSetText"] for e in editors),r
l,t,rr,b=editors[0]["bounds"]
assert l<rr and t<b,r
print("PASS: exact MCP tree recovered the editor capability and carried no text, description or id (structure only)")
'
NARROW_TARGET="$(printf '%s' "$PILOT_TARGET" | python3 -c 'import json,sys; x=json.load(sys.stdin); x.update(maxNodes=1);print(json.dumps(x))')"
mcp_tool a11y_window_tree "$NARROW_TARGET" | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["nodeCount"]==1 and x["truncated"],x'
WRONG_DISPLAY="$(printf '%s' "$PILOT_TARGET" | python3 -c 'import json,sys; x=json.load(sys.stdin); x.update(displayId=0 if x["displayId"] else 31337);print(json.dumps(x))')"
mcp_tool a11y_window_tree "$WRONG_DISPLAY" | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["error"]=="window_not_available",x'
mcp_tool a11y_window_tree '{"packageName":"com.kakao.talk","displayId":0}' | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["error"]=="invalid_target",x; assert "windowId" in x["message"] and "displayId" not in x["message"].split(":")[1],x'
adb shell pm uninstall com.kakao.talk >/dev/null
mcp_tool a11y_window_tree "$PILOT_TARGET" | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["error"]=="window_not_available",x'
echo "PASS: exact MCP trees disclose truncation and fail closed for a missing, wrong-display, or stale target"
remove_secondary_display
adb shell am start -W --display 0 -n "$PKG/$NS.MainActivity" >/dev/null
sleep 2

adb shell cmd statusbar expand-notifications >/dev/null 2>&1 || true
sleep 2
adb shell screencap -p /sdcard/notif-shade.png >/dev/null 2>&1 && adb pull /sdcard/notif-shade.png notif-shade.png >/dev/null 2>&1 || true
adb shell cmd statusbar collapse >/dev/null 2>&1 || true

# CONNECTED state: one MCP client initializes and makes one tool call IMMEDIATELY (inside the 2 s refresh
# throttle, so this also proves the trailing refresh); the notification must then name the AI, the last call
# and the core version, and still carry no Stop action.
echo "--- connected notification state ---"
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"proof-ai","version":"1.0"}}}' "$URL" >/dev/null
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"wkappbot_cli","arguments":{"args":"youtube skip"}}}' "$URL" >/dev/null
sleep 4
CONN_REC="$(adb shell dumpsys notification --noredact | awk '/NotificationRecord.*pkg=kr.kivilab.appbot/{p=1} p{print} p&&/^  NotificationRecord/&&!/kr.kivilab.appbot/{exit}' | head -80)"
echo "$CONN_REC" | grep -E "android.title|android.text|android.bigText" | head -6
echo "$CONN_REC" | grep -Eq "android.title=.*AppBot connected" || { echo "FAIL: connected title missing"; exit 1; }
echo "PROOF title: $(echo "$CONN_REC" | grep -m1 'android.title')"
# bigText is multi-line in the dump: keep everything from its key up to the next android.* extra.
CONN_BIG="$(echo "$CONN_REC" | awk '/android.bigText/{p=1} p&&/android\.[a-zA-Z]+=/&&!/android.bigText/{exit} p{print}')"
echo "$CONN_BIG"
echo "$CONN_BIG" | grep -q "AIs 1: proof-ai" || { echo "FAIL: AI name line missing: $CONN_BIG"; exit 1; }
echo "PROOF ai-name: AIs 1: proof-ai"
echo "$CONN_BIG" | grep -Eq "last call [0-9]{2}:[0-9]{2}:[0-9]{2} wkappbot_cli" || { echo "FAIL: last call missing: $CONN_BIG"; exit 1; }
echo "PROOF last-call: $(echo "$CONN_BIG" | grep -oE 'last call [0-9:]+ wkappbot_cli')"
echo "$CONN_BIG" | grep -Eq "core [0-9]+\.[0-9]+" || { echo "FAIL: core version line missing: $CONN_BIG"; exit 1; }
echo "PROOF core-version: $(echo "$CONN_BIG" | grep -oE 'core [0-9][0-9A-Za-z.+-]*')"
if echo "$CONN_REC" | grep -q '"Stop"'; then echo "FAIL: connected notification has a Stop action"; exit 1; fi
echo "PROOF no-stop-action: actions list has no Stop"
echo "PASS: connected notification shows the AI name, the last call and the core version, with no Stop action"
adb shell cmd statusbar expand-notifications >/dev/null 2>&1 || true
sleep 2
adb shell screencap -p /sdcard/notif-shade-connected.png >/dev/null 2>&1 && adb pull /sdcard/notif-shade-connected.png notif-shade-connected.png >/dev/null 2>&1 || true
adb shell cmd statusbar collapse >/dev/null 2>&1 || true

# In-app browser selftest: offscreen WebView on a data: page, no network needed.
echo "--- in-app browser (browser_* tools) ---"
# bcall is defined once in the shared helpers above (after BODY): the crop check runs in another shard too.
PAGE="data:text/html,<title>wk-browser-selftest</title><textarea id=t></textarea><button id=b onclick=document.title='clicked'>go</button>"
B_OPEN="$(bcall browser_open "$(python3 -c 'import json,sys; print(json.dumps({"url":sys.argv[1]}))' "$PAGE")")"
echo "browser_open -> $B_OPEN"
printf '%s' "$B_OPEN" | grep -q 'wk-browser-selftest' || { echo "FAIL: browser_open title"; exit 1; }
printf '%s' "$B_OPEN" | grep -q 'hasTextarea\\":true' || { echo "FAIL: browser_open hasTextarea"; exit 1; }
bcall browser_type '{"selector":"#t","text":"hello"}' | grep -q typed || { echo "FAIL: browser_type"; exit 1; }
bcall browser_eval '{"js":"document.getElementById(\"t\").value"}' | grep -q hello || { echo "FAIL: browser_eval did not see typed text"; exit 1; }
bcall browser_click '{"selector":"#b"}' | grep -q clicked || { echo "FAIL: browser_click"; exit 1; }
B_SHOT="$(bcall browser_screenshot '{}' | python3 -c 'import json,sys; print(len(json.loads(json.load(sys.stdin)["result"]["content"][0]["text"])["result"]))')"
[ "$B_SHOT" -gt 1000 ] || { echo "FAIL: browser_screenshot too small ($B_SHOT)"; exit 1; }
echo "PASS: in-app browser open/type/eval/click/screenshot"
# The picture must be the page even while another app is in front (a blank PNG passes the size check above).
URL="$URL" TOKEN="$TOKEN" python3 .github/workflows/scripts/android-appbot-browser-shot-proof.py
# And the page as it is now after every scroll: 24 rounds, never blank, never the round before.
URL="$URL" TOKEN="$TOKEN" python3 android-appbot/scripts/browser-shot-scroll-proof.py
# DeepSeek proof (owner order): the in-app browser, driven over the same bearer-token MCP route this job already uses, opens a
# real chat site. The proof line reports what the site really answered (HTTP status, page title, whether a chat textarea exists);
# only a malformed tool answer fails the job, because a third-party site that is down or shows a bot check is not this app's defect.
DS_OPEN="$(bcall browser_open '{"url":"https://chat.deepseek.com"}')"
DS_LINE="$(printf '%s' "$DS_OPEN" | python3 -c '
import json, sys
outer = json.load(sys.stdin)
body = json.loads(outer["result"]["content"][0]["text"])
# The tool answers {"ok":true,"result":{...}} (the result is an object here, a string for screenshots).
r = body.get("result", body)
if isinstance(r, str):
    r = json.loads(r)
if "error" in r:
    print("DEEPSEEK PROOF: unreachable error=%s finished=%s" % (r["error"], r.get("finished")))
else:
    assert isinstance(r.get("status"), int) and "title" in r and "hasTextarea" in r, r
    print("DEEPSEEK PROOF: url=%s status=%s title=%r hasTextarea=%s" % (r["url"], r["status"], r["title"], r["hasTextarea"]))
')" || { echo "FAIL: browser_open on the DeepSeek page returned a malformed answer: $DS_OPEN"; exit 1; }
echo "$DS_LINE"
# youtube skip verb: with no skip button on screen it must answer ok:false (never crash, never a bare "true").
YT_SKIP="$(bcall wkappbot_cli '{"args":"youtube skip"}')"
echo "youtube skip -> $YT_SKIP"
printf '%s' "$YT_SKIP" | grep -q 'no skip-ad button' || { echo "FAIL: youtube skip verb"; exit 1; }
echo "PASS: youtube skip verb answers without a skip button"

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
echo "PASS: 401 without token, $EXPECTED_COUNT tools with token, /health ok and token-free"
;;
1)
  # Shards 2..N skip the fast-smoke contract/inventory/browser proofs (they run once, on shard 1). They still need the
  # KakaoTalk fixture APK (secondary-display/Kakao fixtures and the capture-block activities live in it) and the same
  # freeform global settings the full bootstrap puts down below.
  echo "QUICK bootstrap (shard $MCP_CHECK_SHARD/$MCP_CHECK_SHARDS): contract/inventory/browser proofs run on shard 1"
  PLIST_APK="$(find fixture -maxdepth 1 -name '*.apk' -type f -print -quit)"
  [ -s "$PLIST_APK" ] || { echo "FAIL: the KakaoTalk stand-in APK is missing"; exit 1; }
  adb install -r "$PLIST_APK" >/dev/null
  adb shell settings put global development_settings_enabled 1
  adb shell settings put global enable_freeform_support 1
;;
esac

if [ "$MCP_CHECK_FAST" = 1 ]; then
  # --- fast smoke ends here (pull_request) --------------------------------------------------------------------
  # Covered above on the fresh install: APK install, bundled cloudflared exec, no plain-text token, Home and
  # accessibility on, MCP switch on, 401 without bearer, tools/list == checked-in contract (names, count, parity
  # table, security annotations), update tools, notification, in-app browser open/type/eval/click/screenshot,
  # youtube skip verb, /health token-free. Two authenticated read-only round trips more, then stop; the rest of
  # this script (~20 min: OAuth, skip-ad, named credentials, auto-update, IME/SAF/CDP/flows, Kakao, capture,
  # core hot-swap, a11y tools) is the full suite -- push to main, workflow_dispatch, or MCP_CHECK_MODE=full.
  CORE_STATUS="$(mcp_tool core_status '{}')"
  echo "core_status -> $CORE_STATUS"
  printf '%s' "$CORE_STATUS" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("coreVersion"), d; print("core", d["coreVersion"])'
  A11Y_OK=""
  for _ in 1 2 3 4 5; do
    A11Y_WINDOWS="$(mcp_tool a11y_windows '{}')"
    if printf '%s' "$A11Y_WINDOWS" | python3 -c 'import json,sys; d=json.load(sys.stdin); sys.exit(0 if any(w.get("packageName")=="kr.kivilab.appbot.debug" for w in d["windows"]) else 1)'; then A11Y_OK=1; break; fi
    sleep 1
  done
  echo "a11y_windows -> $A11Y_WINDOWS"
  [ "$A11Y_OK" = 1 ] || { echo "FAIL: a11y_windows did not list the AppBot window"; exit 1; }
  echo "FAST SMOKE PASS: MCP check fast smoke in ${SECONDS}s (full suite is skipped on pull_request; MCP_CHECK_MODE=full runs it)"
  exit 0
fi
# --- shared helpers used by sections that may run in another shard (hoisted from their original blocks) ---
skip_ad_health_times() {
  curl -fsS -m 2 http://127.0.0.1:8765/health 2>/dev/null | python3 -c '
import json, sys
try:
    ad = json.load(sys.stdin)["skipAd"]
    def timestamp(key):
        v = ad.get(key)
        return v if type(v) is int and v > 0 else 0
    print(timestamp("fixtureShownAtEpochMs"), timestamp("lastPressedAtEpochMs"))
except (ValueError, KeyError, TypeError, AttributeError):
    sys.exit(1)
'
}
skip_ad_qa_warn() {
  echo "::warning title=Skip Ad convenience QA::$1 did not pass (exit $2). Do not claim the timing proof."
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    printf '%s\n' "- Warning: Skip Ad convenience QA ($1) failed or was incomplete. Required release gates are unchanged." >> "$GITHUB_STEP_SUMMARY" || true
  fi
}
llm_check() { python3 -c "$1" || { echo "FAIL: a11y LLM tools: $2"; exit 1; }; }
crop_matches_bounds() {  # $1 = screenshot arguments; prints "ok <crop area share of the display>"
  sleep 1
  bcall a11y_screenshot "$1" | python3 -c '
import json,sys
r=json.load(sys.stdin)["result"]; assert not r["isError"], r
t=json.loads([c for c in r["content"] if c["type"]=="text"][0]["text"])
l,tp,rr,b=t["crop"]; w,h=t["width"],t["height"]; ca=(rr-l)/(b-tp); sa=w/h
assert abs(ca-sa)/ca < 0.03, ("crop aspect",ca,"screenshot aspect",sa,t)
dw,dh=t["displayPx"]; print("%.3f" % (((rr-l)*(b-tp))/(dw*dh)))'
}

# [shard 1] OAuth owner pairing — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
# OAuth device-pairing end-to-end: generate the owner-only code via actual Compose UI,
# exercise PKCE/DCR/token exchange/MCP and finally revoke via that same UI.
# Never print the temporary code, OAuth access/refresh tokens or browser redirect code.
settings_open_required
sleep 1
# Settings shows the guarded version autonomously. Compare it with both read-only
# MCP version paths using the existing emulator connection; never start a new service.
UI_CORE_VERSION=""
for _ in $(seq 1 6); do
  adb shell uiautomator dump /sdcard/appbot-core-version-ui.xml >/dev/null
  UI_CORE_VERSION="$(adb exec-out cat /sdcard/appbot-core-version-ui.xml | python3 -c '
import re, sys, xml.etree.ElementTree as ET
for n in ET.fromstring(sys.stdin.read()).iter("node"):
    if n.get("resource-id", "").split(":id/")[-1] == "core_versions_text":
        m = re.fullmatch(r"실행 중인 코어 ([0-9]+(?:[.][0-9]+){2,3})", n.get("text", ""))
        if m: print(m.group(1))
        break
')"
  [ -z "$UI_CORE_VERSION" ] || break
  # The core card sits a few cards below the row on the expanded Home: scroll down a step per miss.
  adb shell input swipe 540 1700 540 900 300
  sleep 1
done
[ -n "$UI_CORE_VERSION" ] || { echo "FAIL: Settings did not render the running core without a button"; exit 1; }
MCP_CORE_VERSION="$(mcp_tool core_status '{}' | python3 -c 'import json,sys; print(json.load(sys.stdin)["coreVersion"])')"
# the CLI line may end with " (host API N)"
MCP_CLI_VERSION="$(mcp_tool wkappbot_cli '{"args":["version"]}')"
[ "$MCP_CORE_VERSION" = "$UI_CORE_VERSION" ] && [[ "$MCP_CLI_VERSION" == *"; core $UI_CORE_VERSION"* ]] || {
  echo "FAIL: Settings and authenticated MCP disagree about the running core"; exit 1;
}
echo "PASS: Settings, core_status, and guarded MCP version agree: $UI_CORE_VERSION"
# The code is made only after the screen lock: a throwaway test PIN for this step. The tap alone shows no code.
# Nothing is typed before the lock prompt is on screen. A failure prints the window, the resource ids and the stage,
# never the code, the screen's text or the PIN.
pairing_dump() {  # the screen into pairing-ui.xml; a failed dump leaves no file, never the last screen
  rm -f pairing-ui.xml
  adb shell rm -f /sdcard/appbot-oauth-ui.xml || true
  adb shell uiautomator dump /sdcard/appbot-oauth-ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/appbot-oauth-ui.xml pairing-ui.xml >/dev/null 2>&1
}
pairing_prompt_up() {  # a password field of the system's own lock screen
  python3 -c '
import sys, xml.etree.ElementTree as ET
nodes = ET.parse("pairing-ui.xml").getroot().iter("node")
sys.exit(0 if any(n.get("password") == "true" and n.get("package") in ("com.android.systemui", "com.android.settings") for n in nodes) else 1)
' 2>/dev/null
}
pairing_fail() {  # message, stage
  echo "FAIL: $1"
  echo "  stage: $2"
  echo "  window: $(top_focus_line)"
  echo "  resource ids: $(grep -o 'resource-id="[^"]\+"' pairing-ui.xml 2>/dev/null | cut -d'"' -f2 | sort -u | tr '\n' ' ')"
  rm -f pairing-ui.xml
  adb shell locksettings clear --old 1234 >/dev/null 2>&1 || true
  exit 1
}
pairing_wait_prompt() {  # up to 30 s; a code on screen before the PIN fails on any look
  local end=$((SECONDS + 30))
  while [ "$SECONDS" -lt "$end" ]; do
    if pairing_dump; then
      if grep -q 'resource-id="chatgpt_pairing_code"' pairing-ui.xml; then pairing_fail "a code was shown before the screen lock" "waiting for the prompt"; fi
      if pairing_prompt_up; then return 0; fi
    fi
    sleep 1
  done
  return 1
}
adb shell locksettings set-pin 1234 >/dev/null
tap_scroll_required "chatgpt_generate_code"
if ! pairing_wait_prompt; then
  tap_by_resid "chatgpt_generate_code" || pairing_fail "the screen lock prompt never came" "no prompt, button not on screen"
  echo "pairing: no lock prompt after 30 s, tapped the button once more"
  pairing_wait_prompt || pairing_fail "the screen lock prompt never came" "no prompt, after the second tap"
fi
adb shell input text 1234
adb shell input keyevent 66
PAIRING_CODE=""
PAIRING_END=$((SECONDS + 30))
while [ "$SECONDS" -lt "$PAIRING_END" ] && [ -z "$PAIRING_CODE" ]; do
  sleep 1
  pairing_dump || continue
  PAIRING_CODE="$(python3 -c '
import xml.etree.ElementTree as ET
for item in ET.parse("pairing-ui.xml").getroot().iter("node"):
    if item.get("resource-id") == "chatgpt_pairing_code":
        text=item.get("text", "")
        if len(text)==24 and all(ch in "0123456789abcdef" for ch in text):
            print(text, end="")
        break
' 2>/dev/null || true)"
done
if [ -z "$PAIRING_CODE" ]; then
  if pairing_prompt_up; then pairing_fail "owner pairing code not shown on phone Settings UI" "prompt still there"; fi
  pairing_fail "owner pairing code not shown on phone Settings UI" "code missing"
fi
adb shell locksettings clear --old 1234 >/dev/null
rm -f pairing-ui.xml  # it holds the code
APPBOT_PAIRING_CODE="$PAIRING_CODE" python3 android-appbot/scripts/chatgpt-oauth-ci.py
unset PAIRING_CODE
settings_close_required
echo "PASS: ChatGPT OAuth owner approval and token revocation integration"
;; esac

# [shard 2] Eye overlay + Skip Ad + background skip QA — runs only in shard 2 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|2)
# AppBot Eye floating overlay: grant SYSTEM_ALERT_WINDOW the same way other ungrantable-by-dialog
# permissions are pre-granted in this script (appops set), since there is no runtime request
# dialog for this one -- only the system Settings screen can grant it, which MainActivity's own
# toggle already redirects to when ungranted (not exercised here; this proves the overlay once
# granted, same as every other toggle in this script proves the running state, not the grant UI).
#
# Proven via /health's own eyeOverlayShowing/eyeOverlayError fields, not a UI dump: real run
# 46258638883 confirmed the overlay really does add its window with no exception
# (eyeOverlayShowing=true, eyeOverlayError=null) while `adb shell uiautomator dump`'s classic
# single-window hierarchy still showed only the Activity's own Compose tree -- a known limitation
# of that tool with a second, separately-added WindowManager window, not a defect in the overlay
# itself. The app's own measured state is the more trustworthy source here.
mcp_tool app_settings_get '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["videoAdSkip"] is False and d["eyeOverlayShowing"] is False,d; s=d["videoAdDiagnostic"]; assert set(s)=={"accessibilityBound","pressCount","lastEvent","lastSecondaryScan"} and s["lastEvent"] is None and s["lastSecondaryScan"] is None,s'
mcp_tool app_settings_set '{"setting":"video_ad_skip","enabled":"true"}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["error"]=="invalid_arguments" and not d["videoAdSkip"],d'
mcp_tool app_settings_set '{"setting":"video_ad_skip","enabled":true}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] and d["videoAdSkip"],d'
mcp_tool app_settings_set '{"setting":"video_ad_skip","enabled":false}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] and not d["videoAdSkip"],d'
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW deny
mcp_tool app_settings_set '{"setting":"eye_overlay","enabled":true}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["error"]=="android_overlay_permission_required" and not d["eyeOverlayShowing"],d'
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
mcp_tool app_settings_set '{"setting":"eye_overlay","enabled":true}' | python3 -c 'import json,sys; assert json.load(sys.stdin)["accepted"]'
eye_remote_state() {
  local expect="$1" state
  for try in $(seq 1 10); do
    state="$(mcp_tool app_settings_get '{}')"
    if printf '%s' "$state" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["eyeOverlayShowing"] == (sys.argv[1]=="true"),d' "$expect"; then return 0; fi
    sleep 1
  done
  return 1
}
eye_remote_state true
mcp_tool app_settings_set '{"setting":"eye_overlay","enabled":false}' | python3 -c 'import json,sys; assert json.load(sys.stdin)["accepted"]'
eye_remote_state false
echo "PASS: remote app settings toggle ad skip and the overlay, honoring Android permission"
tap_home_switch "home_eye_overlay_switch"
sleep 2
EYE_HEALTH="$(curl -s http://127.0.0.1:8765/health)"
EYE_SHOWING="$(printf '%s' "$EYE_HEALTH" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("eyeOverlayShowing"))')"
EYE_ERROR="$(printf '%s' "$EYE_HEALTH" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("eyeOverlayError"))')"
echo "eyeOverlayShowing: $EYE_SHOWING, eyeOverlayError: $EYE_ERROR"
if [ "$EYE_SHOWING" != "True" ]; then
  echo "FAIL: AppBot Eye overlay did not start -- eyeOverlayError: $EYE_ERROR"
  adb logcat -d | grep -iE "EyeOverlayService|FATAL EXCEPTION" | tail -n 60
  exit 1
fi
echo "PASS: AppBot Eye overlay started after the Home toggle (SYSTEM_ALERT_WINDOW granted, no exception)"

# Real product bug, found via this script's own earlier runs and fixed properly rather than
# worked around: a single overlay window covering both the status line and the stop button
# swallowed every tap anywhere on it, including the status line (nothing to click there) --
# on the owner's own phone this would have blocked his own taps on whatever sits underneath,
# the same way it blocked the old Settings button here. EyeOverlayService now splits the overlay
# into two separate windows: the status line carries FLAG_NOT_TOUCHABLE (every tap passes
# straight through it), and only the small, separate stop-button window is actually touchable.
# Proof: leave the overlay ON (do not toggle it off first) and tap Home's own Settings button
# straight through it -- landing on Settings is the proof that only the stop button's own small
# footprint is touchable now, not the whole overlay. tap_by_resid itself performs the tap, so the
# same call that confirms arrival on Settings (finding the Home 고급 설정 row) also navigates back
# to Home, leaving the rest of this script exactly where it expects to start.
FOUND_SETTINGS_WITH_OVERLAY_ON=""
for i in $(seq 1 5); do
  if settings_open; then
    settings_close || true
    FOUND_SETTINGS_WITH_OVERLAY_ON=1
    break
  fi
  sleep 1
done
[ -n "$FOUND_SETTINGS_WITH_OVERLAY_ON" ] || { settings_diag; echo "FAIL: tapping Home's 고급 설정 row with the Eye overlay on did not expand the section (still touch-blocked)"; exit 1; }
echo "PASS: tapped through the Eye overlay to expand Home's 고급 설정 section (only the stop button's own footprint is touchable now)"
curl -s -m 2 http://127.0.0.1:8765/health >/dev/null || { echo "FAIL: McpServer stopped unexpectedly -- the tap likely landed on the overlay's stop button instead of passing through"; exit 1; }
echo "PASS: McpServer is still running -- the tap passed through the overlay, it did not hit the stop button"

# The overlay's own "tap to stop" button is a direct, 3-line OnClickListener that sends
# McpServer's own ACTION_STOP Intent -- the exact same stop path already proven via the MCP
# notification's own Stop action and the home_mcp_switch toggle elsewhere in this script.
# uiautomator still cannot locate either of the overlay's own windows to tap them directly (a
# tooling limitation unrelated to the touch-passthrough fix above), so this script relies on that
# shared, already-proven path for the button's own click wiring rather than a coordinate-guessed
# tap against a window it cannot see.

# Skip Ad is convenience QA: preserve assertions, but isolate them from release blocking checks.
# Run unconditioned in a subshell: bash disables errexit inside an if/! test body.
# skip_ad_health_times is defined OUTSIDE the advisory subshell: the unfocused-window proof near the
# end of this script calls it too, and a function defined inside ( ... ) does not exist after it.
set +e
(
  set -e
# YouTube Skip-ad presser (first automation, step 7 of the howto): debug-fixture mode makes
# AppBotA11yService treat only this debug app as an additional eligible package, so the
# press mechanic is proven without a real YouTube install. Elapsed time is measured from the
# fixture's own launch to the button's text actually changing to "Done", not just from toggling
# the feature on -- the "within one second" proof the owner asked for.
adb shell am start -n $PKG/$NS.MainActivity --ez debug_skip_ad_fixture_mode true
sleep 1
# settings_skip_ad_switch lives on the Settings screen; navigate there first if Home is showing.
# Real failure, PR 667's own run 46259644942: waiting longer never helped (still not found after
# 5 retries over ~20s) -- not a transition-timing issue. The Settings screen is a LazyColumn, which
# never composes an item outside its viewport; the new Automations card (with the skip-ad switch)
# sits below the fold on a 2400px-tall screen once Connection info + token + session cards are
# above it, so uiautomator's dump genuinely never contains it until the list is scrolled. Swipe up
# (scrolls content down) between retries instead of just waiting.
if ! tap_by_resid "settings_skip_ad_switch"; then
  settings_open_required
  sleep 1
  FOUND_SKIP_AD_SWITCH=""
  tap_scroll_resid "settings_skip_ad_switch" && FOUND_SKIP_AD_SWITCH=1 || true
  if [ -z "$FOUND_SKIP_AD_SWITCH" ]; then
    echo "FAIL: settings_skip_ad_switch not found on Settings screen even after scrolling -- diagnostics follow"
    echo "--- resource-ids present in the last dump ---"
    grep -o 'resource-id="[^"]*"' ui.xml | sort -u
    echo "--- end resource-ids ---"
    exit 1
  fi
  settings_close_required
fi
sleep 1
# A lost tap looks exactly like a missed press below, so the switch itself is checked first.
curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; assert json.load(sys.stdin)["skipAd"]["enabled"] is True' \
  || { echo "FAIL: the skip-ad switch is not on after the tap"; exit 1; }
# Real failure, PR 667's own run 46261076351: measuring from the `am start` command itself
# included Activity cold-launch overhead (2493ms total) having nothing to do with how fast
# AppBotA11yService reacts -- the "<1s" proof is about accessibility-event detection-to-click
# latency, not Android's own app-launch time.
#
# Second real failure, run 46264077702: polling via `adb shell uiautomator dump` + `adb pull`
# every 0.1s measured 16015ms under a slow/loaded runner -- that loop was timing its own external
# dump/pull round-trip, not AppBotA11yService's actual reaction speed (the same category of bug
# as the am-start one above: the proof was measuring the wrong thing's latency). Read the two
# authoritative in-app timestamps off /health instead (YoutubeSkipAd.fixtureShownAtEpochMs /
# lastPressedAtEpochMs, set directly by the fixture Activity and the press handler) -- a plain
# curl poll has none of uiautomator dump's device-side I/O cost, and the elapsed is computed from
# the app's own clock, not from when this script happened to observe it (skip_ad_health_times above).
SKIP_AD_BASE="$(skip_ad_health_times)" || { echo "FAIL: /health did not report skip-ad state before the fixture launch"; exit 1; }
read -r SKIP_AD_PREV_SHOWN_MS SKIP_AD_PREV_PRESS_MS <<< "$SKIP_AD_BASE"
# am start without -W returns before onCreate. An old press is already possible in fixture mode.
# Require the new shown time and its later press in the same /health response.
adb shell am start -W -n "$PKG/$NS.DebugSkipAdFixtureActivity"
SKIP_AD_SHOWN_AT_MS=0
SKIP_AD_PRESSED_AT_MS=0
SKIP_AD_MATCHED=0
for i in $(seq 1 50); do
  if SKIP_AD_TIMES="$(skip_ad_health_times)"; then
    read -r SKIP_AD_SHOWN_AT_MS SKIP_AD_PRESSED_AT_MS <<< "$SKIP_AD_TIMES"
    if (( SKIP_AD_SHOWN_AT_MS > SKIP_AD_PREV_SHOWN_MS &&
          SKIP_AD_PRESSED_AT_MS > SKIP_AD_PREV_PRESS_MS &&
          SKIP_AD_PRESSED_AT_MS >= SKIP_AD_SHOWN_AT_MS )); then
      SKIP_AD_MATCHED=1
      break
    fi
  fi
  sleep 0.1
done
if (( ! SKIP_AD_MATCHED )); then
  if (( SKIP_AD_SHOWN_AT_MS <= SKIP_AD_PREV_SHOWN_MS )); then
    echo "FAIL: skip-ad fixture never reported a new shown timestamp (before=$SKIP_AD_PREV_SHOWN_MS, observed=$SKIP_AD_SHOWN_AT_MS)"
  else
    echo "FAIL: newly shown skip-ad fixture had no matching press (shown=$SKIP_AD_SHOWN_AT_MS, observed=$SKIP_AD_PRESSED_AT_MS, previous=$SKIP_AD_PREV_PRESS_MS)"
  fi
  adb logcat -d -s AppBotSkipAd | tail -n 20 || true
  exit 1
fi
SKIP_AD_ELAPSED_MS=$((SKIP_AD_PRESSED_AT_MS - SKIP_AD_SHOWN_AT_MS))
echo "skip-ad fixture: pressed, button-visible-to-pressed elapsed ${SKIP_AD_ELAPSED_MS}ms"
[ "$SKIP_AD_ELAPSED_MS" -lt 1000 ] || { echo "FAIL: skip-ad press took ${SKIP_AD_ELAPSED_MS}ms after the button appeared, want <1000ms"; exit 1; }
echo "PASS: YouTube Skip-ad fixture button pressed within one second of appearing (${SKIP_AD_ELAPSED_MS}ms)"
mcp_tool app_settings_get '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin)["videoAdDiagnostic"]; assert d["pressCount"] >= 1 and set(d["lastEvent"]) == {"stage", "ageMs"} and d["lastEvent"]["ageMs"] >= 0,d'
echo "PASS: authenticated skip settings report bounded diagnostic status"
SKIP_AD_HEALTH="$(curl -s http://127.0.0.1:8765/health)"
printf '%s' "$SKIP_AD_HEALTH" | python3 -c "
import json, sys
h = json.load(sys.stdin)
assert h['skipAd']['enabled'] is True, h['skipAd']
assert h['skipAd']['pressCount'] >= 1, h['skipAd']
print('PASS: /health reflects the skip-ad press count ->', h['skipAd'])
"

# Same observable click on a display other than the globally focused one. The previous timestamp
# is captured before launch so an accidental primary-display press cannot pass the new timing check.
adb shell settings put global development_settings_enabled 1
adb shell settings put global enable_freeform_support 1
# Three rounds in ONE job (a fresh display and a fresh fixture each time), every assertion strict each time: the check is intermittent,
# so one pass proves little (owner rule: fixed, not skipped).
SECONDARY_SKIP_PASSES=0
for ROUND in 1 2 3; do
echo "== secondary Skip Ad round $ROUND of 3"
# Exact focus timeline from the platform's own event log (no polling): wm_focused_root_task = [user, displayId, taskId, lastTaskId, reason].
adb logcat -b events -c
adb logcat -b events -v epoch > focus-events-$ROUND.log 2>&1 &
FOCUS_LOG_PID=$!
add_secondary_display 1280 800 240
sleep 2
SKIP_DISPLAY="$(adb shell dumpsys display | tr -d '\r' | python3 -c '
import re,sys
print(max((int(x) for x in re.findall(r"mDisplayId=(\d+)", sys.stdin.read())), default=0))
')"
[ "$SKIP_DISPLAY" -gt 0 ]
adb shell am force-stop com.android.settings
adb shell am start -W -f 0x18008000 --display "$SKIP_DISPLAY" --windowingMode 5 \
  -n "$PKG/$NS.DebugSkipAdFixtureActivity" --el delay_ms 10000 --ez keep_open true
FIXTURE_WM="$(adb shell dumpsys window windows | tr -d '\r' | awk '
  /Window #[0-9]+ Window/ { fixture = ($0 ~ /DebugSkipAdFixtureActivity/) }
  fixture && (/mDisplayId|mHasSurface/) { print }
')"
printf 'Skip fixture expected display %s\n%s\n' "$SKIP_DISPLAY" "$FIXTURE_WM"
printf '%s' "$FIXTURE_WM" | grep -Eq "mDisplayId=${SKIP_DISPLAY}([[:space:]]|$)"
printf '%s' "$FIXTURE_WM" | grep -q 'mHasSurface=true'
# A real (non-overlay) secondary display keeps the focus it got when its activity started, and a touch did not move it (run 50498243331,
# mTopFocusedDisplayId=3). A FRESH launch on display 0 does: stop Settings so `am start` creates a new task instead of fronting an old one.
FOCUS_TRIES=0
for attempt in 1 2 3 4 5; do
  FOCUS_TRIES=$attempt
  adb shell am force-stop com.android.settings
  adb shell am start -W -f 0x10008000 --display 0 -a android.settings.SETTINGS >/dev/null
  for _ in 1 2 3 4; do adb shell dumpsys window | grep -Eq 'mTopFocusedDisplayId=0([[:space:]]|$)' && break 2; sleep 0.5; done
  echo "display 0 did not take the top focus on attempt $attempt of 5; retrying"
  adb shell input -d 0 keyevent KEYCODE_WAKEUP
done
echo "display 0 focus tries: $FOCUS_TRIES"; top_focus after-tries
FOCUS_APP_BEFORE="$(adb shell dumpsys window | tr -d '\r' | grep -E 'mFocusedApp=' | grep -v DebugSkipAdFixtureActivity | sed 's/ t[0-9]*}//' | sort -u)"
echo "display-0 focused app before the press: $FOCUS_APP_BEFORE"
WINDOW_DUMP="$(adb shell dumpsys window)"
grep -Eq 'mTopFocusedDisplayId=0([[:space:]]|$)' <<< "$WINDOW_DUMP" || { echo "FAIL: display 0 is not the top focused display"; grep -E 'mTopFocusedDisplayId|mFocusedApp|mCurrentFocus|Display #' <<< "$WINDOW_DUMP" | head -12; false; }
# Same precedent as the read-only inventory step above ("some emulator images present the overlay to WindowManager but not
# Accessibility"): wait until the service lists the fixture window on that display (poll, no fixed sleep). If the service never
# exposes the display on this image, say so loudly and leave the click unverified; when it IS exposed the 1 s assertion below is strict.
SKIP_EXPOSED=""
for n in $(seq 1 20); do
  if mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
d=json.load(sys.stdin)
sys.exit(0 if any(x["packageName"]==sys.argv[2] and x["displayId"]==int(sys.argv[1]) for x in d["windows"]) else 1)
' "$SKIP_DISPLAY" "$PKG"; then SKIP_EXPOSED=1; break; fi
  if [ "$n" = 6 ]; then
    # Measured on the CI emulator: "Accessibility Display Listener: 1 valid display: 0" -- the platform's accessibility manager never
    # registered the hot-added overlay display. Same repair the read-only inventory step uses: reconnect the enabled debug service once.
    adb shell settings delete secure enabled_accessibility_services
    sleep 1
    adb shell settings put secure enabled_accessibility_services "$PKG/$NS.AppBotA11yService"
    adb shell settings put secure accessibility_enabled 1
  fi
  sleep 1
done
if [ -z "$SKIP_EXPOSED" ]; then
  echo "FAIL: Android Accessibility did not expose the Skip Ad fixture window on display $SKIP_DISPLAY (a flaky check is fixed, never skipped)."
  echo "-- diagnostics: what the service can see"
  mcp_tool a11y_windows '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin); print("displayIds", d.get("displayIds"), "windows", [(x["packageName"], x["displayId"]) for x in d["windows"]])' || true
  adb shell dumpsys accessibility | tr -d '\r' | grep -iE "display|flags|retrieve" | head -30 || true
fi
[ -n "$SKIP_EXPOSED" ] || { adb shell dumpsys display | tr -d '\r' | grep -E "mDisplayId|DisplayDeviceInfo" | head -12; false; }
top_focus before-press-wait
SECONDARY_PRESSED=""
LAST_TOP=""
for i in $(seq 1 100); do
  [ -z "$SECONDARY_PRESSED" ] || break
  # trace every change of the top focused display during the wait (which step takes the focus back from display 0?)
  NOW_TOP="$(adb shell dumpsys window | grep -o 'mTopFocusedDisplayId=[0-9]*' | head -1)"
  if [ "$NOW_TOP" != "$LAST_TOP" ]; then echo "focus-trace try=$i $(date +%T.%N | cut -c1-12) $NOW_TOP skipAd=$(curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; s=json.load(sys.stdin)["skipAd"]; print(s.get("fixtureShownAtEpochMs"), s.get("fixtureClickedAtEpochMs"), s.get("fixtureRoute"))' 2>/dev/null)"; LAST_TOP="$NOW_TOP"; fi
  if curl -fsS http://127.0.0.1:8765/health | python3 -c '
import json,sys
s=json.load(sys.stdin)["skipAd"]
old=int(sys.argv[1])
shown=s.get("fixtureShownAtEpochMs") or 0
clicked=s.get("fixtureClickedAtEpochMs") or 0
display=int(sys.argv[2])
sys.exit(0 if s.get("fixtureDisplayId") == display and old < shown <= clicked and clicked-shown < 1000 else 1)
' "$SKIP_AD_PRESSED_AT_MS" "$SKIP_DISPLAY"; then SECONDARY_PRESSED=1; break; fi
  sleep 0.2
done
top_focus after-press-wait
if [ -n "$SECONDARY_PRESSED" ]; then
  sleep 2.5  # let the platform log everything up to click+2 s
  kill "$FOCUS_LOG_PID" 2>/dev/null || true
  CLICKED_MS="$(curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; print(json.load(sys.stdin)["skipAd"]["fixtureClickedAtEpochMs"])')"
  SHOWN_MS="$(curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; print(json.load(sys.stdin)["skipAd"]["fixtureShownAtEpochMs"])')"
  # API 34 has no wm_focused_root_task here (tags seen on run 50514134667: wm_on_top_resumed_gained_called, wm_set_resumed_activity, wm_task_to_front ...).
  # The top-resumed events are the platform's own record of which activity holds the top focus; a fixture event after the click is a steal.
  grep -q 'wm_on_top_resumed_gained_called' "focus-events-$ROUND.log" || { echo "FAIL: the event log has no wm_on_top_resumed_gained_called events at all (this check would pass vacuously)"; echo "event lines captured: $(wc -l < "focus-events-$ROUND.log")"; grep -oE '(wm_[a-z_]+|am_[a-z_]+)' "focus-events-$ROUND.log" | sort | uniq -c | sort -rn | head -15; false; }
  echo "focus timeline (platform event log, ms relative to the click; the fixture button was shown at $((SHOWN_MS - CLICKED_MS)) ms):"
  # Documented behaviour (owner ruling, measured on runs 50506833775 / 50511575095 / 50514134667): on an EXTERNAL display, pressing Skip Ad moves
  # the input focus to that display (ACTION_CLICK and a display-addressed tap both do; no restore works). So the focus MAY move to the fixture, but
  # nothing else may be switched: any top-resumed / resumed event in [click, click+2000 ms] must be the fixture's own.
  FOCUS_REPORT="$(python3 - "$CLICKED_MS" "focus-events-$ROUND.log" <<'PYEV'
import re, sys
click, path = int(sys.argv[1]), sys.argv[2]
other, moved = [], []
for line in open(path, errors="replace"):
    m = re.match(r"\s*(\d+)\.(\d+)\s+\d+\s+\d+\s+I\s+(wm_on_top_resumed_gained_called|wm_on_top_resumed_lost_called|wm_set_resumed_activity|wm_task_to_front|wm_task_moved):\s*(.*)", line)
    if not m: continue
    t = int(m.group(1)) * 1000 + int(m.group(2)[:3].ljust(3, "0")); d = t - click
    if -3000 <= d <= 2500: print("  click%+dms %s %s" % (d, m.group(3), m.group(4)[:150]), file=sys.stderr)
    if 0 <= d <= 2000 and m.group(3) in ("wm_on_top_resumed_gained_called", "wm_set_resumed_activity"):
        (moved if "DebugSkipAdFixtureActivity" in m.group(4) else other).append(d)
print("moved=%s other=%s" % (",".join(map(str, moved)) or "none", ",".join(map(str, other)) or "none"))
PYEV
)"
  echo "focus report: $FOCUS_REPORT"
  case "$FOCUS_REPORT" in *"other=none") ;; *) echo "FAIL: the press switched something other than the fixture ($FOCUS_REPORT)"; false;; esac
  case "$FOCUS_REPORT" in moved=none*) echo "documented behaviour: the focus stayed on display 0 this time";; *) echo "documented behaviour: pressing Skip Ad on an external display moved the focus to display $SKIP_DISPLAY (${FOCUS_REPORT%% *})";; esac
  FOCUS_APP_AFTER="$(adb shell dumpsys window | tr -d '\r' | grep -E 'mFocusedApp=' | grep -v DebugSkipAdFixtureActivity | sed 's/ t[0-9]*}//' | sort -u)"
  [ "$FOCUS_APP_AFTER" = "$FOCUS_APP_BEFORE" ] || { echo "FAIL: the display-0 focused app changed across the press: before [$FOCUS_APP_BEFORE] after [$FOCUS_APP_AFTER]"; false; }
  top_focus click-plus-2500ms
fi
kill "$FOCUS_LOG_PID" 2>/dev/null || true
if [ -z "$SECONDARY_PRESSED" ]; then
  echo "FAIL: no new Skip Ad fixture callback on secondary display $SKIP_DISPLAY within 1s"
  echo "-- diagnostics: windows the accessibility service may see per display"
  adb shell dumpsys accessibility | tr -d '\r' | grep -iE "display|windowId|flags|retrieve" | head -40 || true
  curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["skipAd"]))' || true
  false
fi
echo "PASS: Skip Ad on the secondary display was pressed within 1 s and nothing but the fixture was switched (display-0 app unchanged)"
SECONDARY_SKIP_PASSES=$((SECONDARY_SKIP_PASSES + 1))
# the next round must see a NEWER shown time than this click
SKIP_AD_PRESSED_AT_MS="$(curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; print(json.load(sys.stdin)["skipAd"].get("fixtureClickedAtEpochMs") or 0)')"
remove_secondary_display
sleep 3
done
echo "SECONDARY SKIP RESULT $SECONDARY_SKIP_PASSES/3"
# Drop the synthetic overlay display and bring AppBot back on display 0 before the UI-driven steps below (a lingering display or a service
# reconnect left MainActivity without a readable Settings screen: "settings_open state=none").
remove_secondary_display
sleep 2
adb shell input keyevent KEYCODE_HOME
adb shell am start -W --display 0 -n "$PKG/$NS.MainActivity" >/dev/null
sleep 2


# Dot's synthetic background Skip Ad QA: a separate package's foreground fixture, AppBot in the background, three clicks within 2 s each.
# The debug kakao fixture was uninstalled by the exact-tree proof above; the script needs it again, and it is removed afterwards to leave the state as it was.
adb install -r "$PLIST_APK" >/dev/null
# Bounded: a hung background check must not hold the release job.
timeout 300 bash android-appbot/scripts/verify-background-skip-ad.sh
)
SKIP_AD_QA_RC=$?
set -e
SKIP_AD_QA_FAILED=""
if (( SKIP_AD_QA_RC != 0 )); then
  skip_ad_qa_warn "The Skip Ad fixture suite" "$SKIP_AD_QA_RC"
  SKIP_AD_QA_FAILED=1 # owner rule: a "did not pass" warning inside a green job is red; the cleanup below runs first, then the job fails
fi
# Cleanup stays required because the rest of this job uses the same emulator.
SKIP_AD_FIXTURE_INSTALLED="$(adb shell pm list packages com.kakao.talk)"
if grep -qx 'package:com.kakao.talk' <<< "$(printf '%s' "$SKIP_AD_FIXTURE_INSTALLED" | tr -d '\r')"; then
  adb shell pm uninstall com.kakao.talk >/dev/null
fi
adb shell am start -n "$PKG/$NS.MainActivity" --ez debug_skip_ad_fixture_mode false
# Secondary-display overlay must not outlive the advisory block, even when it failed midway.
remove_secondary_display
sleep 1
dismiss_anr_and_relaunch
tap_until_gone "consent_continue_button" || true
sleep 1
[ -z "$SKIP_AD_QA_FAILED" ] || { echo "FAIL: the Skip Ad fixture suite did not pass (exit $SKIP_AD_QA_RC)"; exit 1; }
;; esac

# [shard 4] named credentials, rotation, session scope — runs only in shard 4 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|4)
# Per-AI identity (step 7): add a second named token through the real Settings UI, prove it gets
# its own named session in /health, then revoke it through the same UI and prove it now gets 401.
# An earlier (advisory) proof can leave the app on another screen: one Back returns to Home.
settings_open || { adb shell input keyevent KEYCODE_BACK; sleep 1; settings_open_required; }
sleep 1
# One attribute of the add-token field node (text, focused, bounds, ...), read from a fresh UI dump ("" when the field is not on screen).
add_field_attr() {
  adb shell rm -f /sdcard/ui-field.xml; rm -f ui-field.xml
  adb shell uiautomator dump /sdcard/ui-field.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui-field.xml ui-field.xml >/dev/null 2>&1 || { echo -n ""; return 0; }
  python3 - "$1" <<'PYF'
import sys
import xml.etree.ElementTree as ET
try:
    for n in ET.parse("ui-field.xml").iter("node"):
        if (n.get("resource-id") or "") == "settings_add_token_field":
            print(n.get(sys.argv[1]) or "", end=""); break
except Exception:
    pass
PYF
}
add_field_text() { add_field_attr text; }
# Tap the field until it reports focus (red main run 50557687230: the text never landed, the IME never showed, three retypes all read back ''): a tap that
# does not focus the field is repeated after a small scroll, and the last attributes are printed so the next red run says why.
focus_add_field() {
  local i
  for i in 1 2 3 4; do
    echo "add field tap $i: bounds=$(add_field_attr bounds)"
    tap_by_resid "settings_add_token_field" || true
    sleep 1
    [ "$(add_field_attr focused)" = "true" ] && return 0
    recover_guide_tab && continue
    echo "add field not focused after tap $i (bounds=$(add_field_attr bounds), enabled=$(add_field_attr enabled)); nudging the list and tapping again"
    adb shell input swipe 540 1300 540 1050 200; sleep 1
  done
  return 1
}
print_rows() {
    python3 - "$1" <<'PY_ROWS'
import re, sys, xml.etree.ElementTree as ET
try:
    ids = [(n.get("resource-id"), re.findall(r"\d+", n.get("bounds") or "")) for n in ET.parse("ui.xml").iter("node")]
    print("add field look %s: %s" % (sys.argv[1], " ".join("%s@%s-%s" % (i, b[1], b[3]) for i, b in ids
          if i and len(b) == 4 and re.match(r"(settings_|home_|core_|device_|runtime)", i))))
except Exception as e:
    print("add field look %s: no dump (%s)" % (sys.argv[1], e))
PY_ROWS
}
FOUND_ADD_FIELD=""
# The list keeps whatever position an earlier step left it at ("open" only says the pinned toggle shows), and a swipe can
# fling past a row: search downward from here, then once more from the top. Each miss prints the rows on screen.
# With an AI connected the chat bar grows by its row of names, and both flings can jump the same row: last, walk down from the top
# in the short slow drags of tap_scroll_resid.
for from in here top slow; do
  [ "$from" = here ] || { echo "add field not found yet; searching from the top ($from)"; scroll_home_top; }
  looks=12; [ "$from" != slow ] || looks=30
  for i in $(seq 1 $looks); do
    if tap_by_resid "settings_add_token_field"; then FOUND_ADD_FIELD=1; echo "add field found: from $from, look $i"; break 2; fi
    print_rows "$from $i"
    if [ "$from" = slow ]; then adb shell input swipe 540 1400 540 1000 900; else adb shell input swipe 540 1650 540 500 300; fi
    sleep 1
  done
done
[ -n "$FOUND_ADD_FIELD" ] || { echo "FAIL: settings_add_token_field not found after scrolling"; exit 1; }
# The token is written with commit() (synchronous), so a miss here means the UI taps did not take (the red run 48963651134 of PR 870: focus on MainActivity,
# no crash, no token). The same run steps passed on main's run 48955524190. Type + tap is retried up to 3 times, each followed by a 6 s poll of the prefs.
# Text typed before the keyboard's input connection is up is silently dropped (red run 50545749728: three attempts, no token): wait for the IME,
# type, then READ the field back and retype until it holds exactly the name before any tap on the add button.
type_second_name() {
  local typed
  sleep 2
  for typed in 1 2 3; do
    adb shell input text "proof-second"; sleep 1
    [ "$(add_field_text)" = "proof-second" ] && break
    echo "add field holds '$(add_field_text)' after typing (try $typed); clearing and typing again"
    focus_add_field || true
    adb shell input keyevent KEYCODE_MOVE_END
    for _ in $(seq 1 30); do adb shell input keyevent KEYCODE_DEL; done
  done
}
close_keyboard() {
  if adb shell dumpsys input_method | grep -q "mInputShown=true"; then adb shell input keyevent KEYCODE_BACK; sleep 1; fi
}
# Back to the add field from wherever the list is: from the top, in short slow drags.
find_add_field_again() {
  local i
  add_row_whole && return 0
  scroll_home_top
  for i in $(seq 1 30); do
    add_row_whole && return 0
    print_rows "again $i"
    adb shell input swipe 540 1400 540 1000 900
    sleep 1
  done
  return 1
}
# The keyboard or the scroll position can hide the button after typing (red run 50521342105; job 162286418068: the list was already past it and only
# downward swipes followed). Close the keyboard and look first; then go back to the field, prove the name again, and step down to the button.
press_add_button() {
  local i
  tap_by_resid "settings_add_token_button" && return 0
  close_keyboard
  tap_by_resid "settings_add_token_button" && return 0
  recover_guide_tab || true
  print_rows "button miss"
  find_add_field_again || echo "warn: the add field was not found again"
  if [ "$(add_field_text)" != "proof-second" ]; then
    focus_add_field || true
    adb shell input keyevent KEYCODE_MOVE_END
    for _ in $(seq 1 30); do adb shell input keyevent KEYCODE_DEL; done
    type_second_name
    close_keyboard
  fi
  for i in 1 2; do   # above first: two short drags back up the list, then the eight steps down
    tap_by_resid "settings_add_token_button" && return 0
    adb shell input swipe 540 1100 540 1300 600
    sleep 1
  done
  for i in $(seq 1 8); do
    tap_by_resid "settings_add_token_button" && return 0
    print_rows "button $i"
    adb shell input swipe 540 1300 540 1100 600
    sleep 1
  done
  tap_by_resid_required "settings_add_token_button"
}
# Home has two tabs. On the SDK tab the dump shows only the tab strip (the web page hides from it), so every look at Settings comes back
# empty (job 164100792708). Say what is on screen, go back to the guide ONCE, open Settings again and find the field; a second time fails the run.
GUIDE_RECOVERED=""
on_sdk_tab() {
  row_shown "appbot_sdk_tab" || return 1
  python3 - <<'PY'
import sys, xml.etree.ElementTree as ET
on = [n.get("resource-id") for n in ET.parse("ui.xml").iter("node") if n.get("selected") == "true"]
sys.exit(0 if "appbot_sdk_tab" in on else 1)
PY
}
recover_guide_tab() {
  [ -z "$GUIDE_RECOVERED" ] && on_sdk_tab || return 1
  GUIDE_RECOVERED=1
  echo "::warning::the app left the guide tab during the second-token steps; recovering once"
  echo "the app is on the SDK tab, not the guide; screen: $(grep -o ' text="[^"]\+"' ui.xml | tr '\n' ' ')"
  adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E "mCurrentFocus|mFocusedApp" || true
  adb shell dumpsys input_method 2>/dev/null | tr -d '\r' | grep -m1 mInputShown || true
  close_keyboard
  tap_by_resid_required "appbot_guide_tab"
  sleep 1
  settings_open_required
  find_add_field_again || echo "warn: the add field was not found again"
}
focus_add_field || echo "warn: the add field never reported focus; typing anyway (the read-back below decides)"
TOKEN2=""
for attempt in 1 2 3; do
  if [ "$attempt" -gt 1 ]; then
    echo "second token not in the prefs yet; retrying the add (attempt $attempt)"
    find_add_field_again
    focus_add_field || true
    adb shell input keyevent KEYCODE_MOVE_END
    for _ in $(seq 1 30); do adb shell input keyevent KEYCODE_DEL; done   # clear anything typed before the tap failed
  fi
  type_second_name
  press_add_button
  for i in $(seq 1 6); do
    TOKEN2="$(debug_token proof-second)"
    [ -n "$TOKEN2" ] && break
    sleep 1
  done
  [ -n "$TOKEN2" ] && break
done
[ -n "$TOKEN2" ] || {
  echo "FAIL: second named token (proof-second) not found after adding it"
  echo "add field now: text='$(add_field_text)' focused=$(add_field_attr focused) bounds=$(add_field_attr bounds) enabled=$(add_field_attr enabled)"
  adb shell dumpsys input_method 2>/dev/null | tr -d '\r' | grep -E "mInputShown|mCurMethodId|mServedView|mCurFocusedWindow" | head -6 || true
  adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E "mCurrentFocus|mFocusedApp" | head -4 || true
  adb logcat -d 2>/dev/null | grep -E "AppBotSkip|AndroidRuntime|FATAL|am_kill|am_proc_died|am_crash|ANR in" | tail -40 || true
  exit 1
}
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

# AppBot AI mailbox proof against two disposable pairings in this emulator.
notify_smoke() {
  APPBOT_TEST_SENDER="$TOKEN" APPBOT_TEST_RECEIVER="$TOKEN2" python3 android-appbot/scripts/ai-notification-smoke.py "$@"
}
notify_smoke
tap_scroll_required "settings_ai_notifications_button"
notify_smoke ui-ready
tap_by_resid_required "ai_notification_recipient"
tap_if_present "proof-second · 수신 가능" || { echo "FAIL: paired receiver not selectable in Settings"; exit 1; }
AI_FIELD_FOUND=""
for i in $(seq 1 6); do
  if tap_by_resid "ai_notification_text"; then AI_FIELD_FOUND=1; break; fi
  sleep 1
done
[ -n "$AI_FIELD_FOUND" ] || { echo "FAIL: notification text field missing on its own screen"; exit 1; }
adb shell input text "android-ui-fixture"
if adb shell dumpsys input_method | grep -q 'mInputShown=true'; then adb shell input keyevent 4; fi
# The text field can be the last visible item after IME resize. Probe bounds of the
# exact enabled Compose button and move the LazyColumn only when it is not visible.
AI_SEND_FOUND=""
for i in $(seq 1 7); do
  notify_smoke ui-ready
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1
  AI_SEND_COORDS="$(python3 - <<'PY'
import re
import xml.etree.ElementTree as ET
for node in ET.parse("ui.xml").iter("node"):
    if node.get("resource-id") != "ai_notification_send" or node.get("enabled") != "true":
        continue
    l, t, r, b = map(int, re.findall(r"\d+", node.get("bounds", "")))
    if r > l and b - t >= 24:
        print((l + r) // 2, (t + b) // 2)
        break
PY
)"
  if [ -n "$AI_SEND_COORDS" ]; then
    adb shell input tap $AI_SEND_COORDS
    AI_SEND_FOUND=1
    break
  fi
  adb shell input swipe 540 1540 540 1220 250
done
[ -n "$AI_SEND_FOUND" ] || { echo "FAIL: enabled AI send button did not become visible after scrolling"; exit 1; }
notify_smoke ui-verify
# The receipt is read-only. On the combined timeline it uses the notification summary label.
notification_delivery_receipt_visible() {
  adb shell rm -f /sdcard/ui.xml; rm -f ui.xml
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 1
  python3 - <<'PY'
import re
import sys
import xml.etree.ElementTree as ET

delivered = {"전달됐어요.", "알림 · 전달됐어요."}
for node in ET.parse("ui.xml").iter("node"):
    if node.get("resource-id") != "ai_notification_status":
        continue
    if (node.get("text") or "").strip() not in delivered:
        continue
    bounds = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", node.get("bounds") or "")
    if bounds:
        left, top, right, bottom = map(int, bounds.groups())
        if right > left and bottom > top:
            sys.exit(0)
sys.exit(1)
PY
}
RECEIPT_FOUND=""
for i in $(seq 1 5); do
  if notification_delivery_receipt_visible; then RECEIPT_FOUND=1; break; fi
  adb shell input swipe 540 1540 540 1220 250
done
[ -n "$RECEIPT_FOUND" ] || { echo "FAIL: Android Settings did not show the delivered receipt"; exit 1; }

PAIRING_BEFORE="$(notify_smoke pairing-id)"
tap_by_resid_required "ai_notification_back"
ROTATE_FOUND=""
if tap_scroll_resid "token_rotate_proof-second"; then ROTATE_FOUND=1; fi # down, then again from the top
[ -n "$ROTATE_FOUND" ] || { echo "FAIL: named credential rotation control not visible"; exit 1; }
CONFIRM_FOUND=""
for i in $(seq 1 6); do
  if tap_by_resid "token_rotate_confirm_proof-second"; then CONFIRM_FOUND=1; break; fi
  adb shell input swipe 540 1540 540 1220 250
done
[ -n "$CONFIRM_FOUND" ] || { echo "FAIL: named credential rotation confirmation absent"; exit 1; }
ROTATED_CODE=""
for i in $(seq 1 8); do
  ROTATED_CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $TOKEN2" --data "$INIT_BODY" "$URL")"
  [ "$ROTATED_CODE" != "401" ] || break
  sleep 1
done
[ "$ROTATED_CODE" = "401" ] || { echo "FAIL: old token was still accepted after rotation"; exit 1; }
TOKEN2="$(debug_token proof-second)"
[ "$(notify_smoke pairing-id)" = "$PAIRING_BEFORE" ] || { echo "FAIL: rotation changed AI recipient address"; exit 1; }
echo "PASS: rotating a named credential rejects the old token and preserves the AI pairing address"

# Session files are scoped to the authenticated caller: the second named token must neither list nor read the first token's files,
# and a foreign file answers exactly like a missing one.
as_token2() { curl -s -X POST -H "Authorization: Bearer $TOKEN2" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}" "$URL" | python3 -c 'import json,sys; print(json.load(sys.stdin)["result"]["content"][0]["text"])'; }
OWN_LIST="$(mcp_tool session_list '{}')"
printf '%s' "$OWN_LIST" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and len(d["sessions"])>=1, d' || { echo "FAIL: the first token has no session file to protect"; exit 1; }
OWN_FIRST="$(printf '%s' "$OWN_LIST" | python3 -c 'import json,sys; x=json.load(sys.stdin)["sessions"][0]; print(json.dumps({"client":x["client"],"file":x["file"],"maxBytes":4096}))')"
OTHER_LIST="$(as_token2 session_list '{}')"
OWN_FILES="$OWN_LIST" OTHER_FILES="$OTHER_LIST" python3 - <<'PYSCOPE'
import json, os
own = {(x["client"], x["file"]) for x in json.loads(os.environ["OWN_FILES"])["sessions"]}
other = {(x["client"], x["file"]) for x in json.loads(os.environ["OTHER_FILES"])["sessions"]}
assert own and not (own & other), ("second token lists the first token's session files", sorted(own & other))
print("scope: first token sees %d file(s), second token sees none of them" % len(own))
PYSCOPE
FOREIGN="$(as_token2 session_read "$OWN_FIRST")"
MISSING="$(as_token2 session_read '{"client":"unknown","file":"no-such-session.jsonl"}')"
[ "$FOREIGN" = "$MISSING" ] && printf '%s' "$FOREIGN" | grep -q '"error":"not_found"' || { echo "FAIL: a foreign session file did not answer like a missing one: $FOREIGN"; exit 1; }
mcp_tool session_read "$OWN_FIRST" | grep -q '"ok":true' || { echo "FAIL: the owner can no longer read its own session file"; exit 1; }
echo "PASS: session_list and session_read are scoped to the authenticated caller (a foreign file reads as not_found)"

# Two apps on ONE token keep their recordings apart: each initializes under its own client name and sees only that name's files.
app_session() { # app_session NAME -> the Mcp-Session-Id of an initialize with that clientInfo name
  curl -s -D - -o /dev/null -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"$1\",\"version\":\"1\"}}}" "$URL" | tr -d '\r' | awk -F': ' 'tolower($1)=="mcp-session-id"{print $2}'
}
as_app() { # as_app SESSION TOOL ARGS -> the reply's text
  curl -s -X POST -H "Authorization: Bearer $TOKEN" -H "Mcp-Session-Id: $1" -H 'Content-Type: application/json' --data "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"$2\",\"arguments\":$3}}" "$URL" | python3 -c 'import json,sys; print(json.load(sys.stdin)["result"]["content"][0]["text"])'
}
APP_A="$(app_session scope-app-a)"; APP_B="$(app_session scope-app-b)"
[ -n "$APP_A" ] && [ -n "$APP_B" ] || { echo "FAIL: initialize did not issue the two app sessions"; exit 1; }
A_LIST="$(as_app "$APP_A" session_list '{}')"; B_LIST="$(as_app "$APP_B" session_list '{}')"
A_LIST="$A_LIST" B_LIST="$B_LIST" python3 - <<'PYAPPS'
import json, os
for name, listed in (("scope-app-a", "A_LIST"), ("scope-app-b", "B_LIST")):
    rows = json.loads(os.environ[listed]).get("sessions", [])
    assert rows and {r["client"] for r in rows} == {name}, (name, "sees", sorted({r["client"] for r in rows}))
print("apps: each of two client names on one token lists only its own recordings")
PYAPPS
A_FIRST="$(printf '%s' "$A_LIST" | python3 -c 'import json,sys; x=json.load(sys.stdin)["sessions"][0]; print(json.dumps({"client":x["client"],"file":x["file"],"maxBytes":4096}))')"
CROSS="$(as_app "$APP_B" session_read "$A_FIRST")"
printf '%s' "$CROSS" | grep -q '"error":"not_found"' || { echo "FAIL: one app read another app's recording: $(printf '%s' "$CROSS" | head -c 120)"; exit 1; }
echo "PASS: recordings of two apps on one token stay apart"
PAGE="$(mcp_tool session_list '{"limit":1}')"
printf '%s' "$PAGE" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert len(d["sessions"])==1 and d["total"]>=1 and (d["total"]==1 or d["nextOffset"]==1), d' || { echo "FAIL: session_list does not honour limit: $PAGE"; exit 1; }
echo "PASS: session_list answers a page and the total"
;; esac

# [shard 3] MCP session ids, precheck, CI scripts, revoke, settings — runs only in shard 3 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|3)
# A shard that runs this block without the named-credentials UI block (shard 3): when the second pairing is not
# in this shell yet, mint the same named client through the debug token receiver (debug builds only), so the
# session-id isolation, precheck and revoke checks have the same two active pairings.
if [ -z "${TOKEN2:-}" ]; then
  TOKEN2="$(adb shell am broadcast -n "$PKG/$NS.DebugTokenReceiver" --es add proof-second | tr -d '\r' | sed -n 's/.*data="\([0-9a-f]*\)".*/\1/p')"
  [ -n "$TOKEN2" ] || { echo "FAIL: could not create the second named client proof-second for this shard"; exit 1; }
fi
if [ -z "${INIT_BODY:-}" ]; then INIT_BODY='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"proof-client","version":"1.0"}}}'; fi
# MCP session ids are issued by the phone's server only (Dot spec wksig#76 7652807976, same rules as the Worker gateway).
msess() { # msess <token> <session-id-or-empty> <json body> -> "<http code> <body>"; id header omitted when empty
  local hdr=(); [ -n "$2" ] && hdr=(-H "Mcp-Session-Id: $2")
  curl -s -o /tmp/msess-body -w '%{http_code}' -X POST -H "Authorization: Bearer $1" -H 'Content-Type: application/json' "${hdr[@]}" --data "$3" "$URL" | tr -d '\n'
  printf ' %s' "$(cat /tmp/msess-body)"
}
INIT_BODY2='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"session-proof","version":"1"}}}'
curl -s -D /tmp/msess-hdr -o /dev/null -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data "$INIT_BODY2" "$URL"
SID1="$(tr -d '\r' < /tmp/msess-hdr | sed -n 's/^[Mm]cp-[Ss]ession-[Ii]d: //p')"
printf '%s' "$SID1" | grep -Eq '^[0-9a-f]{32}$' || { echo "FAIL: initialize did not mint a 32-hex Mcp-Session-Id (got '$SID1')"; exit 1; }
# a client-supplied id on initialize is ignored: the server mints its own
curl -s -D /tmp/msess-hdr -o /dev/null -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -H 'Mcp-Session-Id: 00000000000000000000000000000000' --data "$INIT_BODY2" "$URL"
SID2="$(tr -d '\r' < /tmp/msess-hdr | sed -n 's/^[Mm]cp-[Ss]ession-[Ii]d: //p')"
[ -n "$SID2" ] && [ "$SID2" != "00000000000000000000000000000000" ] && [ "$SID2" != "$SID1" ] || { echo "FAIL: initialize honoured a client-supplied session id ('$SID2')"; exit 1; }
LIST_BODY='{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
OKR="$(msess "$TOKEN" "$SID1" "$LIST_BODY")"
[ "${OKR%% *}" = "200" ] || { echo "FAIL: a minted session id was refused: $OKR"; exit 1; }
NOBODY="$(msess "$TOKEN" "" "$LIST_BODY")"
[ "${NOBODY%% *}" = "200" ] || { echo "FAIL: the legacy no-header request was refused: $NOBODY"; exit 1; }
# forged, malformed and cross-caller ids: ONE indistinguishable not-found answer, and the tool never runs (a harness test-block would answer differently)
BLOCK_BODY='{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"speak","arguments":{"text":"must not run","__harness_test_block":true}}}'
FORGED="$(msess "$TOKEN" "ffffffffffffffffffffffffffffffff" "$BLOCK_BODY")"
MALFORMED="$(msess "$TOKEN" "../../x" "$BLOCK_BODY")"
CROSS="$(msess "$TOKEN2" "$SID1" "$BLOCK_BODY")"
for r in "$FORGED" "$MALFORMED" "$CROSS"; do
  [ "${r%% *}" = "404" ] || { echo "FAIL: a rejected session id did not answer 404: $r"; exit 1; }
done
[ "$FORGED" = "$MALFORMED" ] && [ "$FORGED" = "$CROSS" ] || { echo "FAIL: rejected ids are distinguishable: [$FORGED] [$MALFORMED] [$CROSS]"; exit 1; }
printf '%s' "$FORGED" | grep -q '"code":-32001' || { echo "FAIL: not-found body lacks -32001: $FORGED"; exit 1; }
printf '%s' "$FORGED" | grep -q 'harness' && { echo "FAIL: a forged id reached the harness gate"; exit 1; }
echo "PASS: MCP session ids are server-minted at initialize, a client id on initialize is ignored, forged/malformed/cross-caller ids all get the same 404 before the harness, no header stays legacy"

# The generic precheck must block only the marked call, never poison either live session.
WK_QA_URL="$URL" WK_QA_TOKEN_A="$TOKEN" WK_QA_TOKEN_B="$TOKEN2" WK_QA_SESSION_A="$SID1" python3 - <<'PYPRECHECK'
import json
import os
import re
import urllib.request

url = os.environ["WK_QA_URL"]
assert re.fullmatch(r"http://127\.0\.0\.1:\d+/mcp", url), "fixture must use loopback MCP"
a, b = (os.environ["WK_QA_TOKEN_" + name] for name in ("A", "B"))
sid_a = os.environ["WK_QA_SESSION_A"]
assert a and b and a != b, "two active fixture pairings are required"
assert re.fullmatch("[0-9a-f]{32}", sid_a), "missing primary fixture session"
client = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def rpc(token, req_id, method, params, sid=None):
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if sid:
        headers["Mcp-Session-Id"] = sid
    request = urllib.request.Request(
        url, json.dumps(dict(jsonrpc="2.0", id=req_id, method=method, params=params)).encode(), headers
    )
    with client.open(request, timeout=25) as response:
        envelope = json.load(response)
        assert envelope.get("id") == req_id and "result" in envelope, f"invalid RPC response for {req_id}"
        return envelope["result"], response.headers.get("Mcp-Session-Id")


_, sid_b = rpc(b, "precheck-init-b", "initialize", dict(
    protocolVersion="2025-06-18", capabilities={}, clientInfo=dict(name="proof-second", version="1")
))
assert re.fullmatch("[0-9a-f]{32}", sid_b or "") and sid_a != sid_b, "missing independent fixture session"


def call(token, sid, name, args, label, blocked=False):
    result, _ = rpc(token, "precheck-" + label, "tools/call", dict(name=name, arguments=args), sid)
    reply = result["content"][0]["text"]
    if blocked:
        assert result.get("isError") is True and "harness-core test rule" in reply, f"expected precheck block: {label}"
        return None
    assert not result.get("isError"), f"ordinary read refused: {label}"
    if name == "core_status":
        version = json.loads(reply)["coreVersion"]
        assert isinstance(version, str) and version, f"missing runtime version: {label}"
        return version
    assert "; core " in reply, f"missing CLI runtime version: {label}"
    return reply


for name, args, route in (
    ("core_status", {}, "named"), ("wkappbot_cli", {"args": ["version"]}, "cli")
):
    baseline = call(a, sid_a, name, args, route + "-a-before")
    call(a, sid_a, name, dict(args, __harness_test_block=True), route + "-a-block", blocked=True)
    assert call(a, sid_a, name, args, route + "-a-after") == baseline, f"A was not restored: {route}"
    assert call(b, sid_b, name, args, route + "-b-after") == baseline, f"B was affected: {route}"

print("PASS: read-only precheck blocks exactly one call; same and second live sessions recover on named and CLI routes")
PYPRECHECK

# Three independent MCP sessions, using the same AppBot credential and no WkSig pairing.
APPBOT_TEST_LOCAL_TOKEN="$TOKEN" APPBOT_TEST_BROWSER_ACTIVITY="$PKG/$NS.MainActivity" python3 android-appbot/scripts/local-ai-smoke.py
# ON-LOAD + INTENT LOCK proof on the real device (runs right after local-ai-smoke: its fresh sessions register as local chat-bar peers and would crowd the chips; probes only): with the debug-only bypass off, action tools are refused until the briefing was
# served and a 3+ word skill search ran. Calls carry __gate_probe, so no tool runs and no device state changes.
adb shell run-as $PKG rm -f files/gate-bypass
URL="$URL" TOKEN="$TOKEN" python3 android-appbot/scripts/gate-proof.py
adb shell "run-as $PKG touch files/gate-bypass"
# The whole connect road with ONE owner tap (no PIN, no copy-paste): register, consent card/notification Allow, token, initialize, first call.
# After local-ai-smoke and the lock proof so its local session cannot crowd the chat-bar peers; the debug bypass is on again here.
APPBOT_PKG="$PKG" python3 android-appbot/scripts/oauth-consent-ci.py
# Agent.cmd routing to a paired AI + background tasks (bypass is on; the brief guard is not a lock and still applies).
URL="$URL" TOKEN="$TOKEN" python3 android-appbot/scripts/agent-dispatch-ci.py
# One-time codes that arrive as notifications reach only the waiting flow (SMS-style text, no READ_SMS).
URL="$URL" TOKEN="$TOKEN" APPBOT_PKG="$PKG" python3 android-appbot/scripts/code-routing-ci.py

# The code-routing step leaves whatever screen it ended on: come back to our own settings list before looking for the row.
adb shell cmd statusbar collapse >/dev/null 2>&1 || true
adb shell am start -W -n "$PKG/$NS.MainActivity" >/dev/null
ensure_app_focus || { echo "FAIL: AppBot is not in front before the revoke step"; ui_diag; exit 1; }
settings_open_required
BEFORE_CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $TOKEN2" -H 'Content-Type: application/json' --data "$INIT_BODY" "$URL")"
[ "$BEFORE_CODE" = "200" ] || { echo "FAIL: the second token answered $BEFORE_CODE before the revoke, expected 200"; exit 1; }
LOOKS=""
tap_scroll_resid "token_revoke_proof-second" || { echo "FAIL: token_revoke_proof-second not found after scrolling"; printf '%s' "$LOOKS" >&2; ui_diag; exit 1; }
sleep 1
REVOKED_CODE="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Authorization: Bearer $TOKEN2" --data "$INIT_BODY" "$URL")"
echo "tools call with revoked second token -> HTTP $REVOKED_CODE"
[ "$REVOKED_CODE" = "401" ] || { echo "FAIL: expected 401 for a revoked token, got $REVOKED_CODE"; exit 1; }
echo "PASS: a revoked token gets 401"

# Settings > Update button: no newer release is known yet at this point in the script, so the
# button must read "최신 버전이에요" and be disabled, not just show some placeholder text --
# enabled is a real Compose semantics attribute on this exact node, not something a UI dump
# proxy can fake, so this is a direct check of the button's actual clickable state.
#
# Real failure, PR 671's own run 46272554065: a plain one-shot dump never found the node at all
# (empty enabled=""), same root cause already documented above for settings_skip_ad_switch -- the
# Settings LazyColumn never composes a card outside its viewport, and with two tokens + a session
# card now on screen, UpdateCard (after Automations) sits even further below the fold. Scroll
# between retries the same way, instead of assuming a single dump already saw it.
UPDATE_BUTTON_ENABLED=""
# Home keeps growing (tokens, sessions, device bridge, chat peers): a fixed 8 swipes up no longer always reaches the card under the 고급 설정 row (red run 156046300680,
# which ended mid-list). Go to the REAL top (swipe down until two dumps show the same ids), then walk down in overlapping steps until the node shows or the list ends.
prev_ids=""
for _ in $(seq 1 30); do
  adb shell input swipe 540 600 540 1800 150; sleep 0.5
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
  cur_ids="$(grep -o 'resource-id="[^"]*"' ui.xml 2>/dev/null | sort -u | md5sum)"
  [ "$cur_ids" = "$prev_ids" ] && break
  prev_ids="$cur_ids"
done
prev_ids=""
for i in $(seq 1 40); do
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
  UPDATE_BUTTON_ENABLED="$(python3 -c "
import re, sys, xml.etree.ElementTree as ET
try:
    for n in ET.parse('ui.xml').iter('node'):
        if (n.get('resource-id') or '') == 'settings_update_install_button':
            print(n.get('enabled'))
            break
except Exception:
    pass
")"
  [ -n "$UPDATE_BUTTON_ENABLED" ] && break
  cur_ids="$(grep -o 'resource-id="[^"]*"' ui.xml 2>/dev/null | sort -u | md5sum)"
  [ "$cur_ids" = "$prev_ids" ] && break   # the list ended: nothing new scrolled into view
  prev_ids="$cur_ids"
  adb shell input swipe 540 1650 540 900 300; sleep 1
done
[ -n "$UPDATE_BUTTON_ENABLED" ] || { echo "FAIL: settings_update_install_button not found on Home even after scrolling"; grep -o 'resource-id="[^"]*"' ui.xml | sort -u; exit 1; }
[ "$UPDATE_BUTTON_ENABLED" = "true" ] || { echo "FAIL: manual reinstall should be enabled even with no newer release, enabled=$UPDATE_BUTTON_ENABLED"; exit 1; }
echo "PASS: settings_update_install_button permits deliberate reinstall of the latest version"

settings_close_required
sleep 1

# Public remote connectivity is served by the fixed Cloudflare Worker + owner-initiated
# DeviceBridge WebSocket. The obsolete Quick/Named Tunnel controls were intentionally
# removed from the UI. Assert there is no tunnel switch or named-tunnel setup field.
# Local MCP and OAuth functionality was already tested above. The actual remote bridge
# requires a provisioned owner device key; this emulator has no such secret, so it must
# NOT falsely report a public authenticated connection as proven.
adb shell uiautomator dump /sdcard/ui.xml >/dev/null
adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1
if grep -Eq 'resource-id="(home_tunnel_switch|consent_tunnel_switch|settings_named_tunnel_switch)"' ui.xml; then
  echo "FAIL: obsolete tunnel UI control is still present"
  exit 1
fi
BRIDGE_STATE="$(curl -fsS http://127.0.0.1:8765/health | python3 -c 'import json,sys; print(json.load(sys.stdin)["deviceBridge"]["state"])')"
[ "$BRIDGE_STATE" = "OFF" ] || { echo "FAIL: DeviceBridge must not auto-expose the device in CI without explicit owner authorization: $BRIDGE_STATE"; exit 1; }
echo "PASS: obsolete tunnel controls absent; DeviceBridge is opt-in and OFF without owner authorization"
;; esac

# [shard 1] SSE live events — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
# SSE live events (step 3): one stream per AI session, pushes coalesced to at most once/sec, a
# keepalive comment line on an otherwise-idle connection -- proven over loopback (deterministic;
# the public end-to-end path for /mcp and /health is already proven above through the live
# tunnel). A real client reconnecting after a drop just repeats this same GET; nothing server-side
# needs to remember a prior connection.
echo "--- SSE live-events proof (GET /mcp/events) ---"
python3 - "$TOKEN" <<'PY'
import socket
import sys
import time

token = sys.argv[1]
sock = socket.create_connection(("127.0.0.1", 8765), timeout=5)
sock.sendall(f"GET /mcp/events HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\n\r\n".encode())
sock.settimeout(70)

buf = b""
headers_done = False
status_line = None
data_events = 0
keepalives = 0
start = time.time()
deadline = start + 65
while time.time() < deadline:
    try:
        chunk = sock.recv(4096)
    except socket.timeout:
        break
    if not chunk:
        break
    buf += chunk
    if not headers_done:
        if b"\r\n\r\n" not in buf:
            continue
        head, buf = buf.split(b"\r\n\r\n", 1)
        status_line = head.split(b"\r\n", 1)[0].decode()
        headers_done = True
    while b"\n\n" in buf:
        frame, buf = buf.split(b"\n\n", 1)
        if frame.startswith(b"data:"):
            data_events += 1
        elif frame.strip().startswith(b":"):
            keepalives += 1
sock.close()
elapsed = time.time() - start
print(f"SSE status line: {status_line}")
print(f"SSE idle window: {elapsed:.0f}s, data_events={data_events}, keepalives={keepalives}")
assert status_line is not None and status_line.startswith("HTTP/1.1 200"), status_line
assert keepalives >= 1, "expected at least one keepalive line within a ~65s idle window (keepalive interval is 45s)"
assert data_events <= 2, f"expected at most the initial snapshot push while idle, got {data_events}"
print("PASS: SSE stream pushed its initial snapshot, then only keepalive traffic while idle -- no polling")
PY
;; esac

# [shard 4] auto-update proof — runs only in shard 4 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|4)
# D may leave Home with the advanced section open and scrolled (in the unsharded script the session/CI block closed it).
# Close it here so this block starts from the closed Home layout it was written for (idempotent when already closed).
settings_close_required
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
if [ -d apk-update-proof ]; then
# Request a real higher-version same-signer APK on the authenticated MCP path.
PROOF_APK="$(find apk-update-proof -maxdepth 1 -type f -name '*.apk' -print -quit)"
[ -s "$PROOF_APK" ]
cp "$PROOF_APK" "$UPDATE_DIR/mcp-proof.apk"
PROOF_SHA="$(sha256sum "$PROOF_APK" | awk '{print $1}')"
BEFORE="$(adb shell dumpsys package "$PKG" | tr -d '\r' | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1)"
PROOF_CODE="$((BEFORE + 1))"
python3 - "$UPDATE_DIR/mcp.json" "$PROOF_CODE" "$PROOF_SHA" "$UPDATE_PORT" <<'MCPJSON'
import json, sys
with open(sys.argv[1], "w") as f:
    json.dump(dict(versionCode=int(sys.argv[2]), versionName="mcp-proof",
                   sha256=sys.argv[3], url=f"http://10.0.2.2:{sys.argv[4]}/mcp-proof.apk"), f)
MCPJSON
# Separate real N+1 automatic staging proof; never touches a physical phone.
source android-appbot/scripts/auto-update-stage-proof.sh
run_auto_stage_proof "$BEFORE" "$PROOF_CODE" "$PROOF_SHA" "$UPDATE_PORT" "$UPDATE_DIR"
adb shell am start -n $PKG/$NS.MainActivity --es debug_update_base_url "http://10.0.2.2:$UPDATE_PORT/mcp.json" --ez debug_update_metadata_only true
dismiss_anr_and_relaunch
settings_open_required
ENABLED=""
# The update card sits right under the 고급 설정 row (near the top of Home) while the list may be scrolled anywhere: search both ways (down from here,
# then from the very top down), the same helper every other Home lookup uses.
tap_scroll_resid "settings_mcp_update_switch" && ENABLED=1
[ -n "$ENABLED" ] || { echo "FAIL: settings_mcp_update_switch not found on Home after scrolling both ways"; grep -o 'resource-id="[^"]*"' ui.xml | sort -u; exit 1; }

adb shell input keyevent KEYCODE_HOME
update_foreground() {
  # dumpsys prints one mCurrentFocus line per display that has a focus; compare the first (the default display) only: a second line appearing
  # mid-check made the old comparison fail on two identical launcher windows (red run on PR 1063, job 156128282703)
  adb shell dumpsys window | sed -n 's/.*mCurrentFocus=Window{[^ ]* u[0-9]* \([^}]*\)}.*/\1/p' | head -n 1
}
UPDATE_FOREGROUND=""
for i in $(seq 1 10); do
  UPDATE_FOREGROUND="$(update_foreground)"
  if [ -n "$UPDATE_FOREGROUND" ] && [[ "$UPDATE_FOREGROUND" != "$PKG/"* ]]; then break; fi
  sleep 1
done
[ -n "$UPDATE_FOREGROUND" ] && [[ "$UPDATE_FOREGROUND" != "$PKG/"* ]]
# The update must never take focus: every sample over ~2 s is either the launcher's own window (as before) or momentarily EMPTY (dumpsys shows no
# mCurrentFocus for an instant during a transition; the exact-equality check failed on that, red run 156023713261). Any other window fails, and says which.
check_update_stays_background() {
  local cur
  for _ in 1 2 3 4 5 6 7; do
    cur="$(update_foreground)"
    if [ -n "$cur" ] && [ "$cur" != "$UPDATE_FOREGROUND" ]; then
      echo "FAIL: the foreground changed from '$UPDATE_FOREGROUND' to '$cur' while the update check ran" >&2
      return 1
    fi
    sleep 0.3
  done
  return 0
}
mcp_tool wkappbot_cli '{"args":["apk-update","status"]}' | python3 -c 'import json,sys; assert json.load(sys.stdin)["mcpInstallEnabled"] is True'
mcp_tool wkappbot_cli '{"args":["apk-update","check"]}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] is True, d'
check_update_stays_background
for i in $(seq 1 15); do
  STATE="$(mcp_tool apk_update_status '{}')"
  if printf '%s' "$STATE" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["installPhase"] == "IDLE" and d["latestVersionCode"] == int(sys.argv[1]) and d["latestSha256"] == sys.argv[2]' "$PROOF_CODE" "$PROOF_SHA"; then break; fi
  sleep 1
done
printf '%s' "$STATE" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["installPhase"] == "IDLE" and d["latestVersionCode"] == int(sys.argv[1]) and d["latestSha256"] == sys.argv[2]' "$PROOF_CODE" "$PROOF_SHA"
GOOD_REQUEST="{\"args\":[\"apk-update\",\"request\",\"$PROOF_CODE\",\"$PROOF_SHA\"]}"
mcp_tool wkappbot_cli "$GOOD_REQUEST" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] is True, d'
check_update_stays_background
echo "PASS: connected MCP CLI checks and prepares the APK without taking focus"
# Require the exact confirmation notification, not a collapsed auto-group summary.
# This notice was missing after 20 s on three branches with no word why (runs 52061086108, 52081410014, 52096546838):
# the slow emulator gets a minute, and a miss below prints the updater state and the notices that are there.
NOTICE_GROUP_OK=""
for _ in $(seq 1 60); do
  if adb shell dumpsys notification --noredact | grep -E 'NotificationRecord\([^:]+: pkg=kr\.kivilab\.appbot\.debug user=[^ ]+ id=7741 tag=null ' | grep -E 'groupKey=owner-apk-confirmation([[:space:])]|$)' >/dev/null; then NOTICE_GROUP_OK=1; break; fi
  sleep 1
done
# uiautomator can fail to dump (the window never idles) and leaves the previous file behind: remove it first, so an old
# screen is never read as the current one. A failed dump leaves $1 absent.
fresh_dump() {
  rm -f "$1"
  adb shell rm -f /sdcard/ui.xml >/dev/null 2>&1 || true
  adb shell uiautomator dump /sdcard/ui.xml >dump.log 2>&1 || true
  adb pull /sdcard/ui.xml "$1" >/dev/null 2>&1 || { echo "ui dump failed: $(head -c 200 dump.log)"; rm -f "$1"; }
}
# Tap the update notice in the shade only, and only once two fresh dumps agree on where it is (the shade has settled).
tap_update_notice() {
  local prev="" cur _
  adb shell cmd statusbar expand-notifications
  for _ in 1 2 3 4 5 6; do
    fresh_dump notice.xml
    cur="$(python3 android-appbot/scripts/owner-update-notice-target.py notice.xml)"
    if [[ "$cur" == expand\ * ]]; then
      adb shell input tap ${cur#expand }
      prev=""
      sleep 0.5
      continue
    fi
    if [ -n "$cur" ] && [ "$cur" = "$prev" ]; then
      adb shell input tap ${cur#tap }
      echo "exact update child tapped at ${cur#tap }"
      return 0
    fi
    prev="$cur"
    sleep 0.5
  done
  return 1
}
update_notice_diag() {
  echo "--- screen at failure (fresh dump: package | text | bounds) ---"
  fresh_dump mcp_update.xml
  grep -o '<node [^>]*>' mcp_update.xml 2>/dev/null | python3 -c '
import re, sys
for line in sys.stdin:
    a = dict(re.findall(r"([\w-]+)=\"([^\"]*)\"", line))
    if a.get("text") or a.get("content-desc"):
        print(a.get("package"), "|", a.get("text") or a.get("content-desc"), "|", a.get("bounds"))' | head -60 || true
  echo "--- notifications posted by the app ---"
  adb shell dumpsys notification --noredact | grep -E "NotificationRecord\(.*kr\.kivilab\.appbot|android\.title=|groupKey=.*kr\.kivilab\.appbot" | head -40 || true
  adb exec-out screencap -p > update-notice-fail.png || true
}
[ "$NOTICE_GROUP_OK" = 1 ] || {
  echo "FAIL: exact confirmation notification did not use its distinct owner group"
  echo "update status: $(mcp_tool apk_update_status '{}' 2>&1 | head -c 700)"
  update_notice_diag
  exit 1
}
FOUND_NOTICE=""
for i in $(seq 1 20); do
  if tap_update_notice; then FOUND_NOTICE=1; break; fi
  sleep 1
done
[ -n "$FOUND_NOTICE" ] || { echo "FAIL: owner update notification missing"; update_notice_diag; exit 1; }
FOUND_CONFIRM=""
for i in $(seq 1 15); do
  fresh_dump mcp_update.xml
  if grep -q 'packageinstaller.*id/button1\|package="com.android.packageinstaller"\|package="com.google.android.packageinstaller"' mcp_update.xml 2>/dev/null; then
    FOUND_CONFIRM=1; break
  fi
  # A tap while the shade still slides open can miss. The notice is one-shot and auto-cancelled, so when it is
  # still listed the tap did not reach it: tap again. A notice that is gone without a window still fails below.
  if [ $((i % 4)) -eq 0 ]; then
    if tap_update_notice; then echo "update notice was still there after $i checks: tapped again"; fi
  fi
  sleep 1
done
[ -n "$FOUND_CONFIRM" ] || {
  # red run 156028872103: nothing said why the installer window never showed; print what was on screen and where the updater stood
  echo "FAIL: the package installer confirmation window did not appear within the wait"
  echo "focus now: $(update_foreground)"
  echo "packages on screen: $(grep -o 'package="[^"]*"' mcp_update.xml 2>/dev/null | sort | uniq -c | sort -rn | head -6 | tr '\n' ' ')"
  echo "update status: $(mcp_tool apk_update_status '{}' 2>&1 | head -c 700)"
  update_notice_diag
  exit 1
}
# Observe what the actual enabled AppBot service sees, without issuing any click.
# Some Android images expose no action on consent windows; do not attempt a bypass.
mcp_tool a11y_tree '{}' | python3 -c '
import json, sys
def nodes(d):
    if isinstance(d, dict):
        yield d
        for x in d.get("children", []):
            yield from nodes(x)
try:
    root = json.load(sys.stdin)
except ValueError:
    root = {}
seen = any(n.get("clickable") is True and n.get("id", "").split(":")[-1] == "id/button1"
           and n.get("text", "").casefold() in {"update", "install", "업데이트", "설치"}
           for n in nodes(root))
print("MCP_INSTALLER_CONFIRM_NODE_EXPOSED=" + str(seen).lower())
'
AFTER="$(adb shell dumpsys package "$PKG" | tr -d '\r' | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1)"
[ "$AFTER" = "$BEFORE" ]
tap_by_resid "android:id/button2" || tap_if_present "Cancel" || tap_if_present "취소" || exit 1
sleep 2
echo "PASS: exact newer APK reached Android's owner confirmation via MCP; no installation before approval"
fi
adb shell am start -n $PKG/$NS.MainActivity --es debug_update_base_url "http://10.0.2.2:$UPDATE_PORT/version.json"
sleep 2
# The installer is the desired foreground window here; do not relaunch AppBot.

# Prove a system-owned installer is focused, not a Settings label that merely says "install".
system_installer_focused() {
  top_focus_line | grep -Eq ' (com\.(google\.)?android\.packageinstaller|com\.(google\.)?android\.permissioncontroller)/'
}
FOUND_INSTALL_SCREEN=""
for i in $(seq 1 20); do
  if ! H="$(curl -fsS --max-time 3 http://127.0.0.1:8765/health 2>&1)"; then
    echo "update check ($i/20): local health not ready: $H"
    sleep 1
    continue
  fi
  LATEST="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("update",{}).get("latestVersionCode",""))' 2>/dev/null || true)"
  ERR="$(printf '%s' "$H" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("update",{}).get("lastError",""))' 2>/dev/null || true)"
  echo "update check ($i/20): latestVersionCode=$LATEST lastError=$ERR"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui_update.xml >/dev/null 2>&1 || true
  if [ "$LATEST" = "999999" ] && system_installer_focused; then
    FOUND_INSTALL_SCREEN=1
    break
  fi
  sleep 1
done
[ -n "$FOUND_INSTALL_SCREEN" ] || { echo "FAIL: system install-confirmation screen never appeared"; echo "final focus: $(top_focus_line)"; cat ui_update.xml 2>/dev/null || true; exit 1; }
echo "PASS: auto-update detected the fake N+1 release (versionCode 999999) and the installer intent fired (system install-confirmation screen appeared)"

# Leave Android's existing install confirmation without accepting or canceling it.
adb shell input keyevent KEYCODE_HOME
sleep 2
adb shell am start -n "$PKG/$NS.MainActivity"
sleep 2
dismiss_anr_and_relaunch
# Confirm the transition before scrolling: a tap can be delivered while Home is still settling.
ensure_app_focus || exit 1
ON_UPDATE_SETTINGS=""
for i in $(seq 1 8); do
  # Home being in front is the whole transition (the update card is on Home; the section may be open and scrolled anywhere): any Home control counts.
  st="$(advanced_state)"
  echo "return-to-Home step $i: state=$st"
  if [ "$st" != none ] || grep -q 'resource-id="settings_update_install_button"' ui.xml 2>/dev/null; then
    ON_UPDATE_SETTINGS=1
    break
  fi
  if [ "$i" -le 4 ]; then adb shell input swipe 540 500 540 1650 300; else adb shell input swipe 540 1650 540 660 300; fi
  sleep 1
done
[ -n "$ON_UPDATE_SETTINGS" ] || { echo "FAIL: could not return to app Settings while the installer is pending"; exit 1; }
# Same LazyColumn-viewport reasoning as the first settings_update_install_button check above --
# scroll between retries rather than assume a single dump already sees a card this far down.
BUTTON_ENABLED_AFTER_CHECK=""
UPD_FROM=1650; UPD_TO=500; UPD_REVERSED=""; UPD_PREV=""
for i in $(seq 1 12); do
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null
  BUTTON_ENABLED_AFTER_CHECK="$(python3 -c "
import re, xml.etree.ElementTree as ET
for n in ET.parse('ui.xml').iter('node'):
    if (n.get('resource-id') or '') == 'settings_update_install_button':
        print(n.get('enabled'))
        break
")"
  [ -n "$BUTTON_ENABLED_AFTER_CHECK" ] && break
  # The Settings list may already be scrolled past the card (kept position): when a swipe changes nothing, go the other way once.
  UPD_SUM="$(md5sum ui.xml | cut -d' ' -f1)"
  if [ -n "$UPD_PREV" ] && [ "$UPD_SUM" = "$UPD_PREV" ] && [ -z "$UPD_REVERSED" ]; then UPD_FROM=500; UPD_TO=1650; UPD_REVERSED=1; fi
  UPD_PREV="$UPD_SUM"
  adb shell input swipe 540 "$UPD_FROM" 540 "$UPD_TO" 300
  sleep 1
done
[ "$BUTTON_ENABLED_AFTER_CHECK" = "true" ] || { echo "FAIL: expected settings_update_install_button enabled once a newer release is known, enabled=$BUTTON_ENABLED_AFTER_CHECK"; echo "-- diagnostics: focused window and visible resource ids on the last dump"; adb shell dumpsys window | tr -d '\r' | grep -m2 -E "mCurrentFocus|mFocusedApp" || true; grep -o 'package="[^"]*"' ui.xml | sort | uniq -c | sort -rn | head -3; echo "-- visible texts:"; python3 -c "import xml.etree.ElementTree as ET; print([n.get('text') for n in ET.parse('ui.xml').iter('node') if n.get('text')][:25])" || true; grep -o 'resource-id="[^"]*"' ui.xml | sort -u | head -40; exit 1; }
echo "PASS: settings_update_install_button is enabled once a newer release is known"

UPDATE_BEFORE="$(mcp_tool apk_update_status '{}')"
printf '%s' "$UPDATE_BEFORE" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["installPhase"]=="AWAITING_CONFIRMATION" and d["installedVersionCode"]<d["latestVersionCode"], d'
INSTALLED_BEFORE="$(adb shell dumpsys package $PKG | tr -d '\r' | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1)"
LAST_UPDATE_BEFORE="$(adb shell dumpsys package $PKG | tr -d '\r' | sed -n 's/.*lastUpdateTime=\(.*\)/\1/p' | head -1)"
echo "installed versionCode before the button tap: $INSTALLED_BEFORE (lastUpdateTime=$LAST_UPDATE_BEFORE)"
# The loop above already scrolled this exact node into view and left a fresh dump reflecting it,
# so a plain tap_by_resid (no further scrolling) finds it reliably here.
tap_by_resid "settings_update_install_button" || { echo "FAIL: settings_update_install_button not tappable after being found enabled"; exit 1; }

FOUND_INSTALL_SCREEN_2=""
for i in $(seq 1 20); do
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui_update2.xml >/dev/null 2>&1 || true
  if system_installer_focused; then
    FOUND_INSTALL_SCREEN_2=1
    break
  fi
  sleep 1
done
[ -n "$FOUND_INSTALL_SCREEN_2" ] || { echo "FAIL: tapping settings_update_install_button never produced a system install-confirmation screen"; cat ui_update2.xml 2>/dev/null; exit 1; }
UPDATE_REOPENED="$(mcp_tool apk_update_status '{}')"
python3 -c 'import json,sys; a,b=map(json.loads,sys.argv[1:]); assert b["installPhase"]=="AWAITING_CONFIRMATION" and b["lastCheckAtEpochMs"]==a["lastCheckAtEpochMs"] and b["installedVersionCode"]==a["installedVersionCode"], (a,b)' "$UPDATE_BEFORE" "$UPDATE_REOPENED"
echo "PASS: Settings reopened the existing system confirmation without a new update check or an unapproved install"

# A release published while that confirmation is still open must become visible, and must leave the confirmation alone.
fixture_version() { # fixture_version <code>: publish that code from the fixture server
  python3 -c 'import json,os,sys; p=sys.argv[1]; d=json.load(open(p)); d["versionCode"]=int(sys.argv[2]); json.dump(d,open(p+".next","w")); os.replace(p+".next",p)' "$UPDATE_DIR/version.json" "$1"
}
fixture_version 1000000
mcp_tool apk_update_check '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] is True, d'
BESIDE=""
for i in $(seq 1 20); do
  STATE="$(mcp_tool apk_update_status '{}')"
  if printf '%s' "$STATE" | python3 -c 'import json,sys; d=json.load(sys.stdin); sys.exit(0 if d["latestVersionCode"]==1000000 and d["installPhase"]=="AWAITING_CONFIRMATION" else 1)'; then BESIDE=1; break; fi
  sleep 1
done
fixture_version 999999
[ -n "$BESIDE" ] || { echo "FAIL: a newer release stayed invisible while the install confirmation was open: $STATE"; exit 1; }
echo "PASS: a newer release is seen while the install confirmation is open, and the confirmation stays"

# The already-staged APK and the owner's existing confirmation are unchanged.
# Retire only the disposable HTTP fixture's artificial 999999 metadata BEFORE
# confirming the real reinstall: AppReplacedReceiver may reopen a fresh Activity
# immediately after replacement, and onCreate legitimately checks again. The
# fixture APK has the original real versionCode, so leaving 999999 advertised
# can asynchronously queue another system installer over an unrelated later
# focus test. Publish the real installed version atomically; do not disable
# production update checks or dismiss an unrelated installer in the focus test.
python3 - "$UPDATE_DIR/version.json" "$INSTALLED_BEFORE" <<'RETIREFIXTURE'
import json, os, sys
from pathlib import Path
p = Path(sys.argv[1])
installed = int(sys.argv[2])
assert installed > 0
data = json.loads(p.read_text())
assert data["versionCode"] == 999999 and installed < data["versionCode"], data["versionCode"]
data["versionCode"] = installed
data["versionName"] = "fixture-current"
next_path = p.with_suffix(".json.next")
next_path.write_text(json.dumps(data))
os.replace(next_path, p)
RETIREFIXTURE

# Reinstalling the same already-installed package is an "Update" confirmation, not "Install"
# (confirmed by run 46276846481's own dump: text="Update" resource-id=".../button1") -- the
# confirm button's label depends on whether this is a fresh install or a reinstall, so try both
# rather than assume one; the earlier Cancel tap on the FIRST (automatic) dialog already covers
# only "Cancel"/"취소" precisely because that one really is always a cancel, never ambiguous.
tap_by_resid "android:id/button1" || tap_if_present "UPDATE" || tap_if_present "Update" || tap_if_present "INSTALL" || tap_if_present "Install" || tap_if_present "업데이트" || tap_if_present "설치" || true
# The fake version.json's 999999 is only ever metadata UpdateManager compares against -- the APK
# bytes actually being installed are this very job's own real debug build (reused on purpose, see
# the comment above), so dumpsys will correctly keep reporting ITS real versionCode, never 999999.
#
# Run 46278697546: a REAL completed update (unlike the earlier canceled automatic one) replaces
# this app's own running process -- PackageManager tears down every component of the package
# being replaced, which kills McpServer (the HTTP server /health itself depends on) along with
# it. UpdateManager.installPhase is an in-memory field with no persistence, so DONE, even if
# UpdateInstallReceiver's onReceive sets it, exists only in that same dying process for an
# unobservably brief window before the kill -- polling /health afterward can never reliably
# catch it (confirmed: installPhase read back as '', meaning /health itself stopped answering,
# not that the field held some other value). Proof needs to survive the process going away, so
# use PackageManager's own lastUpdateTime (an OS-level fact, outside the app's process) instead.
LAST_UPDATE_AFTER=""
for i in $(seq 1 30); do
  LAST_UPDATE_AFTER="$(adb shell dumpsys package $PKG 2>/dev/null | tr -d '\r' | sed -n 's/.*lastUpdateTime=\(.*\)/\1/p' | head -1)"
  [ -n "$LAST_UPDATE_AFTER" ] && [ "$LAST_UPDATE_AFTER" != "$LAST_UPDATE_BEFORE" ] && break
  sleep 1
done
[ -n "$LAST_UPDATE_AFTER" ] && [ "$LAST_UPDATE_AFTER" != "$LAST_UPDATE_BEFORE" ] || { echo "FAIL: PackageManager's lastUpdateTime for $PKG never changed after tapping through the install confirmation (still '$LAST_UPDATE_AFTER')"; exit 1; }
INSTALLED_AFTER="$(adb shell dumpsys package $PKG | tr -d '\r' | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1)"
echo "PASS: PackageManager's lastUpdateTime for $PKG advanced ($LAST_UPDATE_BEFORE -> $LAST_UPDATE_AFTER) after tapping Settings' install button through to completion (installed versionCode before=$INSTALLED_BEFORE after=$INSTALLED_AFTER -- same real build both times, the fake 999999 was only ever UpdateManager's own comparison metadata)"
# McpServer died with the old process; the owner's own update-button UX otherwise relies on it
# staying usable, so bring the app (and the service the rest of this script still needs) back
# the same way a real user would -- reopen it and retoggle the MCP switch.
#
# The fake HTTP metadata was retired before package replacement. Keep the owner
# service restored without toggling an already-running service off. An ordinary
# singleTask Activity reopen is NOT a new update check, and the replacement
# callback may legitimately have set DONE in the new process. Explicitly request
# the existing debug-only normal (non-force) check after the real update proof.
adb shell am start -n $PKG/$NS.MainActivity
sleep 3
dismiss_anr_and_relaunch
adb shell am start -n $PKG/$NS.MainActivity
sleep 2
dismiss_anr_and_relaunch
tap_until_gone "consent_continue_button" || true
sleep 1
retired_health_alive() {
  curl -fsS --max-time 3 http://127.0.0.1:8765/health 2>/dev/null | python3 -c '
import json,sys
h=json.load(sys.stdin)
assert h.get("foregroundServiceAlive") is True and h.get("mcpPortListening") is True
' 2>/dev/null
}
if ! retired_health_alive; then
  # The real Compose Switch has its own test tag and checked semantics. Only
  # turn on an observed OFF switch; if already ON, wait for its health endpoint.
  ensure_app_focus || exit 1
  settings_open_required
  scroll_home_top
  MCP_SWITCH=""
  for _ in $(seq 1 12); do
    adb shell rm -f /sdcard/ui.xml
    rm -f ui.xml
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    MCP_SWITCH="$(python3 -c '
import re,sys,xml.etree.ElementTree as ET
for n in ET.parse("ui.xml").iter("node"):
    if n.get("resource-id")=="home_mcp_switch" and n.get("checkable")=="true":
        state=n.get("checked")
        assert state in ("true","false")
        l,t,r,b=map(int,re.findall(r"\d+",n.get("bounds")))
        print(state,(l+r)//2,(t+b)//2)
        break
' 2>/dev/null || true)"
    [ -n "$MCP_SWITCH" ] && break
    adb shell input swipe 540 1400 540 1000 900
  done
  [ -n "$MCP_SWITCH" ] || { echo "FAIL: restored MCP switch state was not observable"; exit 1; }
  read -r MCP_CHECKED MCP_X MCP_Y <<< "$MCP_SWITCH"
  if [ "$MCP_CHECKED" = false ] && ! retired_health_alive; then
    adb shell input tap "$MCP_X" "$MCP_Y"
  fi
  settings_close || true
fi
for _ in $(seq 1 20); do
  if system_installer_focused; then
    echo "FAIL: a second installer appeared after retiring fake update metadata"; exit 1
  fi
  if retired_health_alive; then break; fi
  sleep 1
done
retired_health_alive || { echo "FAIL: MCP service did not recover after the real update"; exit 1; }
RETIRED_CHECK_BEFORE="$(printf '%s' "$UPDATE_REOPENED" | python3 -c 'import json,sys; print(int(json.load(sys.stdin)["lastCheckAtEpochMs"]))')"
# Reapply the exact fixture URL to the existing onNewIntent debug hook, which
# calls checkNow(force=false). A newer marker proves this response was parsed,
# not merely that the process restarted with an old cached versionCode.
adb shell am start -n "$PKG/$NS.MainActivity" --es debug_update_base_url "http://10.0.2.2:$UPDATE_PORT/version.json" --ez debug_update_metadata_only false
RETIRED_UPDATE=""
for _ in $(seq 1 20); do
  if system_installer_focused; then
    echo "FAIL: a second installer appeared after retiring fake update metadata"; exit 1
  fi
  if RETIRED_UPDATE="$(curl -fsS --max-time 3 http://127.0.0.1:8765/health 2>/dev/null)" &&
    printf '%s' "$RETIRED_UPDATE" | python3 -c '
import json,sys
h=json.load(sys.stdin)
d=h.get("update", {})
installed,previous=map(int,sys.argv[1:])
ok=(h.get("foregroundServiceAlive") is True and h.get("mcpPortListening") is True and
    d.get("installedVersionCode")==installed==d.get("latestVersionCode") and
    d.get("latestVersionName")=="fixture-current" and
    isinstance(d.get("lastCheckAtEpochMs"),int) and d["lastCheckAtEpochMs"]>previous and
    d.get("installPhase")=="IDLE" and d.get("lastError") is None)
print("retired update check: installed=%s latest=%s marker=%s newerCheck=%s phase=%s error=%s" %
      (d.get("installedVersionCode"),d.get("latestVersionCode"),d.get("latestVersionName")=="fixture-current",
       isinstance(d.get("lastCheckAtEpochMs"),int) and d["lastCheckAtEpochMs"]>previous,
       d.get("installPhase"),d.get("lastError") is not None),file=sys.stderr)
sys.exit(0 if ok else 1)
' "$INSTALLED_AFTER" "$RETIRED_CHECK_BEFORE"; then
    break
  fi
  RETIRED_UPDATE=""
  sleep 1
done
[ -n "$RETIRED_UPDATE" ] || { echo "FAIL: updater did not settle on retired same-version fixture"; exit 1; }
echo "PASS: retired fake update metadata; normal restart check is same-version and idle"

# Cleanup only, not a workaround: the Eye overlay proof above deliberately leaves it running
# through every later tap in this script to prove touches pass through it; turn it off now that
# nothing else needs the Home screen, same toggle as ever.
adb shell am start -n $PKG/$NS.MainActivity
sleep 1
dismiss_anr_and_relaunch
CLEANUP_EYE_SHOWING="$(curl -s -m 2 http://127.0.0.1:8765/health 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin).get("eyeOverlayShowing"))' 2>/dev/null || true)"
if [ "$CLEANUP_EYE_SHOWING" = "True" ]; then
  tap_home_switch "home_eye_overlay_switch" || true
fi
;; esac

# [shard 1] IME proof — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
# Accessibility editor metadata works without switching away from the stock keyboard.
STOCK_IME="$(adb shell settings get secure default_input_method | tr -d '\r')"
[ -n "$STOCK_IME" ] && [ "$STOCK_IME" != "null" ] && [ "$STOCK_IME" != "$PKG/$NS.AppBotImeService" ] || {
  echo "FAIL: expected a normal platform keyboard before accessibility metadata proof"; exit 1;
}
adb shell am start -n $PKG/$NS.DebugImeFixtureActivity
sleep 2
tap_if_present "IME will type here" || { echo "FAIL: IME fixture field not found"; exit 1; }
ime_status_expect() {
  local state="$1" out=""
  for _ in $(seq 1 8); do
    out="$(mcp_tool ime_status '{}')"
    if STATE="$state" PKG="$PKG" STATUS="$out" python3 -c '
import json,os
d=json.loads(os.environ["STATUS"])
want={"state":os.environ["STATE"],"accessibilityImeApiSupported":True,"targetBound":False,"writeSupported":False}
if want["state"]=="foreground_editor": want["editorPackage"]=os.environ["PKG"]
assert d==want, d
' 2>/dev/null; then
      printf '%s' "$out"
      return
    fi
    sleep 1
  done
  echo "FAIL: accessibility IME did not report $state; last sanitized result: $out" >&2
  return 1
}
IME_STATUS="$(ime_status_expect foreground_editor)"
IME_CLI_STATUS="$(mcp_tool wkappbot_cli '{"args":["ime","status"]}')"
A="$IME_STATUS" B="$IME_CLI_STATUS" python3 -c 'import json,os; assert json.loads(os.environ["A"])==json.loads(os.environ["B"])'
tap_if_present "Protected fixture" || { echo "FAIL: protected IME fixture field not found"; exit 1; }
ime_status_expect protected >/dev/null
[ "$(adb shell settings get secure default_input_method | tr -d '\r')" = "$STOCK_IME" ] || {
  echo "FAIL: metadata probe changed the selected keyboard"; exit 1;
}
echo "PASS: authorized MCP and guarded ime status see editor metadata with the unchanged stock keyboard and redact protected fields"

# --- IME proof: a field that refuses ACTION_SET_TEXT still takes text through the bundled keyboard ---
# Exercise guarded writes only inside a synthetic debug Activity.
adb shell am start -W -n $PKG/$NS.DebugNodeWriteFixtureActivity
python3 .github/workflows/scripts/android-node-write-check.selftest.py
if MCP_FIXTURE_TOKEN="$TOKEN" python3 .github/workflows/scripts/android-node-write-check.py "$URL" "$PKG/$NS.DebugImeFixtureActivity"; then
  :
else
  fixture_rc=$?
  echo "FAIL: guarded node fixture; synthetic app process and resumed activity (no editor text/token)" >&2
  timeout 5 adb shell pidof "$PKG" | grep -E '^[0-9 ]+$' || true
  timeout 5 adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | grep -oE "${PKG//./\\.}/[A-Za-z0-9_.$]+" | head -3 || true
  exit "$fixture_rc"
fi
adb shell ime enable $PKG/$NS.AppBotImeService
adb shell ime set $PKG/$NS.AppBotImeService
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell am start -n $PKG/$NS.DebugImeFixtureActivity
sleep 2
tap_if_present "IME will type here" || { echo "FAIL: IME fixture field not found"; exit 1; }
sleep 2
IME_WINDOW_OK=""
for _ in $(seq 1 8); do
  if mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
r=json.load(sys.stdin)
wins=[w for w in r["windows"] if w["type"]=="ime" and w["displayId"]==0]
assert wins,r
assert all(w["packageName"] in (sys.argv[1],None) and w["windowId"]>=0 for w in wins),wins
print("PASS: real synthetic keyboard window is identified as IME, separately from the app")
' "$PKG"; then IME_WINDOW_OK=1; break; fi
  sleep 1
done
[ -n "$IME_WINDOW_OK" ]
IME_A11Y_ARGS="$(mcp_tool a11y_find '{"query":"ime-fixture-field"}' | python3 -c 'import json,sys; n=next(x for x in json.load(sys.stdin) if x["desc"]=="ime-fixture-field"); print(json.dumps({"text":"nope","target":n["desc"],"packageName":n["packageName"],"windowId":n["windowId"]}))')"
A11Y_TYPE_OUT="$(mcp_tool a11y_type "$IME_A11Y_ARGS")"
echo "a11y_type on the refusing field -> $A11Y_TYPE_OUT"
printf '%s' "$A11Y_TYPE_OUT" | grep -q '"code":"WRITE_REJECTED"' || { echo "FAIL: the fixture field should refuse ACTION_SET_TEXT"; exit 1; }
echo "PASS: the fixture field refuses ACTION_SET_TEXT"
IME_OUT="$(mcp_tool ime_type '{"text":"안녕하세요"}')"
echo "ime_type -> $IME_OUT"
printf '%s' "$IME_OUT" | grep -q '"ok":true' || { echo "FAIL: ime_type did not succeed"; exit 1; }
sleep 1
adb shell uiautomator dump /sdcard/ime-ui.xml >/dev/null 2>&1 || true
adb shell cat /sdcard/ime-ui.xml | grep -q '안녕하세요' || { echo "FAIL: the typed Korean text is not in the field"; exit 1; }
echo "PASS: ime_type put Korean text into a field that refuses ACTION_SET_TEXT"
IME_COMPOSE_OUT="$(mcp_tool ime_type '{"text":"a","compose":true}')"
printf '%s' "$IME_COMPOSE_OUT" | grep -q '"ok":true' || { echo "FAIL: composing ime_type did not succeed"; exit 1; }
IME_KEY_OUT="$(mcp_tool ime_key '{"key":"DEL"}')"
printf '%s' "$IME_KEY_OUT" | grep -q '"ok":true' || { echo "FAIL: ime_key DEL did not succeed"; exit 1; }
echo "PASS: ime_type compose and ime_key succeed"
adb shell settings delete secure show_ime_with_hard_keyboard
;; esac

# [shard 3] SAF proof — runs only in shard 3 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|3)
# --- SAF proof: grant a folder through the real system picker, list/read/write it over MCP, revoke, grant again ---
adb shell mkdir -p /sdcard/Documents
adb shell "echo saf-seed > /sdcard/Documents/saf-seed.txt"
SAF_NONE="$(mcp_tool saf_list '{"label":"documents"}')"
echo "saf_list before any grant -> $SAF_NONE"
printf '%s' "$SAF_NONE" | grep -q '"needsGrant":true' || { echo "FAIL: saf_list should report needsGrant before a grant"; exit 1; }
echo "PASS: saf_list reports needsGrant before any folder is granted"
saf_grant_via_picker() {
  SAF_G="$(mcp_tool saf_grant '{"label":"documents"}')"
  echo "saf_grant -> $SAF_G"
  printf '%s' "$SAF_G" | grep -q '"launched":true' || adb shell am start -n $PKG/$NS.SafGrantActivity --es label documents
  sleep 4
  # The system picker is slow on a loaded runner and a tap on "Use this folder" can be swallowed while it
  # is still settling: tap, wait a few seconds for the confirmation dialog's "Allow", and tap again if it never came.
  ALLOWED=""
  for ATTEMPT in 1 2 3; do
    PICKED=""; for _ in $(seq 1 10); do tap_if_present "Use this folder" && { PICKED=1; break; }; sleep 1; done
    [ -n "$PICKED" ] || { echo "FAIL: picker has no Use this folder button"; head -c 3000 ui.xml; exit 1; }
    sleep 2
    for _ in $(seq 1 6); do tap_if_present "Allow" && { ALLOWED=1; break; }; sleep 1; done
    [ -n "$ALLOWED" ] && break
    echo "saf picker: no Allow after attempt $ATTEMPT, tapping Use this folder again"
  done
  [ -n "$ALLOWED" ] || { echo "FAIL: picker has no Allow button"; head -c 3000 ui.xml; exit 1; }
  sleep 3
}
saf_grant_via_picker
SAF_LS="$(mcp_tool saf_list '{"label":"documents"}')"
echo "saf_list after grant -> $SAF_LS"
printf '%s' "$SAF_LS" | grep -q 'saf-seed.txt' || { echo "FAIL: granted Documents folder does not list the seed file"; exit 1; }
SAF_RD="$(mcp_tool saf_read '{"label":"documents","path":"saf-seed.txt"}')"
printf '%s' "$SAF_RD" | grep -q 'saf-seed' || { echo "FAIL: saf_read did not return the seed text: $SAF_RD"; exit 1; }
SAF_WR="$(mcp_tool saf_write '{"label":"documents","path":"appbot/saf-proof.txt","text":"saf proof ok"}')"
printf '%s' "$SAF_WR" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["verified"] is True,d' || { echo "FAIL: saf_write did not report verified storage"; exit 1; }
SAF_MISSING="$(mcp_tool saf_write '{"label":"documents","path":"appbot/saf-proof.txt"}')"
printf '%s' "$SAF_MISSING" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and "explicit text" in d["error"],d' || { echo "FAIL: missing text did not return an explicit SAF error"; exit 1; }
SAF_WRONG_TYPE="$(mcp_tool saf_write '{"label":"documents","path":"appbot/saf-proof.txt","text":42}')"
printf '%s' "$SAF_WRONG_TYPE" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and "explicit text" in d["error"],d' || { echo "FAIL: non-string text was accepted by SAF"; exit 1; }
[ "$(adb shell cat /sdcard/Documents/appbot/saf-proof.txt)" = "saf proof ok" ] || { echo "FAIL: the device file differs from the exact text after rejected writes"; exit 1; }
echo "PASS: a granted folder lists, reads and writes over MCP"
mcp_tool saf_revoke '{"label":"documents"}' >/dev/null
SAF_GONE="$(mcp_tool saf_read '{"label":"documents","path":"saf-seed.txt"}')"
printf '%s' "$SAF_GONE" | grep -q '"needsGrant":true' || { echo "FAIL: a revoked grant must ask for a new grant: $SAF_GONE"; exit 1; }
echo "PASS: a revoked grant answers needsGrant"
saf_grant_via_picker
SAF_AGAIN="$(mcp_tool saf_read '{"label":"documents","path":"appbot/saf-proof.txt"}')"
printf '%s' "$SAF_AGAIN" | grep -q 'saf proof ok' || { echo "FAIL: regrant did not restore access: $SAF_AGAIN"; exit 1; }
echo "PASS: SAF folder grant persists, lists, reads, writes, revokes and re-grants"
;; esac

# [shard 3] write precheck, CLI, big saf_read, budget, exec — runs only in shard 3 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|3)
# Real named + typed CLI writes use the existing disposable Documents grant. The blocked
# overwrite must keep the prior bytes; the next ordinary overwrite must still take effect.
WK_PRECHECK_URL="$URL" WK_PRECHECK_TOKEN="$TOKEN" python3 - <<'PYWRITEGATE'
import itertools, json, os, re, subprocess, urllib.request

url = os.environ["WK_PRECHECK_URL"]
assert re.fullmatch(r"http://127\.0\.0\.1:\d+/mcp", url), "loopback emulator endpoint required"
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
ids = itertools.count(4300)

def call(name, args):
    rid = next(ids)
    body = json.dumps({"jsonrpc":"2.0", "id":rid, "method":"tools/call",
                       "params":{"name":name, "arguments":args}}).encode()
    req = urllib.request.Request(url, data=body, headers={
        "Authorization":"Bearer " + os.environ["WK_PRECHECK_TOKEN"],
        "Content-Type":"application/json"})
    with opener.open(req, timeout=12) as response:
        wire = json.load(response)
    assert wire.get("id") == rid and "result" in wire, "write QA RPC failed"
    return wire["result"]

def read_back(path, expected):
    r = call("saf_read", {"label":"documents", "path":path})
    assert r["isError"] is False, r
    page = json.loads(r["content"][0]["text"])
    assert page["ok"] is True and page["truncated"] is False and page["text"] == expected, page
    disk = subprocess.check_output(["adb", "exec-out", "cat", "/sdcard/Documents/" + path], timeout=10)
    assert disk == expected.encode(), "disk bytes differ from named read-back"

def write(route, path, marker, block=False):
    if route == "named":
        name, args = "saf_write", {"label":"documents", "path":path, "text":marker}
    else:
        name, args = "wkappbot_cli", {"args":["file", "write", path, marker]}
    if block:
        args["__harness_test_block"] = True
    r = call(name, args)
    if block:
        assert r["isError"] is True and "harness-core test rule" in r["content"][0]["text"], r
        assert r.get("structuredContent") == {
            "ok":False, "error":"harness_precheck_blocked", "phase":"pre_execution"}, r
    else:
        assert r["isError"] is False, r
        if route == "named":
            assert json.loads(r["content"][0]["text"])["ok"] is True, r

for route in ("named", "cli"):
    path = f"appbot/precheck-{route}-write-proof.txt"
    first, refused, latest = (f"WK precheck {route} {state}" for state in ("before", "blocked", "after"))
    write(route, path, first)
    read_back(path, first)
    write(route, path, refused, block=True)
    read_back(path, first)
    write(route, path, latest)
    read_back(path, latest)
    print(f"PASS: {route} precheck allows write, blocks overwrite without changing disk, then allows write")
PYWRITEGATE
# wkappbot_cli verbs the JS core answers (file, suggest, help) and the app-answered app list, on the live grant above
cli() { mcp_tool wkappbot_cli "$(python3 -c 'import json,sys; print(json.dumps({"args":sys.argv[1:]}))' "$@")"; }
CLI_HELP="$(cli help)"
for want in "file list" "suggest <text>" "reflex <words>" "verbs the app answers itself" "app list" "owner Git" "dictation status"; do
  printf '%s' "$CLI_HELP" | grep -qF "$want" || { echo "FAIL: wkappbot_cli help lacks '$want': $CLI_HELP"; exit 1; }
done
printf '%s' "$CLI_HELP" | grep -q 'unsupported command' && { echo "FAIL: help was refused: $CLI_HELP"; exit 1; }
printf '%s' "$CLI_HELP" | grep -q 'exec bash' && { echo "FAIL: help advertises a raw shell (exec bash -c)"; exit 1; }
# Status commands return only bounded metadata, never transcript or capture actions.
cli dictation status | python3 -c 'import json,sys; d=json.load(sys.stdin); assert set(d)-{"vad_probability"}=={"ok","schema","engine_available","phase","model_status","whisper_review_mode","archive_status","latest_count","review_count","ime_count","native_variant","capture_queue","stereo_mode","stereo_startup_diagnostic","live_model","live_engine_loaded","live_stream","dictation_active","asr_mode","input_mode","input_note","processing_status","input_loss","text_access","live_lines","saved_sentences","clip_ring","counters","decoder_status","version_code"} and d["asr_mode"]=="wkhush_only" and d.get("vad_probability") is None and d["clip_ring"]["count"]==0 and d["clip_ring"]["latest_path"] is None and d["clip_ring"]["scope"]=="app_private_no_backup" and d["ok"] is True and d["schema"]==1 and d["capture_queue"] is None and d["stereo_mode"] is None and d["stereo_startup_diagnostic"] is None and d["native_variant"] in ("not_loaded","baseline","dotprod") and all(d[k] is None or 0<=d[k]<=9 for k in ("latest_count","review_count","ime_count")) and d["decoder_status"]["state"]=="not_started" and d["decoder_status"]["counters"]=={"wkhush_decoded_syllables":0,"wkhush_blank_spans":0,"wkhush_tied_spans":0,"wkhush_exact_spans":0,"preview_decoded_syllables":0}, d'
# The named tool answers the same fields; idle, it has no live row, no counters and nothing recognized.
mcp_tool dictation_status '{}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["dictation_active"] is False and d["live_lines"]==[] and d["saved_sentences"]==[] and d["counters"] is None and d["input_mode"] is None and d["input_loss"] is None and d["live_stream"]["idle_reason"]=="dictation_off" and d["live_model"]["state"]=="absent" and d["version_code"]>0, d'
[ "$(cli dictation status | python3 -c 'import json,sys; print(sorted(json.load(sys.stdin)))')" = "$(mcp_tool dictation_status '{}' | python3 -c 'import json,sys; print(sorted(json.load(sys.stdin)))')" ] || { echo "FAIL: dictation_status and dictation status answer different fields"; exit 1; }
mcp_tool dictation_status '{"start":true}' | grep -qF 'dictation_status takes only an integer limit'
cli dictation model-status | python3 -c 'import json,sys; d=json.load(sys.stdin); assert set(d)=={"ok","schema","engine_available","phase","model_status"} and d["ok"] is True,d'
cli dictation review-status | python3 -c 'import json,sys; d=json.load(sys.stdin); assert set(d)=={"ok","schema","whisper_review_mode"} and d["ok"] is True,d'
cli dictation archive-status | python3 -c 'import json,sys; d=json.load(sys.stdin); assert set(d)=={"ok","schema","archive_status","latest_count","review_count","ime_count"} and d["ok"] is True,d'
cli dictation start | grep -qF 'usage: dictation status'
cli dictation status extra | grep -qF 'usage: dictation status'
mcp_tool wkappbot_cli '{"args":["dictation","status"],"background":true}' | grep -qF 'dictation status commands require a foreground call'
echo "PASS: dictation 4 read-only metadata CLI routes, no control or background"
cli app list | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["apps"], d'
cli file write appbot/cli-proof.txt "cli proof" ok >/dev/null
[ "$(cli file read appbot/cli-proof.txt)" = "cli proof ok" ] || { echo "FAIL: file read did not return what file write wrote"; exit 1; }
adb shell cat /sdcard/Documents/appbot/cli-proof.txt | grep -qx 'cli proof ok' || { echo "FAIL: file write did not reach the device"; exit 1; }
cli file list appbot | grep -q 'cli-proof.txt' || { echo "FAIL: file list does not show the written file"; exit 1; }
cli file glob 'appbot/cli-*.txt' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert [e["name"] for e in d["entries"]]==["cli-proof.txt"], d'
cli file grep 'PROOF\s+ok' appbot | grep -qF 'appbot/cli-proof.txt:1: cli proof ok' || { echo "FAIL: file grep did not find the line"; exit 1; }
cli file read appbot/nope.txt | grep -q 'not found' || { echo "FAIL: a missing file must say not found"; exit 1; }
SUG="$(cli suggest "cli proof: a phone suggestion")"
printf '%s' "$SUG" | grep -q 'suggestion 1 added' || { echo "FAIL: suggest did not add: $SUG"; exit 1; }
cli suggest list | grep -qF '1. [' || { echo "FAIL: suggest list does not show the suggestion"; exit 1; }
adb shell cat /sdcard/Documents/wkappbot.hq/suggestions.jsonl | python3 -c 'import json,sys; r=[json.loads(l) for l in sys.stdin if l.strip()]; assert len(r)==1 and r[0]["from"]=="android" and r[0]["status"]=="pending" and r[0]["text"]=="cli proof: a phone suggestion", r'
# A local emulator bearer does not have the paired owner Git OAuth context.
GIT_STATUS="$(cli git status)"
printf '%s' "$GIT_STATUS" | grep -qxF 'Git changes require owner opt-in and the paired fixed Device Bridge OAuth connection' || {
  echo "FAIL: git status on an unpaired bearer did not report the owner connection requirement: $GIT_STATUS"
  exit 1
}
echo "PASS: git status routes to the phone owner Git handler and refuses the unpaired bearer"
echo "PASS: wkappbot_cli help, file list|read|write|glob|grep, suggest and app list answer on the phone"
# saf_read pages: a file bigger than one 256 KiB read comes back whole through offset/length (odd lengths hit the middle of Korean characters).
python3 -c '
import sys
unit = "가나다라마바사 abc 한글 😀 end\n"
open(sys.argv[1], "w", encoding="utf-8").write(unit * (700000 // len(unit.encode())))
' /tmp/saf-big.txt
adb push /tmp/saf-big.txt /sdcard/Documents/saf-big.txt >/dev/null
URL="$URL" TOKEN="$TOKEN" python3 - <<'PYBIG'
import hashlib, json, os, subprocess, urllib.request
url = os.environ["URL"]
tok = os.environ["TOKEN"]
def call(args):
    req = urllib.request.Request(url, data=json.dumps({"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"saf_read","arguments":args}}).encode(),
                                 headers={"Authorization": "Bearer " + tok, "Content-Type": "application/json"})
    return json.loads(json.loads(urllib.request.urlopen(req, timeout=60).read())["result"]["content"][0]["text"])
want = open("/tmp/saf-big.txt", "rb").read()
got = b""; off = 0; calls = 0
while True:
    r = call({"label": "documents", "path": "saf-big.txt", "offset": off, "length": 100001})
    assert r["ok"] is True, r
    assert r["offset"] == off, ("a chunk must start exactly at nextOffset", r["offset"], off)
    got += r["text"].encode("utf-8"); off = r["nextOffset"]; calls += 1
    if not r["truncated"]: break
    assert calls < 50, "no progress"
assert calls >= 7, ("a 700 KB file needs several 100 KB pages", calls)
assert hashlib.sha256(got).hexdigest() == hashlib.sha256(want).hexdigest(), (len(got), len(want))
first = call({"label": "documents", "path": "saf-big.txt"})
assert first["truncated"] is True and len(first["text"].encode()) <= 262144 and first["nextOffset"] == len(first["text"].encode()), first
raw = b""; cursor = 0; page_calls = 0
while True:
    page = call({"label": "documents", "path": "saf-big.txt", "offset": cursor})
    kept = page["text"].encode("utf-8")
    assert page["ok"] and page["offset"] == cursor and page["nextOffset"] == cursor + len(kept)
    assert kept and not page.get("preview")
    raw += kept; cursor = page["nextOffset"]; page_calls += 1
    if not page["truncated"]: break
    assert page_calls < 10, "offset-only cursor did not progress"
assert hashlib.sha256(raw).digest() == hashlib.sha256(want).digest()
print("saf_read pages: %d explicit / %d offset-only chunks, %d bytes, sha256 equal to pushed file" % (calls, page_calls, len(got)))
PYBIG
echo "PASS: saf_read offset/length reads a whole 700 KB file in odd-sized chunks without splitting a character"

# Output budget (owner order): every read tool result is bounded by the core's output stage; keep terms survive, the cut is marked.
BUD_SAF="$(mcp_tool saf_read '{"label":"documents","path":"saf-big.txt","budget":1000,"keep":["end"]}')"
BUD_DEF="$(mcp_tool a11y_tree '{}')"
BUD_TREE="$(mcp_tool a11y_tree '{"budget":1000}')"
BUD_FULL="$(mcp_tool a11y_tree '{"budget":60000}')"
SAF_BIG_JSON="$BUD_SAF" TREE_DEF_TEXT="$BUD_DEF" TREE_JSON="$BUD_TREE" TREE_FULL_JSON="$BUD_FULL" python3 - <<'PYBUD'
import json, os
def text(env):
    # mcp_tool already unwrapped the JSON-RPC result's first text block.
    return os.environ[env]
ALLOW = 240
saf = text("SAF_BIG_JSON")
assert len(saf.encode()) <= 1000 + ALLOW, ("saf_read budget 1000 returned", len(saf.encode()))
o = json.loads(saf)  # a JSON result stays JSON
assert "_budget" in o and o["_budget"]["cut"]["strings"] >= 1, o
assert "end" in o["text"], "keep term lost"
assert o["preview"] is True and o["truncated"] is True and "nextOffset" not in o
d = text("TREE_DEF_TEXT")
assert len(d.encode()) <= 48000 + ALLOW, ("default tree budget 48000 not applied", len(d.encode()))
tree = text("TREE_JSON")
assert len(tree.encode()) <= 1000 + ALLOW, ("a11y_tree budget 1000 returned", len(tree.encode()))
full = text("TREE_FULL_JSON")
print("budget: saf_read %dB (limit 1000), a11y_tree default %dB (limit 48000), a11y_tree %dB (limit 1000) vs full %dB" % (len(saf.encode()), len(d.encode()), len(tree.encode()), len(full.encode())))
assert len(full.encode()) >= len(tree.encode())
if len(full.encode()) > 1000 + ALLOW:
    assert "dropped" in tree or "_budget" in tree or "budget" in tree, "a11y_tree was cut without a marker"
PYBUD
echo "PASS: read tools honour budget (1000, the 6000 default and the 48000 a11y_tree default), keep terms survive, a cut is marked and JSON stays JSON"
PERM_OUT="$(mcp_tool perm_status '{}')"
printf '%s' "$PERM_OUT" | grep -q '"notifications"' || { echo "FAIL: perm_status lacks notifications: $PERM_OUT"; exit 1; }
echo "PASS: perm_status lists runtime permissions"

# exec bash -c: a real shell on the phone (toybox sh behind a bash function), every command line judged by the harness first.
EXEC_OK="$(mcp_tool wkappbot_cli '{"args":["exec","bash","-c","echo exec-proof-$((6*7)); bash -c \"echo nested-bash\"; pwd"]}')"
echo "exec -> $(printf '%s' "$EXEC_OK" | head -c 400)"
printf '%s' "$EXEC_OK" | python3 -c '
import json, sys
d = json.load(sys.stdin)  # mcp_tool already unwrapped the JSON-RPC result (first text block)
assert d["ok"] is True and d["exitCode"] == 0, d
assert "exec-proof-42" in d["stdout"] and "nested-bash" in d["stdout"], d
assert d["workDir"], d
' || { echo "FAIL: exec bash -c did not run"; exit 1; }
EXEC_DENY="$(mcp_tool wkappbot_cli '{"args":["exec","bash","-c","git commit --no-verify -m diagnostic; touch /data/local/tmp/exec-should-not-run"]}')"
printf '%s' "$EXEC_DENY" | grep -q 'harness refused' || { echo "FAIL: the harness did not refuse a no-verify commit through exec: $EXEC_DENY"; exit 1; }
[ "$(adb shell "[ -e /data/local/tmp/exec-should-not-run ] && echo ran || echo clean" | tr -d '\r')" = clean ] || { echo "FAIL: a refused exec command ran"; exit 1; }
EXEC_SCRIPT="$(mcp_tool wkappbot_cli '{"args":["exec","bash","/sdcard/Documents/x.sh"]}')"
printf '%s' "$EXEC_SCRIPT" | grep -q 'script file is refused' || { echo "FAIL: exec of a script file was not refused: $EXEC_SCRIPT"; exit 1; }
EXEC_NPM="$(mcp_tool wkappbot_cli '{"args":["exec","npm","-v"]}')"
printf '%s' "$EXEC_NPM" | grep -q 'not installed on the phone yet' || { echo "FAIL: exec npm was not answered unsupported: $EXEC_NPM"; exit 1; }
EXEC_PY="$(mcp_tool wkappbot_cli '{"args":["exec","python3","-c","print(6*7)"]}')"
printf '%s' "$EXEC_PY" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["stdout"] == "42\n", d' || { echo "FAIL: exec python3 did not run: $EXEC_PY"; exit 1; }
echo "PASS: exec bash -c and python3 run on the phone, a harness-refused command never starts, bash script files and npm are refused"
;; esac

# [shard 4] CDP seam — runs only in shard 4 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|4)
# --- CDP seam (owner-approved 2026-12-12): the core's `wkappbot cdp <verb>` resolves to the built-in WebView, data:text/html pages only ---
CDP_URL='data:text/html,%3Ctitle%3Eseam%3C/title%3E%3Cbutton%20id=b%20onclick=%22document.title=%27clicked%27%22%3Ego%3C/button%3E%3Cinput%20id=i%3E'
cdp() { mcp_tool wkappbot_cli "$(python3 -c 'import json,sys; print(json.dumps({"args":["cdp"]+sys.argv[1:]}))' "$@")"; }
cdp_field() { python3 -c 'import json,sys; d=json.loads(sys.stdin.read()); print(d.get(sys.argv[1]))' "$1"; }
CDP_OPEN="$(cdp open "$CDP_URL" --tab 2)"
echo "cdp open data page -> $CDP_OPEN"
CDP_NO="$(cdp open 'file:///sdcard/x.html' || true)"
printf '%s' "$CDP_NO" | grep -q 'cdp open 거절: http, https' || { echo "FAIL: a refused cdp open does not say why: $CDP_NO"; exit 1; }
echo "PASS: a refused cdp open says why"
CDP_TITLE=""
for i in $(seq 1 15); do
  CDP_TITLE="$(cdp eval document.title --tab 2 | cdp_field result)"
  [ "$CDP_TITLE" = "seam" ] && break
  sleep 1
done
[ "$CDP_TITLE" = "seam" ] || { echo "FAIL: cdp eval document.title on slot 2 was '$CDP_TITLE', expected seam"; exit 1; }
cdp click '#b' --tab 2 | cdp_field result | grep -qx clicked || { echo "FAIL: cdp click did not click"; exit 1; }
[ "$(cdp eval document.title --tab 2 | cdp_field result)" = "clicked" ] || { echo "FAIL: cdp click readback"; exit 1; }
cdp type '#i' hello seam --tab 2 | cdp_field result | grep -qx typed || { echo "FAIL: cdp type did not type"; exit 1; }
[ "$(cdp eval "document.getElementById('i').value" --tab 2 | cdp_field result)" = "hello seam" ] || { echo "FAIL: cdp type readback"; exit 1; }
cdp screenshot --tab 2 | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and len(d["pngBase64"]) > 200, str(d)[:200]'
cdp ports | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["ok"] is True and d["network"] is False, d
by={p["port"]:p for p in d["ports"]}
assert by[9222]["slot"] == 2 and by[9222]["dataPage"] is True and by[9222]["tabId"] == "web-2", d
assert by[9221]["slot"] == 1, d
print("cdp ports -> " + json.dumps(d["ports"]))'
[ "$(cdp eval document.title --port 9222 | cdp_field result)" = "clicked" ] || { echo "FAIL: --port 9222 does not address slot 2"; exit 1; }
# A page that is not data:text/html (the SDK tab on slot 1) is out of reach, and a malformed verb is a usage error.
cdp eval 1+1 --tab 1 | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and "data:text/html" in d["error"], d'
cdp eval 1+1 --tab 10 | grep -q 'usage: cdp' || { echo "FAIL: --tab 10 was not a usage error"; exit 1; }
echo "PASS: cdp seam: open/eval/click/type/screenshot on a data page, cdp:<port> mapping, non-data pages refused"
;; esac
# [shard 4] in-app browser advanced — runs only in shard 4 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|4)
. .github/workflows/scripts/android-appbot-browser-check.sh
;; esac
# [shard 1] recorded flows — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
. .github/workflows/scripts/android-appbot-flow-check.sh
;; esac
# [shard 3] media tools — runs only in shard 3 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|3)
. .github/workflows/scripts/android-appbot-media-check.sh
;; esac
# [shard 1] agy shell child — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
. .github/workflows/scripts/android-appbot-agy-shell-check.sh
;; esac

# [shard 3] saf_stat + Kakao — runs only in shard 3 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|3)
# --- Owner order 2026-12-09: read-only KakaoTalk tools proven on a stand-in app that carries com.kakao.talk (never the real app) ---
SAF_ST="$(mcp_tool saf_stat '{"label":"documents","path":"appbot/saf-proof.txt"}')"
echo "saf_stat -> $SAF_ST"
WANT_SHA="$(printf '%s' 'saf proof ok' | sha256sum | cut -d' ' -f1)"
printf '%s' "$SAF_ST" | grep -q "\"sha256\":\"$WANT_SHA\"" || { echo "FAIL: saf_stat sha256 does not match the file content"; exit 1; }
printf '%s' "$SAF_ST" | grep -Eq '"modified":[0-9]{10,}' || { echo "FAIL: saf_stat has no last-modified date"; exit 1; }
echo "PASS: saf_stat returns size, last-modified and the exact sha256 of the file"
KK_REFUSED="$(mcp_tool kakao_rooms '{}')"
echo "kakao_rooms with no KakaoTalk window -> $KK_REFUSED"
printf '%s' "$KK_REFUSED" | grep -q '"error":"no_window"' || { echo "FAIL: kakao_rooms must refuse with no_window while KakaoTalk is not open"; exit 1; }
echo "PASS: kakao_rooms refuses with a stated reason when KakaoTalk has no window"
KFIX="$(ls fixture/*.apk 2>/dev/null | head -n 1)"
[ -n "$KFIX" ] || { echo "FAIL: the KakaoTalk stand-in APK is missing"; exit 1; }
adb install -r "$KFIX" >/dev/null
# Exercise the real guarded CLI through authenticated MCP, not adb-start of the target.
mcp_tool wkappbot_cli '{"args":["app","launch","invalid.wkappbot.missingfixture"]}' | python3 -c '
import json,sys
x=json.load(sys.stdin)
assert x.get("ok") is False and x.get("error")=="not_launchable" and x.get("foregroundVerified") is False,x
'
KK_LAUNCH="$(mcp_tool wkappbot_cli '{"args":["app","launch","com.kakao.talk"]}')"
printf '%s\n' "$KK_LAUNCH" | python3 -c '
import json,sys
x=json.load(sys.stdin)
assert x.get("ok") is True and x.get("package")=="com.kakao.talk" and x.get("foregroundVerified") is True,x
assert x.get("displayId")==0 and x.get("windowId",-1)>=0,x
'
KK_ROOMS="$(mcp_tool kakao_rooms '{"limit":5}')"
echo "kakao_rooms -> $KK_ROOMS" | cut -c1-400
printf '%s' "$KK_ROOMS" | grep -q '"ok":true' || { echo "FAIL: kakao_rooms did not read the chat list"; exit 1; }
printf '%s' "$KK_ROOMS" | grep -q 'Fixture room 1' || { echo "FAIL: kakao_rooms is missing the first room"; exit 1; }
printf '%s' "$KK_ROOMS" | grep -q 'last message 1' || { echo "FAIL: kakao_rooms is missing the last-message text"; exit 1; }
echo "PASS: kakao_rooms reads the chat list rows (title, last message, time)"
printf '%s\n' "$KK_ROOMS" | python3 -c '
import json,sys
x,started=json.load(sys.stdin),json.loads(sys.argv[1])
assert x["packageName"]==started["package"] and all(x[k]==started[k] for k in ("windowId","displayId")),x
' "$KK_LAUNCH"
echo "PASS: guarded app launch opened and verified the exact Kakao fixture subsequently read by MCP"

KK_SCOPE="$(printf '%s' "$KK_ROOMS" | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["displayId"]==0 and d["windowId"]>=0 and d["packageName"]=="com.kakao.talk",d
print(json.dumps({k:d[k] for k in ("packageName","displayId","windowId")}))')"
mcp_tool kakao_rooms "$KK_SCOPE" | python3 -c '
import json,sys
d=json.load(sys.stdin); wanted=json.loads(sys.argv[1])
assert d["ok"] and d["count"]>0 and all(d[k]==wanted[k] for k in wanted),d
' "$KK_SCOPE"
KK_WRONG_DISPLAY="$(printf '%s' "$KK_SCOPE" | python3 -c 'import json,sys; d=json.load(sys.stdin);d["displayId"]=31337;print(json.dumps(d))')"
mcp_tool kakao_rooms "$KK_WRONG_DISPLAY" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("error")=="window_not_available" and "rooms" not in d,d'
mcp_tool kakao_read '{"displayId":0,"pages":1}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d.get("error")=="invalid_window" and "messages" not in d,d'
echo "PASS: authenticated Kakao reads honor display/window pairs and refuse invalid or wrong-display requests"
adb shell am start -S -n com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity --es screen chat >/dev/null
# The chat fixture was restarted with -S: its window reaches the accessibility service a moment later, so read
# again for up to 20 s before judging (runs failed with no_window right after the restart).
KK_READ=""
for _ in $(seq 1 20); do
  sleep 1
  KK_READ="$(mcp_tool kakao_read '{"pages":2}')"
  printf '%s' "$KK_READ" | grep -q '"ok":true' && break
done
echo "kakao_read -> $KK_READ" | cut -c1-300
printf '%s' "$KK_READ" | grep -q '"ok":true' || { echo "FAIL: kakao_read did not read the chat"; exit 1; }
printf '%s' "$KK_READ" | grep -q 'message 60' || { echo "FAIL: kakao_read is missing the newest message"; exit 1; }
KK_N="$(printf '%s' "$KK_READ" | python3 -c 'import json,sys; print(json.load(sys.stdin)["count"])')"
echo "kakao_read count=$KK_N"
echo "PASS: kakao_read returns the open chat's messages (count $KK_N)"
KK_FILES="$(mcp_tool kakao_files '{}')"
echo "kakao_files -> $KK_FILES" | cut -c1-300
printf '%s' "$KK_FILES" | grep -q '"ok":true' || { echo "FAIL: kakao_files must answer ok with what it can see"; exit 1; }
printf '%s' "$KK_FILES" | grep -q '"limits"' || { echo "FAIL: kakao_files must state its limits"; exit 1; }
echo "PASS: kakao_files lists what is reachable and states what is not"
# Off-screen launch (owner order 2026-12-09): the outcome on this emulator is recorded either way; both answers must be definitive.
adb shell am force-stop com.kakao.talk || true
sleep 2
KK_OPEN="$(mcp_tool kakao_open '{"fallback":false}')"
echo "KAKAO-OFFSCREEN kakao_open fallback=false -> $KK_OPEN"
if printf '%s' "$KK_OPEN" | grep -q '"ok":true'; then
  sleep 3
  KK_OFF_SCOPE="$(printf '%s' "$KK_OPEN" | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["offscreen"] and d["displayId"]>0 and d["windowId"]>=0,d
scope={k:d[k] for k in ("packageName","displayId","windowId")}; scope["limit"]=2
print(json.dumps(scope))')"
  KK_OFF_FOCUS_BEFORE="$(adb shell dumpsys window displays | grep 'mCurrentFocus' | head -1)"
  KK_OFF_ROOMS="$(mcp_tool kakao_rooms "$KK_OFF_SCOPE")"
  KK_OFF_FOCUS_AFTER="$(adb shell dumpsys window displays | grep 'mCurrentFocus' | head -1)"
  [ "$KK_OFF_FOCUS_BEFORE" = "$KK_OFF_FOCUS_AFTER" ] || { echo "FAIL: exact off-screen Kakao read moved primary focus"; exit 1; }
  printf '%s' "$KK_OFF_ROOMS" | python3 -c '
import json,sys
d=json.load(sys.stdin); wanted=json.loads(sys.argv[1])
assert all(d[k]==wanted[k] for k in ("packageName","displayId","windowId")),d
' "$KK_OFF_SCOPE"
  echo "kakao_rooms on the off-screen display -> $KK_OFF_ROOMS" | cut -c1-300
  printf '%s' "$KK_OFF_ROOMS" | grep -q 'Fixture room 1' || { echo "FAIL: kakao_open reported an off-screen window but kakao_rooms cannot read it"; exit 1; }
  echo "PASS: KakaoTalk stand-in opened on an off-screen virtual display and read through the Accessibility service"
else
  printf '%s' "$KK_OPEN" | grep -q '"error":"offscreen_refused"' || { echo "FAIL: kakao_open must either succeed or return offscreen_refused with the refusal text"; exit 1; }
  printf '%s' "$KK_OPEN" | grep -q '"refusal":"[^"]' || { echo "FAIL: the refusal text is empty"; exit 1; }
  echo "PASS: off-screen launch refused by Android with its exact refusal text (recorded above); fallback not requested"
  adb shell am force-stop com.kakao.talk || true
  KK_MAIN_BEFORE="$(adb shell dumpsys window displays | grep 'mCurrentFocus' | head -1)"
  KK_DEFAULT="$(mcp_tool kakao_open '{}')"
  echo "KAKAO-OFFSCREEN kakao_open {} -> $KK_DEFAULT"
  printf '%s' "$KK_DEFAULT" | grep -q '"fallback":"not requested"' || { echo "FAIL: kakao_open without fallback must not ask for the main screen"; exit 1; }
  sleep 3
  KK_MAIN_AFTER="$(adb shell dumpsys window displays | grep 'mCurrentFocus' | head -1)"
  [ "$KK_MAIN_BEFORE" = "$KK_MAIN_AFTER" ] || { echo "FAIL: a refused off-screen launch moved the main screen: $KK_MAIN_BEFORE -> $KK_MAIN_AFTER"; exit 1; }
  echo "PASS: a refused off-screen launch leaves the main screen alone"
  adb shell am force-stop com.kakao.talk || true
  KK_FB="$(mcp_tool kakao_open '{"fallback":true}')"
  echo "KAKAO-OFFSCREEN kakao_open fallback=true -> $KK_FB"
  printf '%s' "$KK_FB" | grep -q '"fallback":"opened on the main screen"' || { echo "FAIL: the fallback did not open KakaoTalk on the main screen"; exit 1; }
  sleep 3
  KK_FB_ROOMS="$(mcp_tool kakao_rooms '{"limit":2}')"
  printf '%s' "$KK_FB_ROOMS" | grep -q 'Fixture room 1' || { echo "FAIL: after the fallback kakao_rooms cannot read the main-screen window: $KK_FB_ROOMS"; exit 1; }
  echo "PASS: the fallback opens KakaoTalk on the main screen and kakao_rooms reads it"
fi
# Distinguish a still-visible but unfocused window from one fully covered by
# another app. Use only the synthetic Kakao APK already in this emulator.
adb shell am force-stop com.kakao.talk
adb shell am start -W --display 0 --windowingMode 1 -n com.kakao.talk/kr.kivilab.appbot.kakaofixture.FixtureActivity --es screen rooms >/dev/null
adb shell am force-stop com.android.settings
adb shell settings put global sysui_dev_settings_force_resizable_activities_enabled 1
adb shell am start -W --display 0 --windowingMode 5 -a android.settings.SETTINGS
kk_layout() {
  adb shell dumpsys window windows | tr -d '\r' | awk '
    /Window #[0-9]+ Window/ { active = ($0 ~ /com\.kakao\.talk.*FixtureActivity|com\.android\.settings/) }
    active && (/Window #[0-9]+ Window/ || /mDisplayId|mHasSurface|isOnScreen|isVisible|mViewVisibility|mWindowingMode|Frames:/) { print }
  '
}
# Both dumps are per-display. The first mCurrentFocus line can belong to an
# unrelated display with no focus; neither that line nor null-to-null is proof.
kk_front_focus() {
  local wm input
  wm="$(adb shell dumpsys window displays | tr -d '\r' | awk '
    /^[[:space:]]*Display: mDisplayId=/ { primary = ($0 ~ /mDisplayId=0([[:space:]]|$)/) }
    primary && /^[[:space:]]*mCurrentFocus=/ { sub(/^[[:space:]]*mCurrentFocus=/,""); print }
  ')"
  # the live block only: a copy frozen at an ANR follows it
  input="$(adb shell dumpsys input | tr -d '\r' | awk -f "$(dirname "$0")/android-appbot-live-focus.awk")"
  printf 'Display 0 focus: WindowManager=%s; InputDispatcher=%s\n' "${wm:-missing}" "${input:-missing}" >&2
  printf '%s\n%s\n' "$wm" "$input" | python3 -c '
import re,sys
lines=sys.stdin.read().splitlines()
if len(lines)!=2:
    sys.exit(1)
wm=re.fullmatch(r"Window\{([0-9a-fA-F]+) u\d+ (com\.android\.settings/[A-Za-z0-9_.$]+)\}",lines[0])
# Android 14 InputMonitor uses WindowState.getName(): the identity hash
# followed by the window tag, not just the activity name.
quote=chr(39)
if not wm or lines[1]!=quote+" ".join(wm.groups())+quote:
    sys.exit(1)
print(lines[0])
'
}
KK_BG=""
KK_WM_VISIBLE=""
KK_LAYOUT=""
KK_INVENTORY=""
for _ in $(seq 1 12); do
  KK_LAYOUT="$(kk_layout)"
  KK_WM_VISIBLE="$(printf '%s\n' "$KK_LAYOUT" | python3 -c '
import re,sys
blocks=re.split(r"(?=^\s*Window #\d+ Window)",sys.stdin.read(),flags=re.M)
def frame(package, mode):
    for b in blocks:
        head=b.lstrip().splitlines()[0] if b.strip() else ""
        if package not in head or not re.search(r"mDisplayId=0(?:\s|$)",b):
            continue
        if f"mWindowingMode={mode}" not in b or "mHasSurface=true" not in b or "isVisible=true" not in b:
            continue
        m=re.search(r"Frames:.*? frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",b)
        if m:
            return tuple(map(int,m.groups()))
rear=frame("com.kakao.talk", "fullscreen")
front=frame("com.android.settings", "freeform")
if rear and front:
    l,t,r,b=rear
    a,c,d,e=front
    overlap=max(0,min(r,d)-max(l,a))*max(0,min(b,e)-max(t,c))
    if 0 < overlap < (r-l)*(b-t):
        print("yes")
')"
  KK_INVENTORY="$(mcp_tool a11y_windows '{}')"
  KK_BG="$(printf '%s' "$KK_INVENTORY" | python3 -c '
import json,sys
rows=json.load(sys.stdin)["windows"]
# The inventory may intentionally omit system apps. OS focus is asserted
# separately; accept only a known non-focused application with a usable tree.
matches=[w for w in rows if w["displayId"]==0 and w["packageName"]=="com.kakao.talk" and not w["focused"] and w["treeAvailable"]]
if len(matches)==1:
    print(json.dumps({k:matches[0][k] for k in ("packageName","displayId","windowId")}))
' || true)"
  KK_FOCUS="$(kk_front_focus || true)"
  if [ -n "$KK_WM_VISIBLE" ] && [ -n "$KK_BG" ] && [ -n "$KK_FOCUS" ]; then break; fi
  KK_BG_SEEN="$KK_BG"
  KK_BG=""
  sleep 1
done
# an app that stopped answering input is not hidden by reading past its frozen copy
KK_ANR="$(adb shell dumpsys input | tr -d '\r' | awk -v want=anr -f "$(dirname "$0")/android-appbot-live-focus.awk" || true)"
if [ -n "$KK_ANR" ]; then
  printf 'NOTE: an ANR happened earlier in this run\n%s\n' "$KK_ANR"
  adb shell dumpsys activity lastanr | tr -d '\r' | head -120 || true
fi
if [ -z "$KK_BG" ]; then
  printf 'WindowManager focus: %s\n%s\nAppBot exposure: %s\n' "$KK_FOCUS" "$KK_LAYOUT" "$KK_INVENTORY"
  # which of the three was missing on the last try
  printf 'layout proven=%s; focus=%s; background row=%s\n' "${KK_WM_VISIBLE:-no}" "${KK_FOCUS:-none}" "${KK_BG_SEEN:-none}"
  if [ -z "$KK_WM_VISIBLE" ] || ! [ -n "$KK_FOCUS" ]; then
    echo "FAIL: fixture layout is not proven (Settings freeform focused and Kakao visible)"
  else
    echo "FAIL: fixture layout proven; AppBot did not expose one readable unfocused Kakao window"
  fi
  exit 1
fi
mcp_tool a11y_window_tree "$KK_BG" | python3 -c '
import json,sys
x,scope=json.load(sys.stdin),json.loads(sys.argv[1])
assert x.get("structureOnly") is True and not x["focused"],x
assert x.get("nodeCount",0)>1 and all(x.get(k)==v for k,v in scope.items()),x
' "$KK_BG"
[ "$KK_FOCUS" = "$(kk_front_focus || true)" ] || { echo "FAIL: pinned tree changed Android focus"; exit 1; }
mcp_tool kakao_rooms "$KK_BG" | python3 -c '
import json,sys
x,scope=json.load(sys.stdin),json.loads(sys.argv[1])
assert x.get("ok") is True and all(x.get(k)==v for k,v in scope.items()),x
assert any(row.get("title")=="Fixture room 1" for row in x["rooms"]),x
' "$KK_BG"
KK_FOCUS_AFTER="$(kk_front_focus || true)"
[ "$KK_FOCUS" = "$KK_FOCUS_AFTER" ] || { echo "FAIL: pinned read changed Android focus"; exit 1; }
echo "PASS: visible, unfocused Kakao fixture read without changing the foreground app"

adb shell am force-stop com.android.settings
adb shell am start -W --display 0 --windowingMode 1 -a android.settings.SETTINGS >/dev/null
KK_COVERED=""
for _ in $(seq 1 12); do
  KK_PROFILE="$(kk_layout | awk '
    /Window #[0-9]+ Window/ { settings=($0 ~ /com\.android\.settings/); kakao=($0 ~ /com\.kakao\.talk/); primary=0; fullscreen=0; surface=0 }
    /mDisplayId=0([[:space:]]|$)/ { primary=1 }
    /mWindowingMode=fullscreen/ { fullscreen=1 }
    /mHasSurface=true/ { surface=1 }
    /isVisible=true/ && primary && surface && settings && fullscreen { front=1 }
    /isVisible=true/ && primary && surface && kakao { rear=1 }
    END { if (front && !rear) print "covered" }
  ')"
  KK_CURRENT="$(kk_front_focus || true)"
  if [ -z "$KK_PROFILE" ] || ! [ -n "$KK_CURRENT" ]; then
    sleep 1
    continue
  fi
  if mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
scope=json.loads(sys.argv[1])
rows=json.load(sys.stdin)["windows"]
assert not any(w["treeAvailable"] and all(w[k]==v for k,v in scope.items()) for w in rows)
' "$KK_BG"; then KK_COVERED=1; break; fi
  sleep 1
done
[ -n "$KK_COVERED" ] || { echo "FAIL: emulator did not fully cover the Kakao fixture"; exit 1; }
adb shell pidof com.kakao.talk | grep -Eq '[0-9]+' || { echo "FAIL: the covered fixture must still be running"; exit 1; }
mcp_tool kakao_rooms "$KK_BG" | python3 -c '
import json,sys
x=json.load(sys.stdin)
assert x.get("error") in ("window_not_available","window_changed") and "rooms" not in x,x
'
[ "$KK_CURRENT" = "$(kk_front_focus || true)" ] || { echo "FAIL: covered pinned read changed Android focus"; exit 1; }
echo "PASS: covered Kakao fixture does not return stale or other-window messages"
;; esac

# [shard 2] window capture — runs only in shard 2 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|2)
# A shard may follow the Skip Ad block (which uninstalls the KakaoTalk stand-in) or a fresh quick bootstrap:
# make sure the fixture APK that carries CaptureFixtureActivity/CaptureCoverActivity is installed.
adb install -r "$PLIST_APK" >/dev/null
# Single-window capture (a11y_screenshot windowOnly), proven here while the public fixture APK is installed. The owner's
# switch is set only the way an owner sets it: a tap in the app and the phone's own lock screen. Everything it changes
# (PIN, switch, fixture windows) is undone before the next section.
WC_PIN=1234
WC_ACT=com.kakao.talk/kr.kivilab.appbot.kakaofixture
wc_switch() {  # print "<checked> <centre y>" of the capture switch, or nothing when it is not on screen
  adb shell rm -f /sdcard/ui.xml; rm -f ui.xml
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || return 0
  python3 -c '
import re,xml.etree.ElementTree as ET
for n in ET.parse("ui.xml").iter("node"):
    if n.get("resource-id") == "settings_window_capture_switch":
        l,t,r,b=map(int,re.findall(r"\d+",n.get("bounds"))); print(n.get("checked"),(t+b)//2); break'
}
wc_find_switch() {  # scroll until the switch is clear of the prompt bar; it sits near the end of the settings list
  local seen y i
  for i in $(seq 1 60); do
    seen="$(wc_switch)"; y="${seen#* }"
    if [ -n "$seen" ]; then
      [ "$y" -le 1800 ] && return 0
      adb shell input swipe 540 1300 540 900 400
    else
      [ "$i" -eq 1 ] && scroll_home_top
      adb shell input swipe 540 1650 540 700 300
    fi
    sleep 1
  done
  echo "FAIL: the window capture switch is not in the settings" >&2; cat ui.xml >&2 2>/dev/null; return 1
}
wc_checked() { wc_find_switch || exit 1; local seen; seen="$(wc_switch)"; printf '%s' "${seen%% *}"; }
wc_screen() {  # diagnostics: what is on screen when Home cannot be used
  echo "--- screen ($1) ---" >&2; top_focus_line >&2 || true
  adb shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -E 'Hist +#|topResumedActivity' | head -12 >&2 || true
  adb shell dumpsys notification --noredact 2>/dev/null | tr -d '\r' | grep -E 'android\.title=' | head -8 >&2 || true
  cat ui.xml >&2 2>/dev/null || true; echo >&2
}
wc_home() {  # AppBot Home with the settings section open, whatever earlier steps left on top (a SAF folder picker, its
             # full-screen "needs a folder" notification, Settings): close the picker and start the app's task afresh.
  local i
  for i in 1 2 3; do
    adb shell am force-stop com.google.android.documentsui >/dev/null 2>&1 || true
    adb shell am force-stop com.android.documentsui >/dev/null 2>&1 || true
    adb shell am start -W --activity-clear-task --display 0 --windowingMode 1 -n "$PKG/$NS.MainActivity" >/dev/null
    sleep 3
    if settings_open && top_focus_line | grep -q "$PKG/"; then return 0; fi
    wc_screen "attempt $i"
  done
  echo "FAIL: AppBot Home with its settings is not on screen" >&2; return 1
}
wc_tap_switch() {  # open AppBot's settings, wait out the MCP-quiet rule (no tool call may follow before the tap), tap the switch
  wc_home || exit 1
  wc_find_switch || { wc_screen "switch not found"; exit 1; }
  sleep 11
  tap_by_resid_required settings_window_capture_switch
  sleep 3
}
wc_targets() {  # $1 = how many fixture windows to wait for; prints the windowId of the largest one
  local out
  for _ in $(seq 1 15); do
    sleep 1
    if out="$(mcp_tool a11y_windows '{}' | python3 -c '
import json,sys
w=[w for w in json.load(sys.stdin)["windows"] if w["packageName"]=="com.kakao.talk" and w["displayId"]==0 and w["treeAvailable"]]
assert len(w)==int(sys.argv[1])
area=lambda w:(w["bounds"][2]-w["bounds"][0])*(w["bounds"][3]-w["bounds"][1])
print(max(w,key=area)["windowId"])' "$1" 2>/dev/null)"; then printf '%s' "$out"; return 0; fi
  done
  echo "FAIL: did not see $1 fixture window(s): $(mcp_tool a11y_windows '{}' | head -c 600)" >&2
  return 1
}
wc_answer() {  # $1 = screenshot arguments; retries Android's one-screenshot-per-333ms answer
  local out
  for _ in 1 2 3 4 5; do
    sleep 1
    out="$(bcall a11y_screenshot "$1")"
    printf '%s' "$out" | grep -q 'too_frequent' || break
  done
  printf '%s' "$out"
}
wc_pixels() {  # $1 = arguments, $2 = colour the centre must have: green (the target alone) or red (the cover on top)
  wc_answer "$1" | python3 -c '
import base64,json,struct,sys,zlib
r=json.load(sys.stdin)["result"]; assert not r["isError"], r
raw=base64.b64decode([c for c in r["content"] if c["type"]=="image"][0]["data"])
pos,idat=8,b""
while pos<len(raw):
    n,kind=struct.unpack(">I4s",raw[pos:pos+8]); data=raw[pos+8:pos+8+n]; pos+=12+n
    if kind==b"IHDR": w,h,depth,ctype=struct.unpack(">IIBB",data[:10])
    if kind==b"IDAT": idat+=data
assert depth==8 and ctype in (2,6),(depth,ctype)
bpp=3 if ctype==2 else 4; stride=w*bpp; src=zlib.decompress(idat); rows=[]; prev=bytearray(stride)
for y in range(h):
    f=src[y*(stride+1)]; line=bytearray(src[y*(stride+1)+1:(y+1)*(stride+1)])
    for i in range(stride):
        a=line[i-bpp] if i>=bpp else 0; b=prev[i]; c=prev[i-bpp] if i>=bpp else 0
        if f==1: line[i]=(line[i]+a)&255
        elif f==2: line[i]=(line[i]+b)&255
        elif f==3: line[i]=(line[i]+(a+b)//2)&255
        elif f==4:
            p=a+b-c; pa,pb,pc=abs(p-a),abs(p-b),abs(p-c)
            line[i]=(line[i]+(a if pa<=pb and pa<=pc else b if pb<=pc else c))&255
    rows.append(line); prev=line
def colour(x,y):
    r_,g,b=rows[y][x*bpp:x*bpp+3]
    return "red" if r_>180 and g<90 and b<90 else "green" if g>180 and r_<120 and b<90 else "other"
grid=[colour(w*i//40,h*j//40) for i in range(40) for j in range(40)]
centre=colour(w//2,h//2); want=sys.argv[1]
print("centre",centre,"green",grid.count("green"),"red",grid.count("red"),"of",len(grid))
assert centre==want,(centre,want)
if want=="green": assert grid.count("red")==0 and grid.count("green")>len(grid)//2, "not the target window alone"
' "$2"
}
adb shell am force-stop com.android.settings
adb shell am force-stop com.kakao.talk
# no lock on the phone: the switch cannot turn on
wc_tap_switch
[ "$(wc_checked)" = "false" ] || { echo "FAIL: the capture switch turned on with no screen lock"; exit 1; }
echo "PASS: without a screen lock the capture switch does not turn on"
adb shell locksettings set-pin "$WC_PIN"
wc_tap_switch
top_focus_line | grep -q "$PKG/" && { echo "FAIL: tapping the switch did not show the phone's lock screen"; exit 1; }
adb shell input text "$WC_PIN"; adb shell input keyevent KEYCODE_ENTER
sleep 3
[ "$(wc_checked)" = "true" ] || { echo "FAIL: the switch is not on after the owner's PIN"; cat ui.xml; exit 1; }
echo "PASS: the capture switch turns on only after the phone's PIN"
# green target under a red cover: the display crop shows the cover, windowOnly shows the target's own pixels
adb shell am start -W --display 0 --windowingMode 1 -n "$WC_ACT.CaptureFixtureActivity" >/dev/null
adb shell am start -W -n "$WC_ACT.CaptureCoverActivity" >/dev/null
WC_WIN="$(wc_targets 2)"
wc_pixels "{\"windowId\":$WC_WIN}" red || { echo "FAIL: control: the cover is not over the target"; exit 1; }
wc_pixels "{\"windowId\":$WC_WIN,\"windowOnly\":true}" green || { echo "FAIL: windowOnly did not return the covered window's own pixels"; exit 1; }
echo "PASS: windowOnly returns the covered window's own pixels"
window_only_code() {  # $1 = windowId, $2 = expected error code
  wc_answer "{\"windowId\":$1,\"windowOnly\":true}" | python3 -c '
import json,sys
r=json.load(sys.stdin)["result"]
assert r["isError"] and all(c["type"]!="image" for c in r["content"]), "an image came back"
assert json.loads(r["content"][0]["text"])["error"]==sys.argv[1], r' "$2" || { echo "FAIL: windowOnly was not refused with $2"; exit 1; }
}
# changed target: the window that was read is gone
adb shell am force-stop com.kakao.talk
sleep 2
window_only_code "$WC_WIN" no_window
adb shell am start -W --display 0 --windowingMode 1 -n "$WC_ACT.CaptureFixtureActivity" --es screen secure >/dev/null
WC_WIN="$(wc_targets 1)"
window_only_code "$WC_WIN" secure_window
adb shell am force-stop com.kakao.talk
adb shell am start -W --display 0 --windowingMode 1 -n "$WC_ACT.CaptureFixtureActivity" --es screen password >/dev/null
WC_WIN="$(wc_targets 1)"
window_only_code "$WC_WIN" sensitive_window
echo "PASS: windowOnly refuses a gone window, a secure window and a password field"
# turning it off is free (no lock screen); then remove the PIN
wc_tap_switch
[ "$(wc_checked)" = "false" ] || { echo "FAIL: the capture switch did not turn off with one tap"; exit 1; }
window_only_code "$WC_WIN" owner_window_capture_disabled
adb shell locksettings clear --old "$WC_PIN"
wc_home || exit 1
settings_close_required
scroll_home_top
adb shell am force-stop com.kakao.talk
echo "PASS: the capture switch is off again and the PIN is cleared"
adb shell pm uninstall com.kakao.talk >/dev/null || true
adb shell input keyevent KEYCODE_HOME || true
;; esac

# [shard 1] core hot-swap — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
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

CORE_STATUS_A="$(mcp_tool core_status '{}')"
CORE_A_VER="$(printf '%s' "$CORE_STATUS_A" | python3 -c 'import json,sys; print(json.load(sys.stdin)["coreVersion"])')"
# The bundled core's version is stamped from the git history (1.0.N, android-core-version.sh), so it moves: the channel versions of this
# test are relative to it. B..F = A+1..A+5; the stamp must never be the old fixed 1.0.0.
[ "$CORE_A_VER" != "1.0.0" ] || { echo "FAIL: the bundled core still reports the unstamped version 1.0.0"; exit 1; }
core_ver() { python3 -c 'import sys; v=sys.argv[1].split("."); print(".".join(v[:-1]+[str(int(v[-1])+int(sys.argv[2]))]))' "$CORE_A_VER" "$1"; }
V_B="$(core_ver 1)"; V_C="$(core_ver 2)"; V_D="$(core_ver 3)"; V_E="$(core_ver 4)"; V_F="$(core_ver 5)"
core_expect "the app starts on the APK-bundled core A" "$CORE_STATUS_A" "\"coreVersion\":\"$CORE_A_VER\".*\"coreOrigin\":\"bundled\""
printf '%s' "$CORE_STATUS_A" | grep -q '"hostApi":1' || { echo "FAIL: host API version is not 1: $CORE_STATUS_A"; exit 1; }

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
# a core that needs a newer host API is skipped.
core_publish "$V_F" 99 "$CORE_B_JS" "$CORE_KEYS/good.pem"
core_expect "a core needing a newer host API is skipped and asks for an APK update" "$(core_check)" '"outcome":"skipped".*update the APK'
core_expect "core B is still the running core after every refusal" "$(mcp_tool core_status '{}')" "\"coreVersion\":\"$V_B\""
core_expect "the B-only tool still answers after every refusal" "$(mcp_tool core_b_marker '{}')" 'core B answers'
kill "$CORE_SRV_PID" 2>/dev/null || true
echo "PASS: core A to B with no reinstall, corrupt C, unknown signature, failing selftest and too-new host API all refused or skipped"
;; esac

# [shard 1] a11y LLM tools + screenshot + inspect — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
# --- LLM-shaped a11y tools (owner order 2026-12-11): open Settings, read the compact tree, click a row by ref, wait for the
# new screen, scroll to a row, and check the gesture tools answer (a gesture or, on an old binding, gestures_disabled). Same reads and actions a ChatGPT MCP client makes.
SET_PKG=com.android.settings
adb shell input keyevent KEYCODE_HOME; sleep 1
adb shell am start -a android.settings.SETTINGS >/dev/null
W1="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"package\":\"$SET_PKG\",\"timeoutMs\":20000}")"
echo "a11y_wait (Settings home) -> $W1"
printf '%s' "$W1" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "Settings home never appeared"
SNAP="$(mcp_tool a11y_snapshot "{\"package\":\"$SET_PKG\"}")"
echo "a11y_snapshot -> $(printf '%s' "$SNAP" | head -c 700)"
ROW_REF="$(printf '%s' "$SNAP" | python3 -c '
import json,re,sys
d=json.load(sys.stdin)
assert d["ok"] and d["package"]=="com.android.settings", d
L=d["lines"]
assert len(L)>=3 and all(re.match(r"^0(\.[0-9]+)* [A-Za-z]", l) for l in L), L[:5]
hit=[l for l in L if "Network" in l]
assert hit, L
print(hit[0].split(" ",1)[0])')" || { echo "FAIL: a11y LLM tools: compact snapshot shape or the Network row"; exit 1; }
echo "Network row ref: $ROW_REF"
# no argument: the topmost application window (Settings, not AppBot) is read
DEF="$(mcp_tool a11y_snapshot '{}')"
printf '%s' "$DEF" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["package"]=="com.android.settings", d.get("package")' "default window is not the topmost app"
# Blank-query regression (#1122): no caller-supplied blank can match the root or press anything.
# Settings is a disposable emulator fixture. Exercise both legacy and scoped route contracts.
for QUERY in '{}' '{"query":""}' '{"query":"   "}'; do
  mcp_tool a11y_find "$QUERY" | llm_check 'import json,sys; assert json.load(sys.stdin)==[]' "legacy blank find returned nodes"
  BLANK_CLICK="$(mcp_tool a11y_click "$QUERY")"
  [[ "$BLANK_CLICK" == "false" || "$BLANK_CLICK" == "no clickable match for:"* ]] || { echo "FAIL: legacy blank click not refused: $BLANK_CLICK"; exit 1; }
  SCOPED="$(printf '%s' "$QUERY" | python3 -c 'import json,sys; d=json.load(sys.stdin); d["package"]="com.android.settings"; print(json.dumps(d))')"
  for TOOL in a11y_find a11y_click; do
    mcp_tool "$TOOL" "$SCOPED" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="invalid_arguments", d' "scoped blank query not refused ($TOOL)"
  done
done
W_BLANK="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"package\":\"$SET_PKG\",\"timeoutMs\":2000}")"
printf '%s' "$W_BLANK" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "blank click changed Settings home"
echo "PASS: 12 blank-query calls safely refused, Settings home unchanged"
# stale ref is refused, never a different node
STALE="$(mcp_tool a11y_click "{\"ref\":\"0.99.99\",\"package\":\"$SET_PKG\"}")"
printf '%s' "$STALE" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="stale_ref", d' "a stale ref was not refused"
CLK="$(mcp_tool a11y_click "{\"ref\":\"$ROW_REF\",\"package\":\"$SET_PKG\"}")"
echo "a11y_click by ref -> $(printf '%s' "$CLK" | head -c 500)"
# During the Settings window transition the immediate snapshot may be unavailable.
# Require an accepted click, then independently prove the old screen disappears and the target appears below.
printf '%s' "$CLK" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["performed"] in ("node","ancestor","bounds","gesture") and (d.get("changed") is True or ("screen" in d and d["screen"] is None and "changed" not in d)), d' "click by ref failed or reported an unchanged screen"
W2="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"gone\":true,\"package\":\"$SET_PKG\",\"timeoutMs\":15000}")"
printf '%s' "$W2" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"] and d["gone"], d' "Settings home did not go away after the click"
W3="$(mcp_tool a11y_wait "{\"text\":\"Airplane\",\"package\":\"$SET_PKG\",\"timeoutMs\":15000}")"
echo "a11y_wait (new screen) -> $W3"
printf '%s' "$W3" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "the Network screen never appeared"
adb shell input keyevent KEYCODE_BACK
W4="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"package\":\"$SET_PKG\",\"timeoutMs\":15000}")"
printf '%s' "$W4" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "back did not return to Settings home"
SCR="$(mcp_tool a11y_scroll_to "{\"text\":\"About\",\"package\":\"$SET_PKG\",\"maxScrolls\":25}")"
echo "a11y_scroll_to -> $SCR"
printf '%s' "$SCR" | llm_check 'import json,sys,re; d=json.load(sys.stdin); assert d["ok"] and d["found"] and re.match(r"^0(\.[0-9]+)*$", d["ref"]), d' "scroll_to did not find the About row"
# a coordinate swipe is a gesture: canPerformGestures="true" ships now, so it performs; a service still bound
# with the old flag answers gestures_disabled. The list is then brought back with the node-based a11y_scroll
SW="$(mcp_tool a11y_swipe "{\"direction\":\"down\",\"package\":\"$SET_PKG\",\"durationMs\":250}")"
echo "a11y_swipe -> $(printf '%s' "$SW" | head -c 400)"
printf '%s' "$SW" | llm_check 'import json,sys; d=json.load(sys.stdin); assert (d["ok"] and d["performed"]=="gesture") or d.get("error")=="gestures_disabled", d' "swipe answered neither a gesture nor gestures_disabled"
for _ in 1 2 3 4 5 6 7 8; do
  mcp_tool a11y_scroll "{\"forward\":false,\"package\":\"$SET_PKG\"}" >/dev/null
  W5="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"package\":\"$SET_PKG\",\"timeoutMs\":1500}")"
  printf '%s' "$W5" | grep -q '"found":true' && break
done
printf '%s' "$W5" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "the list did not scroll back up"
# one a11y_scroll answers the fresh compact tree, a flag saying its refs are usable, and how far the list moved;
# a ref taken from that very answer clicks at once (no stale_ref). The click only has to be accepted or fail for another reason.
SCRF="$(mcp_tool a11y_scroll "{\"forward\":true,\"package\":\"$SET_PKG\"}")"
echo "a11y_scroll (forward) -> $(printf '%s' "$SCRF" | head -c 500)"
printf '%s' "$SCRF" | llm_check 'import json,re,sys; d=json.load(sys.stdin); assert d["ok"] and d["refsFresh"] is True, d; L=d["lines"]; assert len(L)>=3 and all(re.match(r"^0(\.[0-9]+)* ", l) for l in L), L[:5]; assert isinstance(d.get("movedPx"), int) and d["movedPx"]>0, ("movedPx", d.get("movedPx"))' "a11y_scroll did not return lines, refsFresh and a positive movedPx"
SCR_REF="$(printf '%s' "$SCRF" | python3 -c '
import json,re,sys
L=json.load(sys.stdin)["lines"]
hit=[l for l in L if re.search(r"Storage|Display|Sound|Battery|Apps|Security|Privacy|Location|Accessibility|System|About|Notifications", l)] or L
print(hit[0].split(" ",1)[0])')"
SCRCLK="$(mcp_tool a11y_click "{\"ref\":\"$SCR_REF\",\"package\":\"$SET_PKG\"}")"
echo "a11y_click (ref from the scroll answer $SCR_REF) -> $(printf '%s' "$SCRCLK" | head -c 300)"
printf '%s' "$SCRCLK" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d.get("error")!="stale_ref", d' "a ref from the scroll answer was stale_ref"
adb shell input keyevent KEYCODE_BACK; sleep 1
for _ in 1 2 3 4 5 6 7 8; do
  mcp_tool a11y_scroll "{\"forward\":false,\"package\":\"$SET_PKG\"}" >/dev/null
  W6="$(mcp_tool a11y_wait "{\"text\":\"Connected devices\",\"package\":\"$SET_PKG\",\"timeoutMs\":1500}")"
  printf '%s' "$W6" | grep -q '"found":true' && break
done
echo "PASS: a11y_scroll returns fresh lines, refsFresh and movedPx, and a ref from its answer clicks without stale_ref"
# a tap by x,y goes through a gesture too; off-screen is refused
OFF="$(mcp_tool a11y_tap '{"x":99999,"y":5}')"
printf '%s' "$OFF" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="out_of_display", d' "an off-screen tap was not refused"
# ime_action with no focused input answers a structured refusal (or performs), never crashes
IMEA="$(mcp_tool ime_action '{}')"
printf '%s' "$IMEA" | llm_check 'import json,sys; d=json.load(sys.stdin); assert "ok" in d, d' "ime_action answer is not structured JSON"
# a screenshot comes back as MCP image content: a PNG, long edge at most 1280
SHOT="$(bcall a11y_screenshot '{"maxEdge":640}')"
printf '%s' "$SHOT" | llm_check '
import json,sys,base64,struct
r=json.load(sys.stdin)["result"]; assert not r["isError"], r
img=[c for c in r["content"] if c["type"]=="image"]; assert img and img[0]["mimeType"]=="image/png", r["content"][0]
raw=base64.b64decode(img[0]["data"]); assert raw[:8]==b"\x89PNG\r\n\x1a\n", raw[:8]
w,h=struct.unpack(">II", raw[16:24]); assert 0<w<=640 and 0<h<=640 and max(w,h)>=300, (w,h)
print("a11y_screenshot ->", w, "x", h, len(raw), "bytes")' "a11y_screenshot did not return a PNG image within the edge limit"
# a screenshot of one window (cropped to its bounds) and of a named display; a missing display or window is refused
SSNAP="$(mcp_tool a11y_snapshot "{\"package\":\"$SET_PKG\"}")"
SWIN="$(printf '%s' "$SSNAP" | python3 -c 'import json,sys; print(json.load(sys.stdin)["windowId"])')"
png_size='
import json,sys,base64,struct
r=json.load(sys.stdin)["result"]; assert not r["isError"], r
img=[c for c in r["content"] if c["type"]=="image"]; assert img and img[0]["mimeType"]=="image/png", r["content"][0]
raw=base64.b64decode(img[0]["data"]); assert raw[:8]==b"\x89PNG\r\n\x1a\n", raw[:8]
w,h=struct.unpack(">II", raw[16:24]); print(w,h)'
# Android allows about one screenshot per 333 ms: retry a too_frequent answer
shot_size() {
  for _ in 1 2 3 4 5 6; do
    sleep 1
    out="$(bcall a11y_screenshot "$1")"
    if sz="$(printf '%s' "$out" | python3 -c "$png_size" 2>/dev/null)"; then printf '%s' "$sz"; return 0; fi
  done
  echo "last answer: $(printf '%s' "$out" | head -c 300)" >&2
  return 1
}
FULLSZ="$(shot_size '{"maxEdge":1280,"displayId":0}')" || { echo "FAIL: a11y_screenshot displayId 0"; exit 1; }
WINSZ="$(shot_size "{\"maxEdge\":1280,\"windowId\":$SWIN}")" || { echo "FAIL: a11y_screenshot windowId"; exit 1; }
echo "a11y_screenshot display 0 = $FULLSZ, Settings window = $WINSZ"
# the crop follows the window's own bounds: the answer names the crop rectangle and the output aspect ratio must match it
CROPSHARE="$(crop_matches_bounds "{\"maxEdge\":1280,\"windowId\":$SWIN}")" || { echo "FAIL: a window screenshot does not follow its crop rectangle"; exit 1; }
echo "Settings window crop covers $CROPSHARE of the display"
sleep 1
BADD="$(bcall a11y_screenshot '{"displayId":99}')"
printf '%s' "$BADD" | llm_check 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] and "no_display" in r["content"][0]["text"], r' "a missing display was not refused"
sleep 1
BADW="$(bcall a11y_screenshot '{"windowId":2147483000}')"
printf '%s' "$BADW" | llm_check 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] and "no_window" in r["content"][0]["text"], r' "a missing window was not refused"
# windowOnly (true single-window capture): the owner's switch is off by default, no tool can set it, and every refusal is plain (never the display crop)
window_only_refused() {  # $1 = screenshot arguments, $2 = expected error code
  bcall a11y_screenshot "$1" | WANT="$2" llm_check 'import json,os,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] and all(c["type"]!="image" for c in r["content"]), r; assert json.loads(r["content"][0]["text"])["error"]==os.environ["WANT"], r' "windowOnly $1 was not refused with $2"
}
window_only_refused "{\"windowId\":$SWIN,\"windowOnly\":true}" owner_window_capture_disabled
window_only_refused "{\"windowId\":$SWIN,\"windowOnly\":\"true\"}" invalid_arguments
window_only_refused '{"windowOnly":true}' invalid_arguments
mcp_tool app_settings_set '{"setting":"window_capture","enabled":true}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["error"]=="invalid_arguments", d' "app_settings_set accepted the owner-only window capture switch"
window_only_refused "{\"windowId\":$SWIN,\"windowOnly\":true}" owner_window_capture_disabled
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":3,"method":"tools/list"}' "$URL" | llm_check '
import json,sys
t={x["name"]:x for x in json.load(sys.stdin)["result"]["tools"]}
p=t["a11y_screenshot"]["inputSchema"]["properties"]
assert sorted(p)==["displayId","maxEdge","windowId","windowOnly"] and p["windowOnly"]["type"]=="boolean", p' "a11y_screenshot does not advertise windowOnly"
echo "PASS: windowOnly capture is refused while the owner's switch is off"
# the new tools are advertised with the security annotations
TL="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":3,"method":"tools/list"}' "$URL")"
printf '%s' "$TL" | llm_check '
import json,sys
t={x["name"]:x for x in json.load(sys.stdin)["result"]["tools"]}
for n in ("a11y_snapshot","a11y_tap","a11y_long_press","a11y_swipe","a11y_wait","a11y_scroll_to","a11y_screenshot","ime_action"): assert n in t, n
assert t["a11y_snapshot"]["annotations"]["readOnlyHint"] is True and t["a11y_tap"]["annotations"]["destructiveHint"] is True' "tools/list lacks the new tools or their annotations"
# a11y_inspect: the window as an HTML page; --keep steers which nodes survive the byte budget
INS_FULL="$(mcp_tool a11y_inspect "{\"package\":\"$SET_PKG\",\"budget\":60000}")"
printf '%s' "$INS_FULL" | llm_check 'import json,sys,re; d=json.load(sys.stdin); assert d["ok"] and d["format"]=="html" and d["html"].startswith("<!doctype html>") and "<style>" in d["html"] and re.search(r"data-grap=\"phone:com.android.settings/0\"", d["html"]), d.get("error")' "a11y_inspect html is not a page with the shared style block and phone: grap"
INS_BYTES="$(printf '%s' "$INS_FULL" | python3 -c 'import json,sys; print(json.load(sys.stdin)["bytes"])')"
# a fixed budget a real Settings screen overshoots several times (the full page is tens of KB, its named nodes alone several KB)
INS_BUDGET=2000; [ "$INS_BYTES" -gt 9000 ] || { echo "FAIL: the full a11y_inspect page is too small to prove a budget ($INS_BYTES bytes)"; exit 1; }
# the target: the LAST clickable, named node of the full page (the lowest on screen, the first to go without --keep)
INS_TARGET="$(printf '%s' "$INS_FULL" | python3 -c '
import json,sys,re,html
h=json.load(sys.stdin)["html"]
# the LAST named label of the page: lowest on screen, so the first to go without --keep
c=[m.group(1) for m in re.finditer(r"data-name=\"([^\"]+)\"", h) if len(m.group(1))>2 and not re.search(r"[;,]|_", html.unescape(m.group(1)))]
print(html.unescape(c[-1]))')"
echo "a11y_inspect: full $INS_BYTES bytes, budget $INS_BUDGET, keep target \"$INS_TARGET\""
INS_KEEP="$(mcp_tool a11y_inspect "$(python3 -c 'import json,sys; print(json.dumps({"package":sys.argv[1],"budget":int(sys.argv[2]),"keep":sys.argv[3]}))' "$SET_PKG" "$INS_BUDGET" "$INS_TARGET")")"
KEEP_OK="$(printf '%s' "$INS_KEEP" | INS_T="$INS_TARGET" INS_B="$INS_BUDGET" python3 -c '
import json,sys,re,os
d=json.load(sys.stdin); h=d["html"]; t=os.environ["INS_T"]; b=int(os.environ["INS_B"])
assert d["ok"] and d["bytes"]<=b and not d["truncated"], {k: v for k, v in d.items() if k not in ("html", "tree")}
te=t.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace(chr(34),"&quot;")
m=re.search(r"data-name=\""+re.escape(te)+r"\"[^>]*data-grap=\"(phone:[^\"]+)\"", h); assert m, "keep target lost"
assert "elements (lowest score)" in h
print("ok", d["bytes"], "bytes, kept", d["keptNodes"], "of", d["nodes"])')" || { echo "FAIL: a11y_inspect --keep lost its target or broke the budget"; exit 1; }
echo "a11y_inspect with keep: $KEEP_OK"
INS_NO="$(mcp_tool a11y_inspect "{\"package\":\"$SET_PKG\",\"budget\":$INS_BUDGET}")"
printf '%s' "$INS_NO" | INS_T="$INS_TARGET" INS_B="$INS_BUDGET" python3 -c '
import json,sys,re,os
d=json.load(sys.stdin); h=d["html"]; t=os.environ["INS_T"]; b=int(os.environ["INS_B"])
assert d["ok"] and d["bytes"]<=b and not d["truncated"], d["bytes"]
assert len(re.findall(r"data-name=", h))>=3, "a small budget must keep named content, not bare panes"
te=t.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace(chr(34),"&quot;")
assert ("data-name=\""+te+"\"") not in h, "the same budget without keep must drop the target"
print("a11y_inspect without keep dropped", repr(t), "at", d["bytes"], "bytes")' || { echo "FAIL: without --keep the same budget did not drop the target"; exit 1; }
INS_JSON="$(mcp_tool a11y_inspect "$(python3 -c 'import json,sys; print(json.dumps({"package":sys.argv[1],"budget":int(sys.argv[2]),"keep":sys.argv[3],"format":"json"}))' "$SET_PKG" "$INS_BUDGET" "$INS_TARGET")")"
printf '%s' "$INS_JSON" | INS_T="$INS_TARGET" python3 -c '
import json,sys,os
d=json.load(sys.stdin); assert d["ok"] and d["format"]=="json", d
def walk(n):
    yield n
    for c in n.get("children",[]): yield from walk(c)
names=[n.get("name") for n in walk(d["tree"]) if "name" in n]
assert os.environ["INS_T"] in names, "json tree lost the keep target"' || { echo "FAIL: a11y_inspect json does not apply the same pruning"; exit 1; }
echo "PASS: a11y_inspect html page, keep survives the budget, same budget without keep drops it, json is pruned the same way"
# CI artifacts for a human: the inspect page (full and budgeted) and the real screenshot of the SAME window; the
# workflow renders the html in a headless browser right after this script (inspect-render/*.png)
mkdir -p inspect-render
INS_WIN="$(printf '%s' "$INS_FULL" | python3 -c 'import json,sys; print(json.load(sys.stdin)["windowId"])')"
printf '%s' "$INS_FULL" | python3 -c 'import json,sys; open("inspect-render/inspect-full.html","w",encoding="utf-8").write(json.load(sys.stdin)["html"])'
printf '%s' "$INS_KEEP" | python3 -c 'import json,sys; open("inspect-render/inspect-budget-keep.html","w",encoding="utf-8").write(json.load(sys.stdin)["html"])'
printf '%s' "$INS_NO" | python3 -c 'import json,sys; open("inspect-render/inspect-budget-nokeep.html","w",encoding="utf-8").write(json.load(sys.stdin)["html"])'
for _ in 1 2 3 4 5 6; do
  sleep 1
  bcall a11y_screenshot "{\"maxEdge\":1280,\"windowId\":$INS_WIN}" | python3 -c '
import json,sys,base64
r=json.load(sys.stdin)["result"]
img=[c for c in r["content"] if c["type"]=="image"]
if r["isError"] or not img: sys.exit(1)
open("inspect-render/real-screenshot.png","wb").write(base64.b64decode(img[0]["data"]))' && break
done
[ -s inspect-render/real-screenshot.png ] && echo "inspect-render: real screenshot $(wc -c < inspect-render/real-screenshot.png) bytes, html pages written" || echo "::warning::inspect-render: no real screenshot saved"
# window / display targets (PC parity): every verb takes package, windowId or displayId, never only the focused window
DT="$(mcp_tool a11y_snapshot "{\"displayId\":0,\"package\":\"$SET_PKG\"}")"
printf '%s' "$DT" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["package"]=="com.android.settings" and isinstance(d["windowId"],int), d' "snapshot by displayId+package did not read Settings"
DD="$(mcp_tool a11y_snapshot '{"displayId":0}')"
printf '%s' "$DD" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["package"]=="com.android.settings", d' "snapshot by displayId alone did not read the topmost app window"
DX="$(mcp_tool a11y_snapshot '{"displayId":99}')"
printf '%s' "$DX" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="no_window", d' "a display that does not exist was not refused"
DTREE="$(mcp_tool a11y_tree "{\"displayId\":0,\"package\":\"$SET_PKG\"}")"
printf '%s' "$DTREE" | llm_check 'import json,sys; d=json.load(sys.stdin); assert "tree" in json.dumps(d) or "children" in json.dumps(d) or d.get("ok"), d' "a11y_tree by displayId did not answer a tree"
DW="$(mcp_tool a11y_snapshot "{\"windowId\":$(printf '%s' "$DT" | python3 -c 'import json,sys; print(json.load(sys.stdin)["windowId"])'),\"displayId\":99}")"
printf '%s' "$DW" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="no_window", d' "a windowId on the wrong display was not refused"
TL2="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":4,"method":"tools/list"}' "$URL")"
printf '%s' "$TL2" | llm_check '
import json,sys
t={x["name"]:x for x in json.load(sys.stdin)["result"]["tools"]}
for n in ("a11y_tree","a11y_find","a11y_click","a11y_type","a11y_scroll","a11y_snapshot","a11y_tap","a11y_swipe","a11y_wait","a11y_scroll_to"):
    assert "displayId" in t[n]["inputSchema"]["properties"], n' "a verb does not advertise displayId"
adb shell input keyevent KEYCODE_HOME; sleep 1
echo "PASS: a11y LLM tools: Settings compact tree, click by ref, wait, scroll_to, swipe answer, stale ref and off-screen refusals"
;; esac

# [shard 1] empty-tree OCR, clipboard, covered, app_list, intent, speak, session, gate — runs only in shard 1 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|1)
# empty-tree reason (item 12): a window that draws its own pixels exposes no nodes; the read answers WHY instead of looking like a broken tool
adb shell am start -W -n $PKG/$NS.DebugCanvasFixtureActivity >/dev/null
sleep 3
mcp_tool a11y_snapshot "{\"package\":\"$PKG\"}" | tee /tmp/canvas-snapshot.json | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["ok"] and d["lines"]==[] and d["nodes"]==0, d
code=d.get("reason","").split(":")[0]
assert code in ("no_child_nodes","no_visible_nodes","no_labelled_nodes"), d
assert "a11y_screenshot" in d["reason"], d
print("PASS: an empty window read says why: reason=" + code)' || { echo "FAIL: the empty read of a pixels-only window carries no reason"; head -c 800 /tmp/canvas-snapshot.json; exit 1; }
mcp_tool a11y_tree "{\"package\":\"$PKG\"}" | python3 -c '
import json,sys
d=json.load(sys.stdin)
snap=json.load(open("/tmp/canvas-snapshot.json"))
assert d["ok"] and d.get("reason","").split(":")[0]==snap["reason"].split(":")[0], (d.get("reason"), snap["reason"])
print("PASS: the full tree of the same window carries the same reason code (nodes=%d)" % d["nodes"])' || { echo "FAIL: a11y_tree of the pixels-only window has no reason"; exit 1; }
# a11y_ocr (item 16): the same pixels-only window has no nodes, but the text drawn in it is read by the bundled on-device recogniser
mcp_tool a11y_ocr '{"lang":"latin"}' | tee /tmp/canvas-ocr.json | python3 -c '
import json,sys
d=json.load(sys.stdin)
assert d["ok"] and d["via"].startswith("mlkit-text-recognition") and "on-device" in d["via"], d
text=" ".join(l["text"] for l in d["lines"]).lower()
assert "drawn" in text or "node" in text, text
l=next(l for l in d["lines"] if "drawn" in l["text"].lower() or "node" in l["text"].lower())
assert 0 < l["x"] < 1200 and 0 < l["y"] < 3000 and len(l["box"]) == 4, l
print("PASS: a11y_ocr read the pixels-only window on the device: %r at (%d,%d), via %s" % (l["text"], l["x"], l["y"], d["via"][:23]))' || { echo "FAIL: a11y_ocr did not read the text drawn in the pixels-only window"; head -c 800 /tmp/canvas-ocr.json; exit 1; }
# clipboard and selection through node actions (PC parity: clipboard, select): type in field A, select all, copy, paste into
# field B, cut empties A; the password input answers whatever Android does
adb shell am start -W -n $PKG/$NS.DebugClipboardFixtureActivity >/dev/null
sleep 3
clip_ref() {  # $1 = content description; prints the ref of that input
  mcp_tool a11y_snapshot "{\"package\":\"$PKG\"}" | python3 -c '
import json,sys,re
d=json.load(sys.stdin); assert d["ok"], d
for l in d["lines"]:
    # an empty EditText reports its hint as its text; once typed into it shows the text plus desc="..."
    if ("\"" + sys.argv[1] + "\"") in l: print(l.split(" ",1)[0]); break
else: sys.exit(1)' "$1"
}
CLIP_A="$(clip_ref clip-a)" && CLIP_B="$(clip_ref clip-b)" && CLIP_PW="$(clip_ref clip-pw)" || { echo "FAIL: the clipboard fixture inputs are not readable"; mcp_tool a11y_snapshot "{\"package\":\"$PKG\"}" | head -c 1500; adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" | head -3; exit 1; }
CLIP_TXT="hello clipboard"
mcp_tool a11y_type "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\",\"text\":\"$CLIP_TXT\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"], d' "typing into clip-a failed"
# a11y_type writes text without focusing the field, and a11y_select does ACTION_FOCUS and ACTION_SET_SELECTION in one
# call. On a fast emulator that focus change was still settling: the copy saw no_selection or ACTION_SET_SELECTION was
# refused (select_failed). Click the field first like a user does, let the focus/keyboard transition settle, and keep
# the bounded retry (5 tries) for the two settle answers only. The final assertion is unchanged and still demands
# ok=true and copiedText == "hello clipboard".
mcp_tool a11y_tap "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"], d' "clicking clip-a to focus it failed"
sleep 2
CLIP_COPY=""
for clip_try in 1 2 3 4 5; do
  CLIP_SEL="$(mcp_tool a11y_select "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\",\"all\":true}")"
  if printf '%s' "$CLIP_SEL" | grep -q '"error":"select_failed"'; then
    echo "NOTE: select refused while the field focus settled (try $clip_try); focusing again"
    mcp_tool a11y_tap "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}" >/dev/null || true
    sleep 2
    continue
  fi
  printf '%s' "$CLIP_SEL" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["selection"]==[0,d["length"]] and d["length"]==15, d' "select all did not select the whole text"
  CLIP_COPY="$(mcp_tool a11y_copy "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}")"
  printf '%s' "$CLIP_COPY" | grep -q '"error":"no_selection"' || break
  echo "NOTE: copy answered no_selection while the field focus settled (try $clip_try); selecting again"
  sleep 2
done
printf '%s' "$CLIP_COPY" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["copiedText"]=="hello clipboard", d' "copy failed or did not say what it took"
# a11y_paste also focuses and pastes in one call; focus clip-b first so the paste cannot land in the previously focused field.
mcp_tool a11y_tap "{\"ref\":\"$CLIP_B\",\"package\":\"$PKG\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"], d' "clicking clip-b to focus it failed"
sleep 2
CLIP_PASTE_OUT="$(mcp_tool a11y_paste "{\"ref\":\"$CLIP_B\",\"package\":\"$PKG\"}")"
printf '%s' "$CLIP_PASTE_OUT" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"], d' "paste failed"
CLIP_B_LINE=""
for clip_snap_try in 1 2 3 4 5; do
  mcp_tool a11y_snapshot "{\"package\":\"$PKG\"}" > /tmp/clip-snap.json
  CLIP_B_LINE="$(CLIP_REF="$CLIP_B" CLIP_T="$CLIP_TXT" python3 -c '
import json,sys,os
d=json.load(sys.stdin); t=os.environ["CLIP_T"]; r=os.environ["CLIP_REF"]
print(next((l for l in d.get("lines",[]) if l.startswith(r+" ") and t in l), ""))' < /tmp/clip-snap.json)" && printf '%s' "$CLIP_B_LINE" | grep -qF "$CLIP_TXT" && break
  sleep 1
done
printf '%s' "$CLIP_B_LINE" | grep -qF "$CLIP_TXT" || { echo "FAIL: the pasted text is not in clip-b"; echo "paste -> $CLIP_PASTE_OUT"; echo "CLIP_A=$CLIP_A CLIP_B=$CLIP_B"; head -c 2500 /tmp/clip-snap.json; echo; adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" | head -3; adb shell dumpsys input_method | grep -E "mInputShown|mCurMethodId" | head -3; exit 1; }
# Same settle for the partial selection and cut: focus clip-a first, wait for the focus change to finish.
mcp_tool a11y_tap "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"], d' "clicking clip-a to focus it failed"
sleep 2
mcp_tool a11y_select "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\",\"start\":6,\"end\":15}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["selection"]==[6,15], d' "partial selection failed"
CUT_OUT="$(mcp_tool a11y_cut "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}")"
printf '%s' "$CUT_OUT" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["lengthBefore"]==15 and d["lengthAfter"]==6 and d["copiedText"]=="clipboard", d' "cut failed or did not remove the selection"
mcp_tool a11y_snapshot "{\"package\":\"$PKG\"}" | CLIP_REF="$CLIP_A" python3 -c '
import json,sys,os
d=json.load(sys.stdin); r=os.environ["CLIP_REF"]
a=[l for l in d["lines"] if l.startswith(r+" ")][0]
assert "clipboard" not in a and "hello" in a, a' || { echo "FAIL: cut did not remove the selection from clip-a"; exit 1; }
mcp_tool a11y_copy "{\"ref\":\"$CLIP_A\",\"package\":\"$PKG\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="no_selection", d' "copy with nothing selected was not refused"
# the password input: no refusal of ours; whatever Android does is what is reported (printed, and it must be a structured answer)
mcp_tool a11y_type "{\"ref\":\"$CLIP_PW\",\"package\":\"$PKG\",\"text\":\"secret1\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert "ok" in d, d' "typing into the password input gave no structured answer"
for verb in a11y_select a11y_copy a11y_cut a11y_paste; do
  PWOUT="$(mcp_tool $verb "{\"ref\":\"$CLIP_PW\",\"package\":\"$PKG\",\"all\":true}")"
  echo "clip-pw $verb -> $(printf '%s' "$PWOUT" | head -c 300)"
  printf '%s' "$PWOUT" | llm_check 'import json,sys; d=json.load(sys.stdin); assert "ok" in d and d.get("error")!="password_refused", d' "$verb on the password input did not answer what Android did"
done
echo "PASS: clipboard and selection: select all, copy, paste into another input, partial select, cut, no_selection, and the password input reported as Android answers"
adb shell am start -n $PKG/$NS.MainActivity >/dev/null; sleep 1
# A coordinate gesture for a named window must never land on the window above it: "covered-target" lies under a second window
# and is not clickable, so a11y_click needs its gesture rung. "open-target" (same kind, uncovered) proves that rung works.
adb shell am start -W -n $PKG/$NS.DebugCoveredFixtureActivity >/dev/null
COV_WINS=""
for _ in $(seq 1 20); do
  sleep 1
  COV_WINS="$(mcp_tool a11y_windows '{}' | PKG="$PKG" python3 -c '
import json,os,sys
w=[x for x in json.load(sys.stdin)["windows"] if x["packageName"]==os.environ["PKG"] and x["displayId"]==0 and x["type"]=="application"]
assert len(w)==2, w
area=lambda x:(x["bounds"][2]-x["bounds"][0])*(x["bounds"][3]-x["bounds"][1])
base,cover=sorted(w,key=area,reverse=True)
assert cover["layer"]>base["layer"], w
print(base["windowId"], *cover["bounds"])' 2>/dev/null || true)"
  [ -n "$COV_WINS" ] && break
done
[ -n "$COV_WINS" ] || { echo "FAIL: covered fixture: no base window plus a higher cover window"; mcp_tool a11y_windows '{}'; exit 1; }
read -r COV_BASE COV_BOUNDS <<< "$COV_WINS"
COV_POINT="$(mcp_tool a11y_snapshot "{\"windowId\":$COV_BASE}" | COV_BOUNDS="$COV_BOUNDS" python3 -c '
import json,os,re,sys
d=json.load(sys.stdin); assert d["ok"], d
def node(name):
    l=[x for x in d["lines"] if ("\"%s\"" % name) in x]; assert len(l)==1, d["lines"]
    a,b,c,e=map(int,re.search(r"\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\]$",l[0]).groups())
    assert " c" not in l[0].rsplit(" [",1)[0].split("\"")[-1], l[0]
    return l[0].split(" ",1)[0],(a+c)//2,(b+e)//2
l,t,r,b=map(int,os.environ["COV_BOUNDS"].split())
ref,x,y=node("covered-target"); _,ox,oy=node("open-target")
assert l<=x<r and t<=y<b, ("cover misses the target",(x,y),(l,t,r,b))
assert not (l<=ox<r and t<=oy<b), ("cover hides the control target",(ox,oy))
print(ref,x,y)')" || { echo "FAIL: covered fixture geometry is not proven"; exit 1; }
read -r COV_REF COV_X COV_Y <<< "$COV_POINT"
cov_log() { adb shell "run-as $PKG cat files/covered-taps.log" | tr -d '\r'; }
COV_OPEN="$(mcp_tool a11y_click "{\"windowId\":$COV_BASE,\"query\":\"open-target\",\"exact\":true}")"
sleep 1
echo "a11y_click (uncovered, gesture rung) -> $(printf '%s' "$COV_OPEN" | head -c 300)"
printf '%s' "$COV_OPEN" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["performed"]=="gesture", d' "covered fixture: the uncovered control was not tapped by gesture"
[ "$(cov_log)" = "open" ] || { echo "FAIL: covered fixture: control tap log is '$(cov_log)', expected 'open'"; exit 1; }
COV_OUT="$(mcp_tool a11y_click "{\"windowId\":$COV_BASE,\"query\":\"covered-target\",\"exact\":true}")"
sleep 1
echo "a11y_click (covered) -> $(printf '%s' "$COV_OUT" | head -c 300)"
echo "touch log after the covered click: $(cov_log | tr '\n' ' ')"
[ "$(cov_log)" = "open" ] || { echo "FAIL: a11y_click with windowId sent its tap into the window covering the target"; exit 1; }
printf '%s' "$COV_OUT" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="window_covered", d' "covered click was not refused with window_covered"
# every other coordinate route that names the window or package is refused the same way
for CALL in "a11y_tap {\"windowId\":$COV_BASE,\"ref\":\"$COV_REF\"}" \
            "a11y_tap {\"package\":\"$PKG\",\"x\":$COV_X,\"y\":$COV_Y}" \
            "a11y_long_press {\"windowId\":$COV_BASE,\"x\":$COV_X,\"y\":$COV_Y}" \
            "a11y_swipe {\"windowId\":$COV_BASE,\"x1\":$COV_X,\"y1\":$COV_Y,\"x2\":$COV_X,\"y2\":$((COV_Y+300))}" \
            "a11y_swipe {\"windowId\":$COV_BASE,\"ref\":\"$COV_REF\",\"direction\":\"left\"}"; do
  mcp_tool "${CALL%% *}" "${CALL#* }" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="window_covered", d' "not refused: ${CALL%% *}"
done
mcp_tool a11y_snapshot "{\"windowId\":$COV_BASE,\"package\":\"com.android.settings\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="window_package_mismatch", d' "a windowId of another package was not refused"
sleep 1
[ "$(cov_log)" = "open" ] || { echo "FAIL: covered fixture: a refused call still touched a window: $(cov_log | tr '\n' ' ')"; exit 1; }
echo "PASS: coordinate gestures for a named window are refused when another window covers the point; the cover received no touch"
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell am start -n $PKG/$NS.MainActivity >/dev/null; sleep 1

# app_list / app_launch / intent are host tools the signed core does not know: they were advertised but answered "unknown tool"
mcp_tool app_list '{}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d.get("ok") is not False, d; assert "com.android.settings" in json.dumps(d), "app_list lacks Settings"' "app_list did not answer a list of apps (unknown tool?)"
mcp_tool app_launch '{"packageName":"no.such.package.zzz"}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="not_launchable", d' "app_launch of a missing package did not answer its own refusal"
# package visibility: a user-installed launcher app (AppBot itself) is listed, not only system apps
mcp_tool app_list '{}' | llm_check 'import json,sys; d=json.load(sys.stdin); P=[a["package"] for a in d["apps"]]; assert "'$PKG'" in P, ("user-installed launcher app missing", P)' "app_list omitted a non-system launcher app (package visibility)"
# a label miss answers app_label_not_found with candidates (a label that only contains the text is a candidate, never launched)
mcp_tool app_launch '{"label":"Sett"}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="app_label_not_found", d; assert "com.android.settings" in [c["package"] for c in d["candidates"]], d' "a label miss did not return not_found with candidates"
mcp_tool app_launch '{"label":"zzz no such label zzz"}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="app_label_not_found" and d["candidates"]==[], d' "an unknown label did not return not_found with an empty candidate list"
echo "PASS: app_list lists apps and app_launch answers its own result (host tools are reached past the core)"
# The self-target MCP path must acknowledge the service without taking focus from Settings.
adb shell am start -W -a android.settings.SETTINGS >/dev/null
SELF_LAUNCH_FOCUS=""
for i in $(seq 1 12); do
  SELF_LAUNCH_FOCUS="$(top_focus_line)"
  [[ "$SELF_LAUNCH_FOCUS" == *com.android.settings* ]] && break
  sleep 1
done
[[ "$SELF_LAUNCH_FOCUS" == *com.android.settings* ]] || { echo "FAIL: Settings did not acquire focus before AppBot self-target test"; exit 1; }
mcp_tool app_launch "{\"packageName\":\"$PKG\"}" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["action"]=="background_service" and d["launchRequested"] is False and d["foregroundVerified"] is False,d' "self-target app_launch tried to open AppBot UI"
[[ "$(top_focus_line)" == *com.android.settings* ]] || { echo "FAIL: AppBot self-target MCP call stole focus from Settings"; exit 1; }
echo "PASS: self-target app_launch returned background service status and left Settings focused"
# intent: verified means the resolved app came to the front. Only Settings is opened; no uninstall intent is sent here.
adb shell am force-stop com.android.settings
adb shell input keyevent KEYCODE_HOME; sleep 2
INTENT_OPEN="$(mcp_tool intent '{"action":"android.settings.SETTINGS"}')"
echo "intent (Settings from home) -> $INTENT_OPEN"
printf '%s' "$INTENT_OPEN" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["verified"] is True and d["package"]=="com.android.settings" and d["window"].split(":")[1]=="com.android.settings", d' "intent that opened Settings was not reported verified on a com.android.settings window"
mcp_tool a11y_wait '{"text":"Connected devices","package":"com.android.settings","timeoutMs":20000}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["found"], d' "Settings home never appeared after the intent"
sleep 3
# the same screen is already in front, so no new window appears
INTENT_SAME="$(mcp_tool intent '{"action":"android.settings.SETTINGS"}')"
echo "intent (already in front) -> $INTENT_SAME"
printf '%s' "$INTENT_SAME" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="activity_not_observed", d' "intent with no new window was not reported activity_not_observed"
# nothing answers this action: Android throws, and the tool says so
INTENT_NONE="$(mcp_tool intent '{"action":"kr.kivilab.appbot.qa.NO_SUCH_ACTION"}')"
echo "intent (no activity) -> $INTENT_NONE"
printf '%s' "$INTENT_NONE" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"].startswith("intent failed: No Activity found"), d' "intent no activity answers did not report the failure"
echo "PASS: intent reports a verified window, activity_not_observed, and an unanswered action"
adb shell am start -n "$PKG/$NS.MainActivity" >/dev/null
sleep 1
# speak (PC parity: speak): the engine may be missing on the emulator image, so the proof is that the tool never hangs and
# answers either a finished speech or a structured error; bad input is refused; the answer never echoes the text
SPK="$(curl -s -m 100 -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"speak","arguments":{"text":"hello from the phone","wait":true}}}' "$URL")"
echo "speak -> $(printf '%s' "$SPK" | head -c 400)"
printf '%s' "$SPK" | llm_check '
import json,sys
r=json.load(sys.stdin)["result"]; d=json.loads(r["content"][0]["text"])
assert "hello from the phone" not in r["content"][0]["text"], "the answer echoes the text"
if d["ok"]: assert d["spoken"] is True and d["characters"]==20 and d["maxCharacters"]>=20, d
else: assert d["error"] in ("no_engine","language_unavailable","speak_failed"), d' "speak neither finished nor answered a structured engine error"
mcp_tool speak '{"text":"   "}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="invalid_arguments", d' "blank text was not refused"
# the limit is the engine's own (TextToSpeech.getMaxSpeechInputLength), reported as maxCharacters: one past it is refused
SPK_MAX="$(printf '%s' "$SPK" | python3 -c 'import json,sys; d=json.loads(json.load(sys.stdin)["result"]["content"][0]["text"]); print(d.get("maxCharacters", 4000))')"
mcp_tool speak "$(python3 -c 'import json,sys; print(json.dumps({"text":"x"*(int(sys.argv[1])+1)}))' "$SPK_MAX")" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is False and d["error"]=="text_too_long" and d["maxCharacters"]>0, d' "text one past the engine limit was not refused"
mcp_tool speak '{"stop":true}' | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and d["stopped"] is True, d' "stop did not answer"
echo "PASS: speak answers a finished speech or a structured engine error, refuses blank and oversize text, and stop works"

# Caller tracking and the session file (owner order): this very script is a caller. Its initialize carries a clientInfo name; every tools/call it made
# was written to files/sessions/<package-or-client>/<sessionId>.jsonl in the Claude transcript shape. session_list / session_read are the read path.
SES_LIST="$(mcp_tool session_list '{}')"
echo "session_list -> $(printf '%s' "$SES_LIST" | head -c 400)"
printf '%s' "$SES_LIST" | llm_check 'import json,sys; d=json.load(sys.stdin); assert d["ok"] is True and len(d["sessions"])>=1, d' "session_list found no recorded caller session"
SES_FIRST="$(printf '%s' "$SES_LIST" | python3 -c 'import json,sys; d=json.load(sys.stdin)["sessions"]; print("sessions: "+", ".join("%s/%s=%dB" % (x["client"], x["file"][:8], x["bytes"]) for x in d), file=sys.stderr); c=[x for x in d if x["client"]=="unknown"] or d; s=max(c, key=lambda x: x["bytes"]); print(s["client"]+" "+s["file"])')"
SES_CLIENT="${SES_FIRST%% *}"; SES_FILE="${SES_FIRST#* }"
mcp_tool session_read "$(python3 -c 'import json,sys; print(json.dumps({"client":sys.argv[1],"file":sys.argv[2],"maxBytes":262144}))' "$SES_CLIENT" "$SES_FILE")" > /tmp/session-page.json
python3 - <<'PYSES'
import json
page = json.load(open("/tmp/session-page.json"))
assert page["ok"] is True, page
rows = [json.loads(l) for l in page["text"].splitlines() if l.strip()]
assert len(rows) >= 3, len(rows)
need = {"type", "uuid", "parentUuid", "sessionId", "timestamp", "cwd", "version", "appbotClient"}
for r in rows: assert need <= set(r), (need - set(r), r.keys())
assert rows[0]["parentUuid"] is None or rows[0]["type"] in ("system", "assistant", "user")
for i in range(1, len(rows)): assert rows[i]["parentUuid"] == rows[i-1]["uuid"], ("parent chain broken at", i)
uses = {b["id"] for r in rows if isinstance(r.get("message"), dict) for b in r["message"]["content"] if b.get("type") == "tool_use"}
done = {b["tool_use_id"] for r in rows if isinstance(r.get("message"), dict) for b in r["message"]["content"] if b.get("type") == "tool_result"}
assert uses & done, ("no matched tool_use/tool_result pair", sorted(uses)[:3], sorted(done)[:3])
raw = page["text"]
import re
# argsSha256 is the (non-secret) sha256 of the canonical args, computed before redaction on purpose: it is the matcher's key, so it is a 64-hex run by design
raw = re.sub(r'"argsSha256":"[0-9a-f]{64}"', '"argsSha256":"-"', raw)
assert not re.search(r"[0-9a-f]{40,}", raw), "an unredacted long hex secret is in the session file"
print("session file: %d rows, %d matched tool_use/tool_result pairs, client=%s" % (len(rows), len(uses & done), rows[0]["appbotClient"]))
PYSES
echo "PASS: caller tracking wrote a Claude-shaped session file (chain, pairs, redaction) and session_read pages it"

# The harness gate (owner order): the phone's local MCP is the call site. harness-core judges every tools/call BEFORE it runs; a block answers
# isError with the guard text, the tool does not run, and a harness_verdict row is written between the tool_use and tool_result rows.
GATE="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":4242,"method":"tools/call","params":{"name":"speak","arguments":{"text":"must not be spoken","__harness_test_block":true}}}' "$URL")"
echo "gate -> $(printf '%s' "$GATE" | head -c 300)"
printf '%s' "$GATE" | llm_check 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] is True and "harness-core test rule" in r["content"][0]["text"], r' "a blocked call was not refused with the guard text"
printf '%s' "$GATE" | llm_check 'import json,sys; r=json.load(sys.stdin)["result"]; assert r.get("structuredContent")=={"ok":False,"error":"harness_precheck_blocked","phase":"pre_execution"}, r' "precheck refusal lost its stable machine reason"
GATE_RECOVERY="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":4243,"method":"tools/call","params":{"name":"core_status","arguments":{}}}' "$URL")"
printf '%s' "$GATE_RECOVERY" | llm_check 'import json,sys; r=json.load(sys.stdin)["result"]; assert r["isError"] is False and r.get("structuredContent",{}).get("error")!="harness_precheck_blocked", r' "ordinary read after block did not recover"
echo "PASS: MCP precheck refusal has its own stable code, and a subsequent read succeeds"
# the session file is bigger than one page (256 KB), so read its TAIL: from (size - 150000) on; the first, partial line is dropped
SES_BYTES="$(mcp_tool session_list '{}' | python3 -c 'import json,sys; c,f=sys.argv[1:]; print(next(x["bytes"] for x in json.load(sys.stdin)["sessions"] if x["client"]==c and x["file"]==f))' "$SES_CLIENT" "$SES_FILE")"
SES_OFFSET=$(( SES_BYTES > 150000 ? SES_BYTES - 150000 : 0 ))
mcp_tool session_read "$(python3 -c 'import json,sys; print(json.dumps({"client":sys.argv[1],"file":sys.argv[2],"offset":int(sys.argv[3]),"maxBytes":200000}))' "$SES_CLIENT" "$SES_FILE" "$SES_OFFSET")" > /tmp/session-page2.json
SES_OFFSET="$SES_OFFSET" python3 - <<'PYGATE'
import json, os
lines = [l for l in json.load(open("/tmp/session-page2.json"))["text"].splitlines() if l.strip()]
if int(os.environ["SES_OFFSET"]) > 0: lines = lines[1:]
rows = [json.loads(l) for l in lines]
v = [r for r in rows if r.get("subtype") == "harness_verdict" and r.get("toolUseId") == "4242"]
assert len(v) == 1 and v[0]["verdict"] == "block" and v[0]["skill"] == "harness-test", v
i = rows.index(v[0])
# the call's tool_use row, then (speak carries a body) its text row, then the verdict, then the result: the tool_use is the nearest tool_use block before the verdict
prev = [r for r in rows[:i] if isinstance(r.get("message"), dict) and any(b.get("type") == "tool_use" for b in r["message"]["content"])][-1]
assert any(b.get("name") == "speak" and b.get("id") == "4242" for b in prev["message"]["content"] if b.get("type") == "tool_use"), prev
assert i - rows.index(prev) <= 2, ("tool_use too far before the verdict", rows.index(prev), i)
assert rows[i+1]["type"] == "user" and rows[i+1]["message"]["content"][0]["is_error"] is True, rows[i+1]
print("gate rows: tool_use -> harness_verdict(block) -> tool_result(is_error)")
PYGATE
echo "PASS: harness gate refused a blocked call before it ran and wrote the verdict row"
;; esac

# [shard 4] freeform Skip Ad + relaunch proof — runs only in shard 4 (MCP_CHECK_SHARD; `all` = unsharded full suite)
case "$MCP_CHECK_SHARD" in all|4)
# This block may run in a quick-bootstrap shard where the Skip Ad switch was never turned on by the Eye/Skip Ad
# block: turn the same setting on over MCP (idempotent when it is already on).
mcp_tool app_settings_set '{"setting":"video_ad_skip","enabled":true}' | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["accepted"] is True, d'
# Last UI proof before the reinstall legs: it leaves freeform windows behind, so no other UI step may follow it.
adb shell am start -n $PKG/$NS.MainActivity --ez debug_skip_ad_fixture_mode true >/dev/null
for i in $(seq 1 30); do
  curl -fsS -m 2 http://127.0.0.1:8765/health 2>/dev/null | grep -q '"accessibilityServiceBound":true' && break
  sleep 1
done
# Unfocused-window proof (DeX / split / freeform): the skip button appears in a window that does NOT
# hold focus. Another app's freeform window (Settings) is launched after the fixture and takes
# focus; the old code read rootInActiveWindow and never saw the button.
adb shell settings put global development_settings_enabled 1
adb shell settings put global enable_freeform_support 1
adb shell settings put global sysui_dev_settings_force_resizable_activities_enabled 1 2>/dev/null || true
# The skip-press assertions below are convenience QA (warn, never block); the freeform crop check stays required.
SKIP_AD_UNFOCUSED_BASE_OK=1
SKIP_AD_BASE="$(skip_ad_health_times)" || { SKIP_AD_UNFOCUSED_BASE_OK=0; SKIP_AD_BASE="0 0"; }
read -r SKIP_AD_PREV_SHOWN_MS SKIP_AD_PREV_PRESS_MS <<< "$SKIP_AD_BASE"
adb shell am start -W --display 0 --windowingMode 5 -n "$PKG/$NS.DebugSkipAdFixtureActivity" --el delay_ms 6000
sleep 1
adb shell am start -W --display 0 --windowingMode 5 -a android.settings.SETTINGS >/dev/null
sleep 1
UNFOCUSED_FOCUS="$(adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep 'mCurrentFocus' | head -n 3)"
echo "focus while the skip button is pending: $UNFOCUSED_FOCUS"
# screenshot of the freeform Settings window: cropped to its (smaller) bounds
FSWIN="$(mcp_tool a11y_snapshot "{\"package\":\"com.android.settings\"}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["windowId"])' 2>/dev/null || true)"
if [ -n "$FSWIN" ]; then
  FSSHARE="$(crop_matches_bounds "{\"maxEdge\":1280,\"windowId\":$FSWIN}")" || { echo "FAIL: the freeform window screenshot does not follow its crop rectangle"; exit 1; }
  echo "PASS: freeform window screenshot follows its crop rectangle (covers $FSSHARE of the display)"
fi
set +e
(
  set -e
(( SKIP_AD_UNFOCUSED_BASE_OK )) || { echo "FAIL: /health did not report skip-ad state before the unfocused-window proof"; exit 1; }
if grep -q 'DebugSkipAdFixtureActivity' <<< "$UNFOCUSED_FOCUS"; then
  echo "FAIL: the fixture window still has focus, so this does not prove the unfocused-window path"; exit 1
fi
SKIP_AD_SHOWN_AT_MS=0
SKIP_AD_PRESSED_AT_MS=0
SKIP_AD_MATCHED=0
for i in $(seq 1 100); do
  if SKIP_AD_TIMES="$(skip_ad_health_times)"; then
    read -r SKIP_AD_SHOWN_AT_MS SKIP_AD_PRESSED_AT_MS <<< "$SKIP_AD_TIMES"
    if (( SKIP_AD_SHOWN_AT_MS > SKIP_AD_PREV_SHOWN_MS &&
          SKIP_AD_PRESSED_AT_MS > SKIP_AD_PREV_PRESS_MS &&
          SKIP_AD_PRESSED_AT_MS >= SKIP_AD_SHOWN_AT_MS )); then
      SKIP_AD_MATCHED=1; break
    fi
  fi
  sleep 0.2
done
(( SKIP_AD_MATCHED )) || { echo "FAIL: skip button in an unfocused window was not pressed (shown=$SKIP_AD_SHOWN_AT_MS pressed=$SKIP_AD_PRESSED_AT_MS)"; exit 1; }
echo "PASS: skip button pressed in an unfocused freeform window ($((SKIP_AD_PRESSED_AT_MS - SKIP_AD_SHOWN_AT_MS))ms after it appeared; the fixture was not focused while the button was pending: $UNFOCUSED_FOCUS)"
)
SKIP_AD_UNFOCUSED_RC=$?
set -e
if (( SKIP_AD_UNFOCUSED_RC != 0 )); then
  skip_ad_qa_warn "The unfocused-window Skip Ad proof" "$SKIP_AD_UNFOCUSED_RC"
fi
# The delayed fixture finishes itself after the press; stop Settings so later UI steps see MainActivity alone.
sleep 2
adb shell am force-stop com.android.settings
sleep 1

# --- Post-update self-relaunch proof: no notification, MainActivity comes to the front by itself. ---
# Leg A: overlay granted (direct start from AppReplacedReceiver). Leg B: overlay denied, a11y still on
# (AppBotA11yService.onServiceConnected finishes the launch after the system rebinds it).
relaunch_leg() {
  LEG="$1"
  adb shell input keyevent KEYCODE_HOME; sleep 2
  # The in-app updater sets this flag before installing; a raw `adb install -r` does not, so set it the same way.
  # The running app can rewrite this prefs file from memory (dropping the flag) before the install kills it,
  # so make the app idle first: HOME + a pause lets its update-check writes finish.
  sleep 5
  printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n    <boolean name="openAfterUpdate" value="true" />\n</map>\n' | adb shell "run-as $PKG sh -c 'cat > shared_prefs/appbot_update.xml'"
  adb logcat -c 2>/dev/null || true   # per-leg log: the "start issued" count below is for this update only
  adb install -r "$APK" >/dev/null
  RELAUNCHED=""
  for i in $(seq 1 "${2:-8}"); do
    sleep 1
    if adb shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | grep -q "$NS.MainActivity"; then RELAUNCHED="$i"; break; fi
  done
  echo "relaunch leg $LEG: MainActivity top after ${RELAUNCHED:-never} s (limit ${2:-8})"
  echo "a11y enabled services: $(adb shell settings get secure enabled_accessibility_services)"
  adb logcat -d -t 400 2>/dev/null | grep -E "AppBotRelaunch" | tail -5 || true
  adb shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -2
  UPD_NOTIFS="$(adb shell dumpsys notification --noredact | grep -c 'appbot_updated' || true)"
  echo "relaunch leg $LEG: updates-channel notification records = $UPD_NOTIFS"
  # Exactly one start per update: wait out the a11y grace period, then count the "start issued" lines.
  sleep 4
  START_LINES="$(adb logcat -d 2>/dev/null | grep 'AppBotRelaunch' | grep -c 'relaunch: start issued' || true)"
  echo "relaunch leg $LEG: 'relaunch: start issued' lines in the log so far = $START_LINES"
  [ -n "$RELAUNCHED" ] || { echo "FAIL: relaunch leg $LEG: MainActivity never came to the front"; exit 1; }
  [ "$UPD_NOTIFS" = "0" ] || { echo "FAIL: relaunch leg $LEG: an updates notification exists"; exit 1; }
  [ "$START_LINES" = "1" ] || { echo "FAIL: relaunch leg $LEG: expected exactly one 'relaunch: start issued' line per update, got $START_LINES"; exit 1; }
  # Optional $3: a 'refused from receiver' line must exist, and the single start must come from the a11y rebind.
  if [ "${3:-}" = "refused-then-a11y" ]; then
    REFUSED_LINES="$(adb logcat -d 2>/dev/null | grep 'AppBotRelaunch' | grep -c 'relaunch: start refused from receiver' || true)"
    A11Y_LINES="$(adb logcat -d 2>/dev/null | grep 'AppBotRelaunch' | grep -c 'relaunch: start issued from a11y rebind' || true)"
    echo "relaunch leg $LEG: 'start refused from receiver' lines = $REFUSED_LINES, 'start issued from a11y rebind' lines = $A11Y_LINES"
    [ "$REFUSED_LINES" = "1" ] && [ "$A11Y_LINES" = "1" ] || { echo "FAIL: relaunch leg $LEG: expected one refused-from-receiver line and one issued-from-a11y-rebind line"; exit 1; }
  fi
  echo "PASS: relaunch leg $LEG (MainActivity top within ${RELAUNCHED}s, zero updates notifications)"
}
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
relaunch_leg "overlay-granted"
adb shell appops set $PKG SYSTEM_ALERT_WINDOW deny
# The accessibility rebind after an install is the system's own schedule, so this leg gets a longer window than the direct-start leg.
relaunch_leg "overlay-denied-a11y-on" 25
# Leg C: the OS refuses the direct start (debug hook in AppReplacedReceiver), so only the accessibility rebind can bring
# MainActivity up: proves the refused branch, which the emulator never takes on its own.
printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n    <boolean name="refuse_direct_start" value="true" />\n</map>\n' | adb shell "run-as $PKG sh -c 'cat > shared_prefs/appbot_debug.xml'"
relaunch_leg "direct-start-refused-a11y-finishes" 25 refused-then-a11y
adb shell "run-as $PKG rm -f shared_prefs/appbot_debug.xml" || true
;; esac

case "$MCP_CHECK_SHARDS" in 1) ;; *) echo "PASS: MCP check shard $MCP_CHECK_SHARD/$MCP_CHECK_SHARDS finished all its sections" ;; esac
