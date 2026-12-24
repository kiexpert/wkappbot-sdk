"""Emulator rows beside android-appbot-wksh-rows.py: data safety, work started on purpose, python3 and node.

Imported by the rows script, which passes itself in as `app` (adb, call, exec_, row, says, PKG). Run directly it does nothing.
"""
import json
import os
import sys
import tempfile
import time

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import android_appbot_wksh_bytes as data_rows  # noqa: E402


def work_folder(path):
    return path.endswith("/Documents") or path.endswith("/files/work")


def processes(app, text):
    """PIDs of the app's processes whose command line holds `text`."""
    found = []
    for line in app.adb("shell", "ps", "-A", "-o", "PID,ARGS").decode(errors="replace").splitlines():
        pid, _, args = line.strip().partition(" ")
        if pid.isdigit() and text in args:
            found.append(int(pid))
    return found


def end(app, *texts):
    for text in texts:
        for pid in processes(app, text):
            app.adb("shell", "run-as", app.PKG, "kill", "-9", str(pid))


class AppShell:
    """The backend of the data rows: files in the app's files folder (the shell's HOME), commands through exec."""

    def __init__(self, app):
        self.app = app

    def put(self, name, content):
        with tempfile.NamedTemporaryFile() as source:
            source.write(content)
            source.flush()
            self.app.adb("push", source.name, "/data/local/tmp/put.bin", check=True)
        self.app.adb("shell", "cat /data/local/tmp/put.bin | run-as %s sh -c 'cat > files/%s'" % (self.app.PKG, name), check=True)
        if self.get(name) != content:
            raise SystemExit("FAIL: the test file %s did not reach the app" % name)

    def get(self, name):
        if self.app.adb("shell", "run-as %s sh -c '[ -f files/%s ] && echo yes'" % (self.app.PKG, name)).strip() != b"yes":
            return None
        return self.app.adb("exec-out", "run-as", self.app.PKG, "cat", "files/" + name)

    def run(self, source):
        return self.app.exec_(source)


def detached_rows(app):
    def survives(job, mark):
        def check():
            a = app.exec_("%s sleep %d >/dev/null 2>&1 & echo started" % (job, mark))
            time.sleep(3)
            alive = len(processes(app, "sleep %d" % mark))
            end(app, "sleep %d" % mark)
            if a.get("stdout") != "started\n" or a.get("timedOut") or alive != 1:
                return "%d alive: %s" % (alive, a)
        return check
    app.row("a nohup job outlives its call", survives("nohup", 9951))
    app.row("a setsid job outlives its call", survives("setsid", 9952))

    def time_limit():
        a = app.exec_("nohup sleep 9953 >/dev/null 2>&1 & setsid sleep 9954 >/dev/null 2>&1 & sleep 9955")
        time.sleep(1)
        alive = [len(processes(app, "sleep %d" % mark)) for mark in (9953, 9954, 9955)]
        end(app, "sleep 9953", "sleep 9954", "sleep 9955")
        if not a.get("timedOut") or alive != [1, 1, 0]:
            return "alive %s: %s" % (alive, a)
    app.row("nohup and setsid jobs outlive the time limit, the rest of the call does not", time_limit)

    def task():
        a = app.exec_("nohup sleep 9956 >/dev/null 2>&1 & sleep 22; echo late")
        alive = len(processes(app, "sleep 9956"))
        end(app, "sleep 9956")
        if a.get("stdout") != "late\n" or not a.get("answeredRunningAfter") or alive != 1:
            return "%d alive: %s" % (alive, a)
    app.row("a call turned into a task keeps its result and its nohup job", task)


def runtime_rows(app):
    def direct(argv):
        def check():
            a = json.loads(app.call("wkappbot_cli", {"args": argv}))
            if a.get("stdout") != "42\n" or not a.get("ok"):
                return a
        return check
    app.row("exec python3 -c", direct(["exec", "python3", "-c", "print(6*7)"]))
    app.row("exec node -e", direct(["exec", "node", "-e", "console.log(6*7)"]))
    app.row("python3 through the shell", app.says("python3 -c 'print(6*7)'", "42\n"))
    app.row("node through the shell", app.says("node -e 'console.log(6*7)'", "42\n"))
    app.row("python3 and node in a shell pipe", app.says(
        "echo 5 | python3 -c 'import sys; print(int(sys.stdin.read()) * 2)' | "
        "node -e 'process.stdin.on(\"data\", d => console.log(Number(d) + 1))'", "11\n"))
    app.row("python3 writes what the shell reads", app.says(
        "python3 -c 'open(\"wksh-py.txt\", \"w\").write(\"made\")' && cat wksh-py.txt", "made"))

    def waiting_survives():
        waiting = {}
        for _ in range(60):
            waiting = (json.loads(app.call("core_status", {})).get("runtimes") or {}).get("waiting") or {}
            if waiting and all(waiting.values()):
                break
            time.sleep(2)
        names = ("libwkpython.so --wait", "libwknode_run.so --wait")
        before = [processes(app, name) for name in names]
        if not all(before):
            return "no waiting process: %s %s" % (waiting, before)
        a = app.exec_("sleep 9961 & sleep 9962")  # ends at the time limit, with everything it started
        after = [processes(app, name) for name in names]
        if not a.get("timedOut") or before != after:
            return "waiting processes %s became %s" % (before, after)
    app.row("the waiting python3 and node survive another call's cleanup", waiting_survives)


def diagnose(app):
    pid = app.adb("shell", "pidof", app.PKG).decode().split()[:1]
    if pid:
        status = app.adb("shell", "run-as", app.PKG, "cat", "/proc/%s/status" % pid[0]).decode(errors="replace")
        print("     DIAG app %s" % [x for x in status.splitlines() if x.startswith("Sig")])
    a = app.exec_("sleep 9999 & p=$!; sleep 1; grep -E '^Sig(Ign|Blk)' /proc/$p/status; cat /proc/$p/stat /proc/$$/stat")
    print("     DIAG job %r" % a.get("stdout"))
    for line in app.adb("shell", "ps", "-A", "-o", "PID,PPID,PGID,ARGS").decode(errors="replace").splitlines():
        if "libwk" in line or "sleep" in line:
            print("     DIAG ps %s" % line.strip()[:160])


def run(app):
    diagnose(app)
    data_rows.run_rows(AppShell(app), app.row)
    detached_rows(app)
    runtime_rows(app)
