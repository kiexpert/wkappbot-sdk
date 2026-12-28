#!/usr/bin/env bash
# Eye pipe QA (owner order 2026-12-09, "the Eye tick starts the daemon and skill commands go faster through the pipe on every OS").
# Usage: eye-pipe-timing.sh <wkappbot binary>
# 1. `eye tick` must exist: a core that answers "Unknown command" is a SKIP (exit 0), never a pass of the feature.
# 2. Seven `skill read on-load` runs with the daemon DOWN (eye stop first; the published Windows launcher only knows eye shutdown), then `eye tick` brings it up and seven more run.
#    Every run is timed end to end and runs with WKAPPBOT_PIPE_TRACE=1 so the trace line "[PIPE] route=eye|core cmd=VERB ms=N" is kept.
# 3. PASS only when every UP run printed route=eye and the median UP time is below the median DOWN time. Seven runs per side, the first (cold) run of each side dropped, medians of the other six compared (owner 2026-12-18 via the spokesman: more samples cut the jitter, the strict check stays).
#    What is compared is the ms of the "[PIPE]" line (2026-12-28, spokesman): the same span on both roads, from inside the program's Main to the command
#    being done, so process start and exit (tens of ms of runner noise on macOS) are outside it. Wall clock and startup= are printed as information.
# 4. An Eye that does not exit after `eye stop` keeps its lock, so no new one can start: that is reported by its pid, not as a timing red.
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
  # A fake core with a daemon: FAKE_MODE picks what it reports and how long each road takes on the wall clock.
  cat > "$d/fake" <<'PY'
#!/usr/bin/env python3
import os, sys, time
mode, st = os.environ["FAKE_MODE"], os.environ["FAKE_STATE"]
def has(n): return os.path.exists(os.path.join(st, n))
def mark(n, text="x"): open(os.path.join(st, n), "a").write(text)
a = sys.argv[1:]
if a[:2] in (["eye", "stop"], ["eye", "shutdown"]):
    mark("stopped"); print("eye: stopping pid=4242"); sys.exit(0)
if a[:2] == ["eye", "tick"]:
    if mode == "lingers" and has("stopped"):
        print("eye did not come up within 10 s: lock-held: another process holds %s/eye.sock.lock and nothing answers" % st); sys.exit(1)
    if has("stopped"): mark("restarted")
    print("eye: running pid=4242"); sys.exit(0)
up = has("restarted") or not has("stopped")
n = 0
if has("restarted"):
    mark("runs"); n = len(open(os.path.join(st, "runs")).read())
route = "eye" if up and not (mode == "one-core" and n == 3) else "core"
ms = (40 if mode == "pipe-slower" else 5) if up else 20
if mode == "wall-slower" and up: time.sleep(0.4)
sys.stderr.write("[PIPE] route=%s cmd=skill ms=%d client=fake\n" % (route, ms))
PY
  chmod +x "$d/fake"
  row() { # row <mode> <wanted rc> <wanted line>
    mkdir -p "$d/state-$1"
    out="$(FAKE_MODE="$1" FAKE_STATE="$d/state-$1" EYE_SETTLE=0 bash "$0" "$d/fake" 2>&1)"; rc=$?
    if [ "$rc" = "$2" ] && printf '%s\n' "$out" | grep -q "$3"; then echo "SELFTEST ok: $1"; else echo "SELFTEST FAIL: $1 rc=$rc"; printf '%s\n' "$out"; rm -rf "$d"; exit 1; fi
  }
  row wall-slower 0 '^PASS eye pipe is faster'
  row pipe-slower 1 '^FAIL: the UP runs are not faster'
  row one-core 1 '^FAIL: not every UP run printed route=eye'
  row lingers 1 '^FAIL lingering Eye'
  rm -rf "$d"; echo "SELFTEST PASS: two skips, pipe faster with a slower wall clock, pipe slower, a core-routed run and a lingering Eye"; exit 0
fi
BIN="$1"

timed() { # timed <label>: run `skill read on-load`, print "TIMING <label> ms=N rc=R" and the PIPE trace line it wrote
  python3 - "$BIN" "$1" "$EYE_ARGS" <<'PY'
import os, subprocess, sys, time
bin_, label, args = sys.argv[1], sys.argv[2], sys.argv[3].split()
env = dict(os.environ, WKAPPBOT_PIPE_TRACE="1")
# Windows cannot start a "#!" script itself (the self-test's fake core).
cmd = ([sys.executable] if os.name == "nt" and open(bin_, "rb").read(2) == b"#!" else []) + [bin_]
t = time.perf_counter()
p = subprocess.run(cmd + args, env=env, capture_output=True, text=True, timeout=120)
ms = int((time.perf_counter() - t) * 1000)
trace = [l for l in (p.stderr or "").splitlines() if l.startswith("[PIPE]")]
for l in (p.stderr or "").splitlines():
    if "startup=" in l:
        print("INFO %s %s" % (label, l))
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
settle() { sleep "${EYE_SETTLE:-$1}"; }
# A core from before the daemon feature answers `eye tick` with "eye: not running" and rc 0 and never starts one: that is
# "feature absent on this core" (SKIP). A core that has the feature starts the daemon, so a second tick must not say that.
settle 3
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
pre = [sys.executable] if os.name == "nt" and open(sys.argv[1], "rb").read(2) == b"#!" else []
p = subprocess.run(pre + sys.argv[1:], env=dict(os.environ, WKAPPBOT_PIPE_TRACE="1"), capture_output=True, text=True, timeout=120)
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

echo "--- daemon DOWN"
# Windows: the core answers `eye stop` with rc 0 and keeps the Eye (it is no stop verb there), so a `||` fallback never
# ran and the DOWN side measured the Eye. `eye shutdown` is the Windows verb; the portable cores know `eye stop`.
old_pid="$(printf '%s\n' "$out2" | sed -n 's/.*pid=\([0-9][0-9]*\).*/\1/p' | head -1)"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) stop_out="$("$BIN" eye shutdown 2>&1)"; stop_rc=$? ;;
  *) stop_out="$("$BIN" eye stop 2>&1)"; stop_rc=$?; [ "$stop_rc" = 0 ] || stop_out="$stop_out
