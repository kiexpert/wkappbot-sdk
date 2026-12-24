#!/usr/bin/env bash
# Eye pipe QA (owner order 2026-12-09, "the Eye tick starts the daemon and skill commands go faster through the pipe on every OS").
# Usage: eye-pipe-timing.sh <wkappbot binary>
# 1. `eye tick` must exist: a core that answers "Unknown command" is a SKIP (exit 0), never a pass of the feature.
# The strict rule is judged on a command that loads the skill store (`skill search`), where a warm Eye has something to
# save; `skill read on-load` is so light that the two sides can tie, so its numbers are printed for information only.
# 2. Seven runs with the daemon DOWN (eye stop first; the published Windows launcher only knows eye shutdown), then `eye tick` brings it up and seven more run.
#    Every run is timed end to end and runs with WKAPPBOT_PIPE_TRACE=1 so the trace line "[PIPE] route=eye|core cmd=VERB ms=N" is kept.
# 3. PASS only when every UP run printed route=eye and the median UP time is below the median DOWN time. Seven runs per side, the first (cold) run of each side dropped, medians of the other six compared (owner 2026-12-18 via the spokesman: more samples cut the jitter, the strict check stays).
# Tick exit codes: 0 up, 2 busy and skipped, 1 failed. All six timings and every trace line are printed.
set -u

# No argument = self-test (the CI script self-test runs every changed script this way): the two SKIP paths against fake cores.
if [ "$#" -eq 0 ]; then
  d="$(mktemp -d)"
  printf '#!/bin/sh\necho "Unknown command: eye"\nexit 1\n' > "$d/absent"
  printf '#!/bin/sh\ncase "$1 $2" in "eye tick") echo "eye: not running"; exit 0;; *) exit 1;; esac\n' > "$d/oldcore"
  chmod +x "$d/absent" "$d/oldcore"
  for c in absent oldcore; do
    out="$(bash "$0" "$d/$c" 2>&1)"; rc=$?
    if [ "$rc" = 0 ] && printf '%s\n' "$out" | grep -q '^SKIP'; then echo "SELFTEST ok: $c -> SKIP"; else echo "SELFTEST FAIL: $c rc=$rc"; printf '%s\n' "$out"; rm -rf "$d"; exit 1; fi
  done
  rm -rf "$d"; echo "SELFTEST PASS: a core without the eye verb and a pre-feature core are both skipped"; exit 0
fi
BIN="$1"

timed() { # timed <label>: run `skill read on-load`, print "TIMING <label> ms=N rc=R" and the PIPE trace line it wrote
  python3 - "$BIN" "$1" "$EYE_ARGS" <<'PY'
import os, subprocess, sys, time
bin_, label, args = sys.argv[1], sys.argv[2], sys.argv[3].split()
env = dict(os.environ, WKAPPBOT_PIPE_TRACE="1")
t = time.perf_counter()
p = subprocess.run([bin_] + args, env=env, capture_output=True, text=True, timeout=120)
ms = int((time.perf_counter() - t) * 1000)
trace = [l for l in (p.stderr or "").splitlines() if l.startswith("[PIPE]")]
print("TIMING %s ms=%d rc=%d" % (label, ms, p.returncode))
print("TRACE %s %s" % (label, trace[-1] if trace else "(no [PIPE] line)"))
if p.returncode != 0:
    print("OUTPUT %s %s" % (label, " | ".join(((p.stdout or "") + (p.stderr or "")).strip().splitlines()[:3])[:300]))
PY
}

out="$("$BIN" eye tick 2>&1)"; rc=$?
echo "eye tick probe: rc=$rc"; printf '%s\n' "$out" | head -5
case "$out" in
  *"Unknown command"*|*"unknown command"*) echo "SKIP eye verb absent on this core (answers Unknown command); the harness skips the tick the same way"; exit 0;;
esac
[ "$rc" = 0 ] || [ "$rc" = 2 ] || { echo "FAIL eye tick exit code $rc (0 up, 2 busy, 1 failed)"; exit 1; }
# A core from before the daemon feature answers `eye tick` with "eye: not running" and rc 0 and never starts one: that is
# "feature absent on this core" (SKIP). A core that has the feature starts the daemon, so a second tick must not say that.
sleep 3
out2="$("$BIN" eye tick 2>&1)"; rc2=$?
echo "eye tick again: rc=$rc2 $(printf '%s' "$out2" | head -1)"
case "$out2" in
  *"not running"*) echo "SKIP eye tick does not start a daemon on this core (pre-feature core, answers 'not running'); the leg goes live when a core with the daemon is published"; exit 0;;
esac

# Which command is timed: `skill read on-load` when the core has that skill, else `skill list` (a bare runner has no on-load skill).
# And is there a trace line at all? A launcher or core that predates WKAPPBOT_PIPE_TRACE prints no "[PIPE]" line: that is a SKIP,
# the same staging rule as above (the leg goes live when a build with the route line is published).
probe() { # probe <args...>: print "<rc> <number of [PIPE] lines>"
  python3 - "$BIN" "$@" <<'PY'
import os, subprocess, sys
p = subprocess.run([sys.argv[1]] + sys.argv[2:], env=dict(os.environ, WKAPPBOT_PIPE_TRACE="1"), capture_output=True, text=True, timeout=120)
print(p.returncode, sum(1 for l in (p.stderr or "").splitlines() if l.startswith("[PIPE]")))
PY
}
EYE_ARGS="skill read on-load"
read -r prc ppipe <<<"$(probe $EYE_ARGS)"
if [ "$prc" != 0 ]; then EYE_ARGS="skill list"; read -r prc ppipe <<<"$(probe $EYE_ARGS)"; fi
echo "timed command: wkappbot $EYE_ARGS (probe rc=$prc, [PIPE] lines=$ppipe)"
if [ "$ppipe" = 0 ]; then
  echo "SKIP no [PIPE] route line from this build (it predates WKAPPBOT_PIPE_TRACE); the leg goes live when a build with the route line is published"; exit 0
