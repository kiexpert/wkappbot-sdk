#!/usr/bin/env bash
# Runs inside the emulator job: proves the DeX/freeform windowing fix (owner's real-device
# report, 2026-11-29) -- on a large connected display, MainActivity must open as a small window
# (AndroidManifest's <layout> defaultWidth/defaultHeight), not maximized across the whole screen,
# and must never come to the foreground on its own (tunnel start / the update check must not
# disturb whatever the owner is actually looking at on that display).
set -eu
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml emulator job"
  exit 0
fi
PKG=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
APK="$(ls apk/*.apk | head -n 1)"
adb wait-for-device
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb install -r "$APK"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

# "Enable freeform windows" is Developer Options' own toggle for exercising this on a device/
# profile that doesn't ship it enabled by default (this pixel_6 AVD profile doesn't report
# FEATURE_FREEFORM_WINDOW_MANAGEMENT) -- it exists specifically for testing, so it's expected to
# work here even though a stock pixel_6 image wouldn't normally offer real freeform windows.
adb shell settings put global development_settings_enabled 1
adb shell settings put global enable_freeform_support 1
adb shell settings put global sysui_dev_settings_force_resizable_activities_enabled 1 2>/dev/null || true

# A simulated secondary display stands in for the owner's connected monitor. 1920x1080 @ 320dpi
# is deliberately "large" (960x540dp logical) -- if the freeform layout spec isn't honored, the
# activity will visibly fill most of it, not stay under the 500x800dp ceiling checked below.
adb shell settings put global overlay_display_devices "1920x1080/320"
sleep 3
DISPLAY_ID="$(adb shell dumpsys display 2>/dev/null | tr -d '\r' | python3 -c "
import sys, re
text = sys.stdin.read()
ids = sorted(set(int(i) for i in re.findall(r'mDisplayId=(\d+)', text)) - {0})
print(ids[-1] if ids else '')
")"
if [ -z "$DISPLAY_ID" ]; then
  echo "SKIP: overlay_display_devices did not create a second display on this emulator image -- cannot exercise the DeX/freeform path in CI"
  exit 0
fi
echo "secondary display id: $DISPLAY_ID"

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
  adb shell input -d "$DISPLAY_ID" tap $coords
}
# Same recurring Pixel Launcher ANR this whole emulator suite has hit repeatedly (see
# android-appbot-mcp-check.sh's own dismiss_anr_and_relaunch, which this copies the budget/
# backoff from) -- adapted to relaunch on our secondary display, not the default one.
dismiss_anr_and_relaunch() {
  for i in 1 2 3 4 5 6 7 8; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    grep -q "isn.t responding" ui.xml 2>/dev/null || return 0
    echo "ANR dialog detected (attempt $i/8), dismissing and relaunching..."
    tap_if_present "Wait" || tap_if_present "Close app" || true
    anr_guard_close_dialogs
    adb shell input keyevent KEYCODE_HOME 2>/dev/null || true
    adb shell am force-stop com.google.android.apps.nexuslauncher 2>/dev/null || true
    if [ "$i" -eq 5 ]; then
      anr_guard_disable_launcher
    fi
    sleep 4
    adb shell am start --display "$DISPLAY_ID" -n $PKG/$NS.MainActivity
    sleep 4
  done
}

adb shell am start --display "$DISPLAY_ID" --windowingMode 5 -n $PKG/$NS.MainActivity
sleep 3
dismiss_anr_and_relaunch

# Run 46279006805 measured 525x630dp -- just over the 500dp width ceiling, AND taller (630dp)
# than the secondary display's own declared 540dp height (1920x1080px/320dpi), which cannot be
# right for a window actually clamped to that display. Print the display's own real size and the
# window's mDisplayId alongside the frame so the next run says definitively whether this frame
# truly belongs to our secondary display or (e.g.) the default display 0's own window leaked into
# the same dumpsys dump and got matched instead.
echo "--- diagnostics: secondary display's own reported size ---"
adb shell wm size -d "$DISPLAY_ID" 2>&1 || true
adb shell dumpsys display 2>/dev/null | tr -d '\r' | grep -A3 "mDisplayId=$DISPLAY_ID " || true

