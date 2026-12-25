#!/usr/bin/env bash
# wksh QA for one OS: wksh-aot-qa.sh <path to wksh> <path to wkappbot> [eye]
# 10-run median of `wksh -c true` against bash (Git bash on Windows): red when wksh is slower.
# One own-command row with the Eye running.
set -u
wksh="$1"; wk="$2"; bad=0
med() { python3 - "$@" <<'PY'
import subprocess, sys, time, statistics
t = []
for _ in range(10):
    a = time.perf_counter(); r = subprocess.run(sys.argv[1:], stdin=subprocess.DEVNULL); t.append((time.perf_counter() - a) * 1000)
    if r.returncode: sys.exit('nonzero exit')
print('%.1f' % statistics.median(t))
PY
}
bashbin=$(command -v bash)
for i in 1 2 3; do "$wksh" -c true; bash -c true; done   # warm the file cache for both alike
w=$(med "$wksh" -c true) || { echo "FAIL start: wksh -c true did not exit 0"; exit 1; }
b=$(med "$bashbin" -c true) || { echo "FAIL start: bash -c true did not exit 0"; exit 1; }
if python3 -c "import sys; sys.exit(0 if $w <= $b else 1)"; then echo "PASS start median wksh=${w}ms bash=${b}ms"; else echo "FAIL start median wksh=${w}ms bash=${b}ms (wksh slower)"; bad=1; fi
"$wk" eye start >/dev/null 2>&1; sleep 10
out=$("$wksh" -c 'wkappbot --version' 2>&1); rc=$?
if [ "$rc" = 0 ] && printf '%s' "$out" | grep -q 'wkappbot v[0-9]'; then echo "PASS own command with the Eye running (rc=0)"; else echo "FAIL own command with the Eye running (rc=$rc)"; bad=1; fi
echo "median with the Eye running: wksh=$(med "$wksh" -c true)ms"
"$wk" eye stop >/dev/null 2>&1
exit $bad
