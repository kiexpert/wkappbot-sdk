#!/usr/bin/env bash
# Runs inside the emulator job: proves the DeX/freeform windowing fix (owner's real-device
# report, 2026-11-29) -- on a large connected display, MainActivity must open as a small window
# (AndroidManifest's <layout> defaultWidth/defaultHeight), not maximized across the whole screen,
# and must never come to the foreground on its own (tunnel start / the update check must not
# disturb whatever the owner is actually looking at on that display).
set -eu
# Which activity each focus line names. Android may make an activity's window anew (another id) while the same activity
# stays in front; what must not change is the package and activity.
focused_activity() { sed -n 's/.*Window{[0-9a-f]* u[0-9]* \([^}]*\)}.*/\1/p'; }
same_focus() { # before after
  [ -n "$2" ] && [ "$(printf '%s\n' "$1" | focused_activity)" = "$(printf '%s\n' "$2" | focused_activity)" ]
}
if ! command -v adb >/dev/null 2>&1; then
  line='  mCurrentFocus=Window{70c8830 u0 kr.kivilab.appbot.debug/kr.kivilab.appbot.MainActivity}'
  same_focus "$line" "${line/70c8830/479eaa2}" || { echo "FAIL: a new window of the same activity was called a change"; exit 1; }
  ! same_focus "$line" "${line/.MainActivity/.BrowserActivity}" || { echo "FAIL: another activity passed"; exit 1; }
  ! same_focus "$line" "${line/kr.kivilab.appbot.debug\//com.other\/}" || { echo "FAIL: another package passed"; exit 1; }
  ! same_focus "$line" "" || { echo "FAIL: lost focus passed"; exit 1; }
  echo "PASS: focus is compared by package and activity"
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
# dismiss_anr_and_relaunch is defined in android-appbot-anr-guard.sh (sourced above) -- moved
# there 2026-11-29 (spokesman relay) since this script and android-appbot-mcp-check.sh had grown
# identical local copies, diverging only in the --display argument below; the shared version
# takes it as an optional $1 so it relaunches on our secondary display, not the default one.

adb shell am start --display "$DISPLAY_ID" --windowingMode 5 -n $PKG/$NS.MainActivity --ez debug_skip_first_setup true
sleep 3
dismiss_anr_and_relaunch "$DISPLAY_ID"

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
# Owner-directed call (2026-11-29), after run 46279609601's full dump showed this window's own
# "Requested w/h" has no relationship to either the <layout> spec or the display's own size, and
# is in fact taller than the display itself: the emulator's "enable_freeform_support" developer
# toggle (the only way a phone-profile AVD can exercise freeform at all) computes its own default
# freeform size and does not read the activity's <layout> hint the way real DeX/OEM freeform
# window managers do. That's a limitation of this AOSP test-only path, not of the fix -- so this
# is a printed WARN, not a FAIL; what CI asserts instead is that freeform genuinely engaged, and
# (further below) that the shipped APK itself actually carries the <layout> hint real DeX reads.
if [ "$WIDTH_DP" -lt 500 ] && [ "$HEIGHT_DP" -lt 800 ]; then
  echo "PASS: MainActivity opened as a ${WIDTH_DP}x${HEIGHT_DP}dp freeform window on the secondary display, not maximized"
else
  echo "WARN: emulator freeform ignores layout hints (AOSP) -- window is ${WIDTH_DP}x${HEIGHT_DP}dp, outside the 500x800dp sanity ceiling; not asserted as a failure (see comment above)"
fi
printf '%s\n' "$WINDOW_BLOCK" | grep -q 'mWindowingMode=freeform' || { echo "FAIL: MainActivity's window is not in freeform windowing mode (mWindowingMode=freeform not found)"; exit 1; }
echo "PASS: MainActivity's window is in freeform windowing mode on the secondary display"

# What CI can actually prove about the <layout> hint itself: that the shipped APK's compiled
# manifest carries it, not that this emulator's generic freeform path renders it to the pixel
# (which the WARN above already covers). aapt2 is part of the SDK build-tools this same job
# already has installed for building the APK; search PATH first, then the usual build-tools dir.
AAPT2="$(command -v aapt2 2>/dev/null || true)"
if [ -z "$AAPT2" ]; then
  # build-tools/<version>/aapt2 is one level deeper than build-tools/ itself -- maxdepth 1
  # searched the wrong level and always found nothing (run 46282422493's own WARN line). Search
  # build-tools/*/aapt2 directly instead of guessing a depth, and widen the SDK-root fallback.
  AAPT2="$(find "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}/build-tools" -mindepth 2 -maxdepth 2 -name aapt2 -type f 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$AAPT2" ]; then
  AAPT2="$(find /usr/local/lib/android/sdk/build-tools /opt/android-sdk/build-tools "$HOME/Android/Sdk/build-tools" -mindepth 2 -maxdepth 2 -name aapt2 -type f 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$AAPT2" ]; then
  echo "WARN: aapt2 not found -- cannot verify the shipped APK's compiled manifest carries the <layout> hint"
else
  MANIFEST_DUMP="$("$AAPT2" dump xmltree "$APK" --file AndroidManifest.xml 2>&1 || true)"
  # aapt2 xmltree indents 2 spaces per XML nesting level, elements and their own attributes
  # alike -- so <activity>'s subtree (its attributes, its nested <layout>, <intent-filter>, etc.)
  # is exactly "every following line indented deeper than the matching 'E: activity' line
  # itself", ending at the next line indented the same or less. A plain grep -A can't express
  # that (it cuts off at a fixed line count, or bleeds into the next sibling), so walk it in
  # Python instead of fighting awk/grep for what's really a tree-shaped structure.
  MAIN_ACTIVITY_BLOCK="$(printf '%s\n' "$MANIFEST_DUMP" | python3 -c "