$("$BIN" eye shutdown 2>&1)" ;;
esac
echo "eye stop: rc=$stop_rc (Eye before the stop: pid=${old_pid:-unknown})"; printf '%s\n' "$stop_out" | head -5
settle 2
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
pipe_ms() { printf '%s\n' "$1" | sed -n 's/^TRACE .*\[PIPE\].* ms=\([0-9][0-9]*\).*/\1/p' | head -1; }
wall_ms() { printf '%s\n' "$1" | sed -n 's/^TIMING [a-z0-9]* ms=\([0-9]*\).*/\1/p'; }
down_wall=(); up_wall=()
for i in 1 2 3 4 5 6 7; do eye_gone; l="$(timed down$i)"; echo "$l"; ALL_TIMINGS="$ALL_TIMINGS
$l"; down_ms+=("$(pipe_ms "$l")"); down_wall+=("$(wall_ms "$l")"); done

down_eye="$(printf '%s\n' "$ALL_TIMINGS" | grep -c '^TRACE down.*route=eye')"
[ "$down_eye" = 0 ] || { echo "FAIL: $down_eye of the 7 DOWN runs printed route=eye: an Eye was still up (or was started again), so there is no DOWN side to compare with"; exit 1; }

echo "--- daemon UP (eye tick)"
tick_out="$("$BIN" eye tick 2>&1)"; tick_rc=$?
printf '%s\n' "$tick_out"; echo "eye tick rc=$tick_rc"
if [ "$tick_rc" != 0 ] && [ "$tick_rc" != 2 ]; then
  lock="$(printf '%s\n' "$tick_out" | sed -n 's/.*another process holds \([^ ]*\.lock\).*/\1/p' | head -1)"
  if [ -n "$lock" ]; then
    holder=""; command -v lsof >/dev/null 2>&1 && holder="$(lsof -t "$lock" 2>/dev/null | tr '\n' ' ')"
    if [ -z "$holder" ] && [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then holder="$old_pid"; fi
    for h in $holder; do ps -o pid=,etime=,command= -p "$h" 2>/dev/null; done
    echo "FAIL lingering Eye: pid ${holder:-unknown (the one before the stop was ${old_pid:-unknown})} holds $lock after eye stop, so eye tick could not start a new one"; exit 1
  fi
  echo "FAIL eye tick exit code $tick_rc after eye stop: the Eye did not come up"; exit 1
fi
settle 3
up_ms=(); up_routes=0
for i in 1 2 3 4 5 6 7; do
  l="$(timed up$i)"; echo "$l"; ALL_TIMINGS="$ALL_TIMINGS
$l"
  up_ms+=("$(pipe_ms "$l")"); up_wall+=("$(wall_ms "$l")")
  printf '%s\n' "$l" | grep -q 'route=eye' && up_routes=$((up_routes+1))
done

bad="$(printf '%s\n' "$ALL_TIMINGS" | grep -c ' rc=[1-9]')"
[ "$bad" = 0 ] || { echo "FAIL: $bad of the fourteen skill read runs exited non-zero"; exit 1; }
# Seven runs per side; the first run of each side is cold (process and cache start) and is dropped, then the medians of the other six are compared.
echo "PER-RUN [PIPE] down ms: ${down_ms[*]}   up ms: ${up_ms[*]}"
echo "PER-RUN wall down ms (information): ${down_wall[*]}   up ms: ${up_wall[*]}"
for v in "${down_ms[@]}" "${up_ms[@]}"; do [ -n "$v" ] || { echo "FAIL: a run printed no [PIPE] ms"; exit 1; }; done
down_ms=("${down_ms[@]:1}"); up_ms=("${up_ms[@]:1}")
down_wall=("${down_wall[@]:1}"); up_wall=("${up_wall[@]:1}")
med() { printf '%s\n' "$@" | sort -n | awk '{a[NR]=$1} END {if (NR%2) print a[(NR+1)/2]; else printf "%d\n", (a[NR/2]+a[NR/2+1])/2}'; }
md="$(med "${down_ms[@]}")"; mu="$(med "${up_ms[@]}")"
echo "INFO wall clock medians: down $(med "${down_wall[@]}") ms, up $(med "${up_wall[@]}") ms"
echo "RESULT eye-pipe [PIPE] ms: down median ${md} ms, up median ${mu} ms (7 runs per side, first dropped), up runs with route=eye: ${up_routes}/7"
[ "$up_routes" = 7 ] || { echo "FAIL: not every UP run printed route=eye"; exit 1; }
# The owner spec is strict: the daemon-UP route must be FASTER. A reading of UP >= DOWN after seven runs is a real finding (the PER-RUN line and the
# [PIPE] trace lines above carry the per-run numbers), so the check is not loosened.
[ "$mu" -lt "$md" ] || { echo "FAIL: the UP runs are not faster than the DOWN runs (up ${mu} ms, down ${md} ms; per-run numbers in the PER-RUN line above)"; exit 1; }
echo "PASS eye pipe is faster with the daemon up on every run route=eye (down ${md} ms, up ${mu} ms)"
