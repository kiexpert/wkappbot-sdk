#!/usr/bin/env python3
"""Time a Claude Code hook until its stdout pipe reaches EOF (what the host waits for).

usage: hook-eof-time.py <bash> <hook.sh> <cwd> <limit-seconds>
Prints RESULT lines only: ms to EOF, ms to hook-process exit, and the hook's own lap marks.
EOF-after-exit gap > 0 means a background grandchild still holds the stdout pipe handle.
"""
import json, os, re, subprocess, sys, tempfile, time, threading

bash, hook, cwd, limit = sys.argv[1], sys.argv[2], sys.argv[3], float(sys.argv[4])
payload = json.dumps({
    "session_id": "qa-1201",
    "transcript_path": os.path.join(tempfile.gettempdir(), "hook-eof-transcript.jsonl"),
    "cwd": cwd, "hook_event_name": "UserPromptSubmit", "prompt": "hello",
})
open(os.path.join(tempfile.gettempdir(), "hook-eof-transcript.jsonl"), "a").close()
env = {k: v for k, v in os.environ.items() if k.lower() != "wkharness_agent_model"}
env.update( CLAUDE_PROJECT_DIR=cwd, WK_STOPWATCH="1", WK_STOPWATCH_VERBOSE="1")
trace = os.environ.get("HOOK_TRACE") == "1"
trace_file = os.path.join(tempfile.gettempdir(), "hook-eof-trace.txt")
env["HOOK_TRACE_FILE"] = trace_file if trace else ""
if trace: env["PS4"] = "@@ ${EPOCHREALTIME} ${BASH_SOURCE##*/}:${LINENO} "
errf = tempfile.TemporaryFile()
TRACE_SH = 'exec 7>"$HOOK_TRACE_FILE"; BASH_XTRACEFD=7; PS4="@@ \\${EPOCHREALTIME} \\${BASH_SOURCE##*/}:\\${LINENO} "; set -x; . "$1"'
t0 = time.perf_counter()
p = subprocess.Popen([bash] + (["-c", TRACE_SH, "hook", hook] if trace else [hook]), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errf, cwd=cwd, env=env)
p.stdin.write(payload.encode()); p.stdin.close()
out = []; t_eof = [None]
def rd():
    out.append(p.stdout.read()); t_eof[0] = time.perf_counter()
th = threading.Thread(target=rd, daemon=True); th.start()
t_exit = None
while time.perf_counter() - t0 < limit:
    if t_exit is None and p.poll() is not None: t_exit = time.perf_counter()
    if t_eof[0] is not None: break
    time.sleep(0.005)
ms = lambda t: "NONE" if t is None else str(int((t - t0) * 1000))
status = "EOF" if t_eof[0] is not None else "TIMEOUT"
warn_n = sum(1 for l in b"".join(out).decode("utf-8", "replace").splitlines() if re.match(r"(not on main:|on main:|land skills on main:)", l))
print(f"RESULT eof_ms={ms(t_eof[0])} exit_ms={ms(t_exit)} status={status} rc={p.returncode} limit_s={int(limit)} not_on_main_lines={warn_n}")
errf.seek(0)
text = (errf.read().decode("utf-8", "replace") + b"".join(out).decode("utf-8", "replace"))
laps = [l.strip() for l in text.splitlines() if re.search(r"lap|stopwatch|\bms\b|\d+ms", l, re.I)]
print(f"LAPS {len(laps)} lines")
for l in laps[:60]: print("LAP", l[:200])
if trace:
    text = open(trace_file, encoding="utf-8", errors="replace").read()
    st = []
    for l in text.splitlines():
        m = re.match(r"^@+ (\d+)\.(\d+) (\S+)", l)
        if m: st.append((int(m.group(1)) * 1000000 + int(m.group(2)[:6].ljust(6, "0")), m.group(3)))
    d = sorted(((st[i + 1][0] - st[i][0]) // 1000, st[i][1]) for i in range(len(st) - 1))[::-1]
    BUILTIN = set("exec echo printf read cd export local return if then else elif fi for do done while until case esac in test [ [[ ]] ]] : true false exit set unset shift eval source . declare typeset readonly command type trap wait kill break continue let alias getopts { } ( ) ! function".split())
    cnt = {}
    for l in text.splitlines():
        m = re.match(r"^@+ \S+ \S+ (\S+)", l)
        if not m: continue
        c = m.group(1)
        if c in BUILTIN or "=" in c or c.startswith(("$", "(", "{", "[")): continue
        cnt[os.path.basename(c)] = cnt.get(os.path.basename(c), 0) + 1
    print(f"EXTERNALS {sum(cnt.values())} traced non-builtin command words (lower bound of process starts; subshells uncounted): " + ", ".join(f"{k}={v}" for k, v in sorted(cnt.items(), key=lambda x: -x[1])[:15]))
    print(f"STAGES {len(st)} traced commands; slowest gaps (ms, hook-line the gap follows):")
    for ms_, where in d[:14]: print(f"STAGE {ms_}ms after {where}")
sys.exit(0)
