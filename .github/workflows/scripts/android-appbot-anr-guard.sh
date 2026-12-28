# Sourced (not executed) by android-appbot-mcp-check.sh, android-appbot-screenshot-check.sh,
# and android-appbot-upgrade-proof-check.sh. Owner-directed fix (spokesman relay, 2026-11-29)
# after the recurring "Pixel Launcher isn't responding" ANR hit all three emulator jobs across
# runs 46243485109, 46252957748, 46262379380, 46263284127, 46264865992 and 46265666030 -- raising
# the in-script retry budget and the emulator's RAM each made no measurable difference, because
# neither one addresses why the dialog appears in the first place.
#
# anr_guard_settle: call once, right after `adb wait-for-device`, before the very first app
# launch in each script.
#   (1) hide_error_dialogs suppresses ANR/crash dialogs system-wide (Android 10+) -- Pixel
#       Launcher's own watchdog can still fire, but the dialog itself never takes the foreground
#       and swallows input, which is the actual thing breaking every one of these jobs.
#   (2) a CLOSE_SYSTEM_DIALOGS broadcast clears anything already on screen from a slow boot.
#   (3) poll dumpsys window for the launcher actually owning focus, instead of a fixed sleep --
#       sys.boot_completed=1 (what the emulator-runner action itself waits for) only means the
#       kernel/zygote finished, not that the launcher's own UI thread has settled.
# Foreground component, one line. `dumpsys window` can print several mCurrentFocus lines (a stale
# launcher entry first, the real window after it): run 48168063433 grepped the first and judged the
# step1 tap a failure for 90 s while com.android.settings was the resumed activity the whole time.
# topResumedActivity is the authoritative answer; the last mCurrentFocus is only a fallback.
top_focus_line() {
  local t
  t="$(adb shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 'topResumedActivity=' | sed 's/^ *//' || true)"
  if [ -z "$t" ] || echo "$t" | grep -q "topResumedActivity=null"; then
    t="$(adb shell dumpsys window 2>/dev/null | tr -d '\r' | grep 'mCurrentFocus' | tail -1 | sed 's/^ *//' || true)"
  fi
  [ -n "$t" ] || t="mCurrentFocus=null"
  printf '%s\n' "$t"
}
anr_guard_settle() {
  adb shell settings put global hide_error_dialogs 1 2>/dev/null || true
  adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1 || true
  echo "waiting for the launcher to own focus before the first launch..."
  for i in $(seq 1 60); do
    FOCUS="$(top_focus_line)"
    case "$FOCUS" in
      *launcher*|*Launcher*) echo "launcher has focus after ${i}s: $FOCUS"; return 0 ;;
    esac
    sleep 1
  done
  echo "launcher never reported focus within 60s (last seen: $FOCUS) -- proceeding anyway"
}

# anr_guard_close_dialogs: call inside a relaunch loop, right before re-issuing the launch
# command -- a second line of defense alongside hide_error_dialogs, in case a dialog already
# rendered before the setting took effect.
anr_guard_close_dialogs() {
  adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1 || true
}

# anr_guard_disable_launcher: last resort, called only after a relaunch loop's own budget is
# mostly spent and the ANR keeps recurring regardless. This script's own app is the only thing
# any of these jobs ever need in the foreground -- none of them interact with the Home screen
# launcher itself -- so taking Pixel Launcher out of the HOME role entirely removes the one
# component that keeps wedging, rather than continuing to fight it.
anr_guard_disable_launcher() {
  echo "disabling com.google.android.apps.nexuslauncher as a last resort (stock Launcher3 takes HOME)"
  adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher 2>/dev/null || true
}

# dismiss_anr_and_relaunch: call in a poll loop after any `adb shell am start` of $PKG/$NS --
# detects the ANR dialog and recovers by relaunching, rather than letting one flaky boot fail the
# whole check. Needs $PKG, $NS and a tap_if_present() already defined by the caller (every script
# that uses this already has both, for its own UI taps). Optional $1: a display id to relaunch on
# (`am start --display $1 ...`) instead of the default display -- only
# android-appbot-dex-window-check.sh's secondary-display launches pass it; every other caller
# omits it and gets the default display, unchanged from before this was shared.
#
# Consolidated 2026-11-29 (spokesman relay) from two identical local copies (mcp-check.sh,
# dex-window-check.sh) that diverged only in that one --display argument -- the history below is
# carried over verbatim from mcp-check.sh's copy, the budget's own escalation record.
#
# Real run 46243485109 (2026-11-29, post-merge main build): the ANR fired again right after
# "Wait" was tapped, twice in a row -- a sustained-load runner keeps re-tripping the launcher's
# own watchdog faster than 3 attempts can clear, not a single blip. Raised to 5 attempts with a
# longer settle sleep (3s instead of 2s) before the next check -- still not enough on PR 664's
# run 46252957748: the whole 5-attempt budget was exhausted TWICE back to back ("Warning:
# Activity not started, intent has been delivered to currently running top-most instance" on
# every relaunch shows tapping "Wait" never actually reaches our app -- the launcher itself
# stays wedged). Force-stopping the launcher process (not just dismissing its dialog) gives it
# an actual clean restart instead of repeatedly re-showing the same stuck ANR.
#
# Still not enough on main run 46262379380 (2026-11-29, post-merge of PR 667): the 5-attempt
# budget was exhausted TWICE back to back again, identical signature, even with force-stop
# already in place -- force-stopping nexuslauncher's process doesn't by itself dismiss an ANR
# dialog the system has already put on screen above our app; it only stops the process from
# re-showing a NEW one on the next launch. Added a HOME keyevent before the relaunch so the
# foreground stack is actually cleared (not just the stale dialog's owner process), raised the
# budget to 8 attempts, and lengthened the settle sleep to 4s -- a loaded, software-rendered
# (swiftshader) emulator is simply slower than the old budget assumed, not a single-blip flake.
#
# Still recurred on runs 46263284127, 46264865992 and 46265666030 -- including on jobs this
# retry loop doesn't even run in (ui-screenshots has its own copy, and still hit the identical
# signature), which ruled out retry budget and emulator RAM as the fix entirely: neither
# addresses why the dialog appears, only how many times we ask for it to go away. Owner-directed
# fix: hide_error_dialogs (set once in anr_guard_settle, before the first launch) stops the
# dialog from taking the foreground at all; anr_guard_close_dialogs clears anything that still
# rendered before that setting took effect; and after more than half the budget is spent with no
# recovery, disabling the launcher entirely removes the one component that keeps wedging --
# neither this script nor the app under test ever needs Home's own launcher UI.
dismiss_anr_and_relaunch() {
  local display_args=()
  [ -n "${1:-}" ] && display_args=(--display "$1")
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
    adb shell am start "${display_args[@]}" -n $PKG/$NS.MainActivity
    sleep 4
  done
}
