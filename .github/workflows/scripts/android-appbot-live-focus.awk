# `dumpsys input` appends a frozen copy of its whole state after an app's ANR ("Input Dispatcher State at time of last
# ANR:", AOSP InputDispatcher.cpp), with a FocusedWindows block of its own. Only what comes before it is live.
#   awk -f this            the live window name(s) focused on display 0, one per line
#   awk -v want=anr -f this  the last ANR's time, reason and window, when the dump holds one
/Input Dispatcher State at time of last ANR:/ { stale = 1 }
want == "anr" {
    if (stale && /^[[:space:]]*(Time|Reason|Window): / && ++rows <= 3) { sub(/^[[:space:]]*/, ""); print }
    next
}
stale { next }
/^[[:space:]]*FocusedWindows:/ { section = 1; next }
section && !/^[[:space:]]*displayId=/ { section = 0 }
section && /^[[:space:]]*displayId=0, name=/ { sub(/^[[:space:]]*displayId=0, name=/, ""); print }