import re, sys
lines = sys.stdin.readlines()

def indent_of(line):
    return len(line) - len(line.lstrip(' '))

NAME_RE = re.compile(r':name\([^)]*\)=\"([^\"]*)\"')

# Pass 1: find the 'E: activity' line whose own attribute block (every immediately-following
# line one level deeper, before any nested child element) contains an android:name matching
# MainActivity -- aapt2 doesn't print attributes in source-declaration order, so check the whole
# attribute run rather than assuming android:name comes first. Run 46283452115's own dump showed
# why a plain '.MainActivity' substring check always missed: aapt2 resolves the source XML's
# relative name (\".MainActivity\") to the fully-qualified class name
# (\"kr.kivilab.appbot.MainActivity\") in its compiled dump -- match the captured name value
# against both forms via a real regex instead of guessing at one literal string.
start = None
i = 0
while i < len(lines):
    stripped = lines[i].lstrip(' ')
    if stripped.startswith('E: activity '):
        act_indent = indent_of(lines[i])
        j = i + 1
        is_main = False
        while j < len(lines) and indent_of(lines[j]) > act_indent:
            if indent_of(lines[j]) == act_indent + 2 and lines[j].lstrip(' ').startswith('A:'):
                m = NAME_RE.search(lines[j])
                if m and (m.group(1) == '.MainActivity' or m.group(1).endswith('.MainActivity')):
                    is_main = True
            j += 1
        if is_main:
            start = i
            depth = act_indent
            break
    i += 1

out = []
if start is not None:
    out.append(lines[start])
    k = start + 1
    while k < len(lines):
        stripped = lines[k].lstrip(' ')
        if stripped.startswith('E: ') and indent_of(lines[k]) <= depth:
            break
        out.append(lines[k])
        k += 1
sys.stdout.write(''.join(out))
")"
  if [ -z "$MAIN_ACTIVITY_BLOCK" ]; then
    echo "WARN: could not isolate MainActivity's own block in aapt2's manifest dump -- printing the whole relevant section instead"
    MAIN_ACTIVITY_BLOCK="$(printf '%s\n' "$MANIFEST_DUMP" | grep -A40 '\.MainActivity"' || true)"
  fi
  echo "--- aapt2 manifest dump: MainActivity ---"
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK"
  echo "--- end aapt2 manifest dump ---"
  MANIFEST_OK=1
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK" | grep -q 'resizeableActivity(.*)=true\|resizeableActivity(.*)=(type 0x12)0xffffffff' || { echo "FAIL: shipped APK's MainActivity is missing resizeableActivity=true"; MANIFEST_OK=0; }
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK" | grep -q 'defaultWidth' || { echo "FAIL: shipped APK's MainActivity <layout> is missing defaultWidth"; MANIFEST_OK=0; }
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK" | grep -i 'defaultWidth' | grep -q '400' || { echo "FAIL: shipped APK's <layout> defaultWidth is not 400dp"; MANIFEST_OK=0; }
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK" | grep -i 'defaultHeight' | grep -q '720' || { echo "FAIL: shipped APK's <layout> defaultHeight is not 720dp"; MANIFEST_OK=0; }
  printf '%s\n' "$MAIN_ACTIVITY_BLOCK" | grep -q 'gravity' || { echo "FAIL: shipped APK's <layout> is missing gravity"; MANIFEST_OK=0; }
  [ "$MANIFEST_OK" = "1" ] || exit 1
  echo "PASS: shipped APK's compiled manifest carries resizeableActivity=true and the <layout> hint (400dp/720dp + gravity) on MainActivity"
fi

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
# The window can be up before it has the input focus: wait for that fact, up to 30 s, instead of looking once. If it never
# comes, say which window holds the focus instead (run 51623087409 failed here and recorded nothing about that).
FOCUS_BEFORE=""
for i in $(seq 1 30); do
  FOCUS_BEFORE="$(focus_line)"
  [ -n "$FOCUS_BEFORE" ] && break
  sleep 1
done
echo "focus line mentioning MainActivity, before tunnel/update (after ${i} look(s)): $FOCUS_BEFORE"
if [ -z "$FOCUS_BEFORE" ]; then
  echo "--- what has the focus instead ---"
  adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep -E 'mCurrentFocus|mFocusedApp|mFocusedWindow|mTopFocusedDisplayId|Display: mDisplayId' || true
  adb shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity:' || true
  adb logcat -d -t 2000 2>/dev/null | tr -d '\r' | grep -E 'ANR in|FATAL EXCEPTION|Displayed |am_anr' | tail -20 || true
  echo "--- end ---"
  echo "FAIL: MainActivity isn't the focused window 30 s after launch -- cannot prove anything stays unchanged"
  exit 1
fi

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
same_focus "$FOCUS_BEFORE" "$FOCUS_AFTER" || {
  echo "FAIL: focus on MainActivity changed after tunnel start + update check ($FOCUS_BEFORE -> $FOCUS_AFTER)"
  adb logcat -d -v time 2>/dev/null | grep -E "ActivityTaskManager|ActivityManager: (Start|Killing)|WIN DEATH" | tail -40 || true
  exit 1; }
[ "$FOCUS_BEFORE" = "$FOCUS_AFTER" ] || echo "note: the window was made anew, same activity"
echo "PASS: tunnel start + update check left MainActivity's own focus unchanged"
