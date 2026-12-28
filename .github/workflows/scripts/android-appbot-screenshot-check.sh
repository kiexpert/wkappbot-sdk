#!/usr/bin/env bash
# Runs inside the ui-screenshots job: installs the debug APK, forces the emulator to exactly
# 360dp width (independent of the AVD profile's own resolution/density), and captures the Consent
# and Home screens in both light and dark mode. Screenshots land in $OUT for the caller to upload
# as a build artifact -- this is the required proof for the Compose Material 3 redesign, not a
# pass/fail functional check (that is android-appbot-mcp-check.sh, left untouched by this script).
set -eu
# Guard for the generic cross-repo Script Self-Test harness, same reasoning as
# android-appbot-mcp-check.sh's own guard: this script needs the emulator-runner job's adb and
# the apk/*.apk build-apk produces, neither of which exist outside that job.
if ! command -v adb >/dev/null 2>&1; then
  echo "SKIP: no adb on PATH -- this script only runs inside the android-appbot-build.yml ui-screenshots job"
  exit 0
fi
PKG=kr.kivilab.appbot.debug
NS=kr.kivilab.appbot
APK="$(ls apk/*.apk | head -n 1)"
OUT="${OUT:-screenshots}"
mkdir -p "$OUT"

adb wait-for-device
# shellcheck source=android-appbot-anr-guard.sh
source "$(dirname "$0")/android-appbot-anr-guard.sh"
anr_guard_settle
adb install -r "$APK"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

# 160dpi (mdpi) makes 1dp == 1px, so a 360x720 framebuffer is exactly 360dp wide -- independent of
# whatever density/resolution this job's AVD profile actually ships.
adb shell wm density 160
adb shell wm size 360x720
sleep 2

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
# $1: the exact "adb shell am start ..." command to re-run on each retry (consistency with
# android-appbot-mcp-check.sh's own dismiss_anr_and_relaunch, which found that just tapping
# "Wait" on a loaded runner never un-sticks the launcher -- it force-stops the wedged launcher
# process too, and actually relaunches our activity, not just dismisses the dialog and hopes).
dismiss_anr() {
  local relaunch_cmd="$1"
  for i in 1 2 3 4 5; do
    adb shell rm -f /sdcard/ui.xml; rm -f ui.xml   # a failed dump must not leave the previous screen to be read again
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    grep -q "isn.t responding" ui.xml 2>/dev/null || return 0
    echo "ANR dialog detected (attempt $i/5), dismissing and relaunching..."
    tap_if_present "Wait" || tap_if_present "Close app" || true
    anr_guard_close_dialogs
    adb shell am force-stop com.google.android.apps.nexuslauncher 2>/dev/null || true
    if [ "$i" -eq 3 ]; then
      anr_guard_disable_launcher
    fi
    sleep 3
    eval "$relaunch_cmd"
    sleep 3
  done
}
tap_by_resid_required() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null
  adb pull /sdcard/ui.xml ui.xml >/dev/null
  coords="$(python3 - "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
want = sys.argv[1]
for n in ET.parse("ui.xml").iter("node"):
    if (n.get("resource-id") or "") == want:
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2)
        break
else:
    print("--- ui.xml ---", file=sys.stderr)
    print(open("ui.xml", encoding="utf-8").read(), file=sys.stderr)
    sys.exit("resource-id not found: " + want)
PY
)"
  adb shell input tap $coords
}
capture() {
  adb shell screencap -p /sdcard/shot.png
  adb pull /sdcard/shot.png "$OUT/$1" >/dev/null
  echo "captured $OUT/$1"
}