# dumpsys's internal field names have moved before on this exact image (mResumedActivity is gone
# from `dumpsys activity activities` on API 34 -- see android-appbot-mcp-check.sh); try the two
# long-standing WindowManager frame field spellings rather than assume either one, and always dump
# the full window block for MainActivity (not just on a hard failure) so a wrong-display or a
# wrong-field-name mismatch is visible without needing another CI round trip to add that logging.
WINDOW_DUMP="$(adb shell dumpsys window windows 2>/dev/null | tr -d '\r')"
WINDOW_BLOCK="$(printf '%s\n' "$WINDOW_DUMP" | awk -v pat="$NS.MainActivity" '
  /Window #/ { capture = ($0 ~ pat) }
  capture { print }
  /Window #/ && !($0 ~ pat) { capture = 0 }
')"
echo "--- window block for MainActivity ---"
printf '%s\n' "$WINDOW_BLOCK"
echo "--- end window block ---"
WINDOW_DISPLAY_ID="$(printf '%s\n' "$WINDOW_BLOCK" | grep -oE 'mDisplayId=[0-9]+' | head -1 || true)"
echo "window's own $WINDOW_DISPLAY_ID (expected mDisplayId=$DISPLAY_ID)"
FRAME_LINE="$(printf '%s\n' "$WINDOW_BLOCK" | grep -oE '(m)?[Ff]rame=\[[0-9 ,-]+\]\[[0-9 ,-]+\]' | head -1 || true)"
echo "window frame line: $FRAME_LINE"
if [ -z "$FRAME_LINE" ]; then
  echo "FAIL: could not find a frame=[..][..] line for MainActivity's window in dumpsys window windows"
  exit 1
fi
read -r LEFT TOP RIGHT BOTTOM <<EOF
$(printf '%s' "$FRAME_LINE" | grep -oE '[0-9]+' | tr '\n' ' ')
EOF
WIDTH_PX=$((RIGHT - LEFT))
HEIGHT_PX=$((BOTTOM - TOP))
# This display was created at 320dpi; dp = px * 160 / 320 = px / 2.
WIDTH_DP=$((WIDTH_PX / 2))
HEIGHT_DP=$((HEIGHT_PX / 2))
echo "window bounds: ${WIDTH_PX}x${HEIGHT_PX}px -> ${WIDTH_DP}x${HEIGHT_DP}dp"
[ "$WIDTH_DP" -lt 500 ] && [ "$HEIGHT_DP" -lt 800 ] || { echo "FAIL: window is ${WIDTH_DP}x${HEIGHT_DP}dp, expected under 500x800dp"; exit 1; }
echo "PASS: MainActivity opened as a ${WIDTH_DP}x${HEIGHT_DP}dp freeform window on the secondary display, not maximized"

mkdir -p screenshots
adb shell screencap -d "$DISPLAY_ID" -p /sdcard/dex.png 2>/dev/null || adb shell screencap -p /sdcard/dex.png
adb pull /sdcard/dex.png screenshots/dex-window.png >/dev/null
echo "captured screenshots/dex-window.png"

# anr_guard_settle already proved `dumpsys window | grep mCurrentFocus` reliably reports the
# focused window's component on this exact emulator image; filter it to our own activity
# specifically (not -m1, which would grab an arbitrary display's line on a multi-display dump)
# so this is a real "did anything steal focus" check, not just "focus exists somewhere".
focus_line() {
  adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep 'mCurrentFocus' | grep "$NS.MainActivity" || true
}
FOCUS_BEFORE="$(focus_line)"
echo "focus line mentioning MainActivity, before tunnel/update: $FOCUS_BEFORE"
[ -n "$FOCUS_BEFORE" ] || { echo "FAIL: MainActivity isn't the focused window right after launch -- cannot prove anything stays unchanged"; exit 1; }

# McpServer isn't exported, so drive the tunnel switch the way a user does; tunnel start and the
# daily update check are exactly the two background triggers the owner's "doesn't come to the
# front by itself" order covers.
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
  adb shell input -d "$DISPLAY_ID" tap $coords
}
tap_by_resid "consent_continue_button" || true
sleep 1
tap_by_resid "home_tunnel_switch" || true
sleep 3
adb shell am start --display "$DISPLAY_ID" -n $PKG/$NS.MainActivity --es debug_update_base_url "http://10.0.2.2:1/version.json"
sleep 2

FOCUS_AFTER="$(focus_line)"
echo "focus line mentioning MainActivity, after tunnel/update: $FOCUS_AFTER"
[ "$FOCUS_BEFORE" = "$FOCUS_AFTER" ] || { echo "FAIL: focus on MainActivity changed after tunnel start + update check ($FOCUS_BEFORE -> $FOCUS_AFTER)"; exit 1; }
echo "PASS: tunnel start + update check left MainActivity's own focus unchanged"