fi

med() { printf '%s\n' "$@" | sort -n | awk '{a[NR]=$1} END {if (NR%2) print a[(NR+1)/2]; else printf "%d\n", (a[NR/2]+a[NR/2+1])/2}'; }
measure() { # measure <args...>: 7 runs with the daemon down, 7 with it up; sets md, mu and up_routes
EYE_ARGS="$*"
echo "=== measured command: wkappbot $EYE_ARGS"
echo "--- daemon DOWN"
# Windows: the core answers `eye stop` with rc 0 and keeps the Eye (it is no stop verb there), so a `||` fallback never
# ran and the DOWN side measured the Eye. `eye shutdown` is the Windows verb; the portable cores know `eye stop`.
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) "$BIN" eye shutdown >/dev/null 2>&1 ;;
  *) "$BIN" eye stop >/dev/null 2>&1 || "$BIN" eye shutdown >/dev/null 2>&1 ;;
esac
sleep 2
# Windows: a command starts an Eye again by itself, and a shut-down Eye takes a while to leave. Before every DOWN run,
# shut it down and wait until no core process is left, so that the run really measures the daemon-down road.
eye_gone() {
  case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) ;; *) return 0 ;; esac
  "$BIN" eye shutdown >/dev/null 2>&1
  for w in $(seq 1 60); do
    tasklist //FI "IMAGENAME eq wkappbot-core.exe" 2>/dev/null | grep -qi wkappbot-core || return 0
    [ $((w % 10)) = 0 ] && "$BIN" eye shutdown >/dev/null 2>&1
    sleep 0.5
  done
  echo "note: a core process is still running 30 s after eye shutdown:"
  powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='wkappbot-core.exe'\" | ForEach-Object { '  pid ' + \$_.ProcessId + ' parent ' + \$_.ParentProcessId + ' ' + (\$_.CommandLine -replace '^.*wkappbot-core\\.exe\"?', '') }"
}
down_ms=(); ALL_TIMINGS=""
for i in 1 2 3 4 5 6 7; do eye_gone; l="$(timed down$i)"; echo "$l"; ALL_TIMINGS="$ALL_TIMINGS
$l"; down_ms+=("$(printf '%s\n' "$l" | sed -n 's/^TIMING [a-z0-9]* ms=\([0-9]*\).*/\1/p')"); done

down_eye="$(printf '%s\n' "$ALL_TIMINGS" | grep -c '^TRACE down.*route=eye')"
[ "$down_eye" = 0 ] || { echo "FAIL: $down_eye of the 7 DOWN runs printed route=eye: an Eye was still up (or was started again), so there is no DOWN side to compare with"; exit 1; }

echo "--- daemon UP (eye tick)"
"$BIN" eye tick; echo "eye tick rc=$?"; sleep 3
up_ms=(); up_routes=0
for i in 1 2 3 4 5 6 7; do
  l="$(timed up$i)"; echo "$l"; ALL_TIMINGS="$ALL_TIMINGS
$l"
  up_ms+=("$(printf '%s\n' "$l" | sed -n 's/^TIMING [a-z0-9]* ms=\([0-9]*\).*/\1/p')")
  printf '%s\n' "$l" | grep -q 'route=eye' && up_routes=$((up_routes+1))
done

bad="$(printf '%s\n' "$ALL_TIMINGS" | grep -c ' rc=[1-9]')"
[ "$bad" = 0 ] || { echo "FAIL: $bad of the fourteen runs exited non-zero"; exit 1; }
# Seven runs per side; the first run of each side is cold (process and cache start) and is dropped, then the medians of the other six are compared.
echo "PER-RUN down ms: ${down_ms[*]}   up ms: ${up_ms[*]}"
down_ms=("${down_ms[@]:1}"); up_ms=("${up_ms[@]:1}")
md="$(med "${down_ms[@]}")"; mu="$(med "${up_ms[@]}")"
echo "RESULT eye-pipe: down median ${md} ms, up median ${mu} ms (7 runs per side, first dropped), up runs with route=eye: ${up_routes}/7"
[ "$up_routes" = 7 ] || { echo "FAIL: not every UP run printed route=eye"; exit 1; }
# The owner spec is strict: the daemon-UP route must be FASTER. A reading of UP >= DOWN after seven runs is a real finding (the PER-RUN line and the
# [PIPE] trace lines above carry the per-run numbers), so the check is not loosened.
}
light="$EYE_ARGS"
measure $light
echo "INFO light command '$light' (not judged): down median ${md} ms, up median ${mu} ms"
heavy="skill search eye"
read -r prc ppipe <<<"$(probe $heavy)"
[ "$prc" = 0 ] || { echo "FAIL '$heavy' exits $prc"; exit 1; }
measure $heavy
[ "$mu" -lt "$md" ] || { echo "FAIL: the UP runs are not faster than the DOWN runs (up ${mu} ms, down ${md} ms; per-run numbers in the PER-RUN line above)"; exit 1; }
echo "PASS eye pipe is faster with the daemon up on every run route=eye (down ${md} ms, up ${mu} ms)"
