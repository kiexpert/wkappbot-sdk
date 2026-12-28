#!/bin/sh
# Rows for android-appbot-live-focus.awk on made-up `dumpsys input` text; no device needed.
set -eu
awk_file="$(dirname "$0")/android-appbot-live-focus.awk"
live='  FocusedDisplayId: 0
  FocusedWindows:
    displayId=0, name='\''369b96f com.android.settings/com.android.settings.Home'\''
  TouchStates: <no displays touched>'
stale='
Input Dispatcher State at time of last ANR:
  ANR:
    Time: 2026-01-01 00:00:00.000
    Reason: did not respond to an input event
    Window: 18ea1af example.app/example.app.OldActivity
  FocusedWindows:
    displayId=0, name='\''18ea1af example.app/example.app.OldActivity'\''
  Time: a later line that is not part of the ANR header'
want="'369b96f com.android.settings/com.android.settings.Home'"
failed=0
row() { if [ "$2" = "$3" ]; then echo "PASS $1"; else echo "FAIL $1: got [$2]"; failed=1; fi; }
row "a dump with no ANR gives the live window" "$(printf '%s\n' "$live" | awk -f "$awk_file")" "$want"
row "the last-ANR copy is not read" "$(printf '%s\n%s\n' "$live" "$stale" | awk -f "$awk_file")" "$want"
row "two live windows stay two" "$(printf '%s\n' "$live" | sed "s/^    displayId=0, name=.*/&\n&/" | awk -f "$awk_file" | wc -l | tr -d ' ')" 2
row "no ANR, no note" "$(printf '%s\n' "$live" | awk -v want=anr -f "$awk_file")" ""
row "the ANR note has time, reason and window" "$(printf '%s\n%s\n' "$live" "$stale" | awk -v want=anr -f "$awk_file")" "Time: 2026-01-01 00:00:00.000
Reason: did not respond to an input event
Window: 18ea1af example.app/example.app.OldActivity"
exit $failed
