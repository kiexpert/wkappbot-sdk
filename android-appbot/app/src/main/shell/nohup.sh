#!/system/bin/sh
# `nohup` for the exec shell. Android apps already ignore SIGHUP, so the job is marked instead: the call's end keeps it.
WKSH_KEEP=1 exec /system/bin/toybox nohup "$@"