for MODE_PAIR in "no light" "yes dark"; do
  set -- $MODE_PAIR
  NIGHT="$1"; MODE="$2"

  adb shell cmd uimode night "$NIGHT"
  sleep 2

  # debug_force_consent (debug-build-only, see MainActivity.applyDebugIntentOverrides) always
  # shows the Consent screen, independent of whether a prior pass already acknowledged it.
  CONSENT_LAUNCH="adb shell am start -n $PKG/$NS.MainActivity --ez debug_force_consent true --ez debug_skip_first_setup true"
  eval "$CONSENT_LAUNCH"
  sleep 3
  dismiss_anr "$CONSENT_LAUNCH"
  capture "consent-$MODE.png"

  tap_by_resid_required "consent_continue_button"
  sleep 2
  dismiss_anr "adb shell am start -n $PKG/$NS.MainActivity"
  capture "home-$MODE.png"

  # Home collapsed is the shot above; "고급 설정" expands every control the old Settings screen held, inline (owner 2026-12-18: one screen only).
  # Make sure the section is EXPANDED, whatever state the app came back in (the light pass leaves it expanded and scrolled, and a night-mode switch
  # restores saved state): read the state from the dump (the row's own text, or an expanded-only control on screen), tap only when it is collapsed.
  advanced_state() {
    adb shell rm -f /sdcard/ui.xml; rm -f ui.xml   # a failed dump must not leave the previous screen to be read again
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || { echo none; return; }
    python3 - <<'PY'
import xml.etree.ElementTree as ET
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
  EXPANDED=""
  for i in $(seq 1 20); do
    st="$(advanced_state)"
    echo "expand step $i: state=$st"
    case "$st" in
      open_visible|open_clipped|open_hidden) EXPANDED=1; break ;;
      closed_clipped) adb shell input swipe 180 260 180 560 300; sleep 1 ;;
      closed) tap_by_resid_required "home_advanced_toggle"; sleep 1 ;;
      *) if [ "$i" -le 10 ]; then adb shell input swipe 180 260 180 560 300; else adb shell input swipe 180 560 180 260 300; fi; sleep 1 ;;
    esac
  done
  [ -n "$EXPANDED" ] || { echo "FAIL: could not expand 고급 설정 in $MODE mode"; exit 1; }
  # collect from the top of the list
  for _ in $(seq 1 12); do adb shell input swipe 180 260 180 560 200; done; sleep 1
  capture "home-advanced-$MODE.png"
  # Scroll through the expanded section collecting every resource-id, then require the whole old-Settings inventory (and the update card).
  : > "$OUT/ids-$MODE.txt"
  # Flake fix (red runs 50521342105/50533350931 missed a different control each time): a failed dump used to be skipped silently and a 300 px step
  # can jump over a row. Each look now retries its dump until it parses with nodes, steps are shorter, and the list is swept down AND back up.
  collect_ids() {
    for try in 1 2 3 4; do
      adb shell rm -f /sdcard/ui.xml; rm -f ui.xml   # a failed dump must not leave the previous screen to be read again
      adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
      adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
      if python3 - >> "$OUT/ids-$MODE.txt" <<'PY'
import sys
import xml.etree.ElementTree as ET
try:
    nodes = list(ET.parse("ui.xml").iter("node"))
except Exception:
    sys.exit(1)
if not nodes: sys.exit(1)
for n in nodes:
    if n.get("resource-id"): print(n.get("resource-id"))
PY
      then return 0; fi
      sleep 1
    done
    echo "warn: no readable UI dump after 4 tries" >&2
  }
  for _ in $(seq 1 40); do collect_ids; adb shell input swipe 180 520 180 300 300; sleep 1; done
  for _ in $(seq 1 40); do collect_ids; adb shell input swipe 180 300 180 520 300; sleep 1; done
  capture "home-advanced-scrolled-$MODE.png"
  python3 - "$OUT/ids-$MODE.txt" <<'PY'
import sys
ids = set(open(sys.argv[1], encoding="utf-8").read().split())
exact = ["chatgpt_generate_code", "core_check_button", "device_bridge_card", "device_bridge_copy_key", "device_bridge_toggle",
         "settings_add_token_button", "settings_add_token_field", "settings_ai_notifications_button", "settings_mcp_update_switch",
         "settings_skip_ad_switch", "settings_update_install_button", "settings_video_ad_card"]
# token_revoke_* exists only with more than one token (the old Settings screen had the same rule); the toggle scrolls out of view once expanded.
prefix = ["token_copy_", "token_rotate_"]
missing = [t for t in exact if t not in ids] + [p for p in prefix if not any(i.startswith(p) for i in ids)]
if missing:
    print("ids seen: " + ", ".join(sorted(ids)))
    sys.exit("FAIL: controls of the old Settings screen not found on Home after expanding 고급 설정: " + ", ".join(missing))
print("PASS: every old Settings control found on Home after the expand (%d ids seen)" % len(ids))
PY
done

echo "PASS: captured consent/home (collapsed + 고급 설정 expanded + scrolled: tokens, connected clients) screens in light and dark mode at 360dp width -> $OUT"
ls -la "$OUT"
