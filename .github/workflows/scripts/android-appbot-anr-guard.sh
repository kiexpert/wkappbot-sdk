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
anr_guard_settle() {
  adb shell settings put global hide_error_dialogs 1 2>/dev/null || true
  adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1 || true
  echo "waiting for the launcher to own focus before the first launch..."
  for i in $(seq 1 60); do
    FOCUS="$(adb shell dumpsys window 2>/dev/null | grep -m1 'mCurrentFocus' || true)"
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
