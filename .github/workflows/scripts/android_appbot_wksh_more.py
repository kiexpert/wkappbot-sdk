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


def runtimes(app):
    """PIDs of the python3 and node processes, matched as runtimes-ci.py does: a waiting node renames itself `node ...`."""
    found = []
    for line in app.adb("shell", "ps", "-A", "-o", "PID,ARGS").decode(errors="replace").splitlines():
        pid, _, args = line.strip().partition(" ")
        args = args.strip()
        if pid.isdigit() and ("libwkpython.so" in args or "libwknode.so" in args or args.startswith("node ")):
            found.append(int(pid))
    return sorted(found)


def work_folder(path):
    """The default work folder is a private folder under HOME (ExecTool.pickWorkDir)."""
    return path.endswith("/files/work/home/work")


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
    """The backend of the data rows: files in the shell's HOME, commands through exec."""

    def __init__(self, app):
        self.app = app

    def put(self, name, content):
        with tempfile.NamedTemporaryFile() as source:
            source.write(content)
            source.flush()
            self.app.adb("push", source.name, "/data/local/tmp/put.bin", check=True)
        self.app.adb("shell", "cat /data/local/tmp/put.bin | run-as %s sh -c 'cat > files/work/home/%s'" % (self.app.PKG, name), check=True)
        if self.get(name) != content:
            raise SystemExit("FAIL: the test file %s did not reach the app" % name)

    def get(self, name):
        if self.app.adb("shell", "run-as %s sh -c '[ -f files/work/home/%s ] && echo yes'" % (self.app.PKG, name)).strip() != b"yes":
            return None
        return self.app.adb("exec-out", "run-as", self.app.PKG, "cat", "files/work/home/" + name)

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

    def every_time(job, first):
        """The call ends while its job is still starting: one run proves little, so many calls, each with its own job."""
        def check():
            marks = range(first, first + 40)
            said = [app.exec_("%s sleep %d >/dev/null 2>&1 & echo started" % (job, mark)).get("stdout") for mark in marks]
            time.sleep(3)
            lost = [mark for mark in marks if len(processes(app, "sleep %d" % mark)) != 1]
            end(app, *["sleep %d" % mark for mark in marks])
            if lost or said != ["started\n"] * len(said):
                return "%d of %d jobs lost: %s" % (len(lost), len(said), lost[:8])
        return check
    def none_left():
        marks = range(9300, 9400)
        said = [app.exec_("sleep %d & echo started" % mark).get("stdout") for mark in marks]
        left = [mark for mark in marks if processes(app, "sleep %d" % mark)]
        end(app, *["sleep %d" % mark for mark in left])
        if left or said != ["started\n"] * len(said):
            return "%d of %d jobs outlived their call: %s" % (len(left), len(said), left[:8])
    app.row("100 background jobs in a row all end with their calls", none_left)

    app.row("40 setsid jobs in a row all outlive their calls", every_time("setsid", 9100))
    app.row("40 nohup jobs in a row all outlive their calls", every_time("nohup", 9200))

    def nested():
        a = app.exec_("bash -c 'nohup sleep 9957 >/dev/null 2>&1 & echo started'")
        time.sleep(3)
        alive = len(processes(app, "sleep 9957"))
        end(app, "sleep 9957")
        if a.get("stdout") != "started\n" or alive != 1:
            return "%d alive: %s" % (alive, a)
    app.row("a nohup job started in a nested shell outlives its call", nested)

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
        "python3 -c 'print(\"made\")' > wksh-py.txt && cat wksh-py.txt", "made\n"))

    def inline_write_refused():
        """From wkappbot-code 1.2.9 on, the gate refuses an inline python3 that writes a file; nothing may be written."""
        a = app.exec_("python3 -c 'open(\"wksh-inline.txt\", \"w\").write(\"made\")'")
        there = app.exec_("[ -e wksh-inline.txt ] && echo there || echo absent").get("stdout")
        if "harness refused" not in a.get("refused", "") or there != "absent\n":
            return "file %r: %s" % (there, a)
    app.row("an inline python3 write in the shell is refused and writes nothing", inline_write_refused)

    def waiting_survives():
        waiting = {}
        for _ in range(60):
            waiting = (json.loads(app.call("core_status", {})).get("runtimes") or {}).get("waiting") or {}
            if waiting and all(waiting.values()):
                break
            time.sleep(2)
        before = runtimes(app)
        if len(before) < 2:
            return "no two waiting processes: %s %s" % (waiting, before)
        a = app.exec_("sleep 9961 & sleep 9962")  # ends at the time limit, with everything it started
        after = runtimes(app)
        if not a.get("timedOut") or before != after:
            return "waiting processes %s became %s" % (before, after)
    app.row("the waiting python3 and node survive another call's cleanup", waiting_survives)


def long_rows(app):
    """Commands over the shell reader's 1024 bytes: judged whole, and the harmless ones run. Times are printed."""
    def timed(body):
        def check():
            started = time.time()
            problem = body()
            print("     %d ms" % ((time.time() - started) * 1000))
            return problem
        return check

    def allowed(source, stdout):
        def body():
            a = app.exec_(source)
            if a.get("stdout") != stdout:
                return a
        return timed(body)

    def refused(danger):
        def body():
            a = app.exec_("echo ok; " * 240 + danger)
            if "harness refused" not in a.get("refused", ""):
                return a
        return timed(body)

    app.row("a harmless 3 KB bash -c runs", allowed("echo step >/dev/null\n" * 150 + "echo done", "done\n"))
    app.row("a here-document over 1 KB runs", allowed(
        "cat > long-here.txt <<'EOF'\n" + "plain line, git push --force is only written here\n" * 60
        + "EOF\nwc -l < long-here.txt", "60\n"))

    def python_file():
        code = "x = 'quoted'  # only text\n" * 290 + "print(6*7)\n"
        AppShell(app).put("work/long-gate.py", code.encode())
        a = json.loads(app.call("wkappbot_cli", {"args": ["exec", "python3", "long-gate.py"]}))
        if a.get("stdout") != "42\n" or not a.get("ok"):
            return a
    app.row("a harmless 8 KB python file runs", timed(python_file))

    app.row("a forced push past byte 2000 is refused", refused("git push --force"))
    app.row("rm -r / in backquotes past byte 2000 is refused", refused("echo `rm -r /`"))
    app.row("a secrets read in $( ) past byte 2000 is refused", refused("echo \"$(cat .env)\""))
    app.row("an inline python3 write past byte 2000 is refused",
            refused("python3 -c 'open(\"wk-long.txt\", \"w\").write(\"x\")'"))


def gh_rows(app):
    """A typed gh takes the same road as the github_* tools. No request leaves: this build holds no paired repository."""
    def says(args, text):
        def check():
            answer = app.call("wkappbot_cli", {"args": args})
            if text not in answer:
                return answer[:300]
        return check

    refused, paired = "harness refused", "paired owner repository connection"
    app.row("gh repo delete is refused", says(["gh", "repo", "delete", "octo/demo"], refused))
    app.row("gh api DELETE of a ref is refused", says(["gh", "api", "-X", "DELETE", "repos/octo/demo/git/refs/heads/x"], refused))
    app.row("a forced ref update is refused", says(
        ["gh", "api", "-X", "PATCH", "repos/octo/demo/git/refs/heads/x", "-F", "force=true"], refused))
    app.row("a typed merge passes the gate as the merge tool does", says(
        ["gh", "api", "-X", "PUT", "repos/octo/demo/pulls/1/merge", "-f", "sha=" + "a" * 40], paired))
    app.row("an unknown gh route is not available", says(["gh", "api", "user"], "not available"))


def home_rows(app):
    def listing():
        a = app.exec_("bash -c 'cd \"$HOME\" && pwd && ls -A ..'")
        lines = a.get("stdout", "").split("\n")
        work = app.adb("exec-out", "run-as", app.PKG, "ls", "-A", "files/work").decode(errors="replace").split("\n")
        shown = sorted(x for x in lines[1:] if x)
        if not lines[0].endswith("/files/work/home") or shown != sorted(x for x in work if x) or "home" not in shown:
            return a
        print("     ls .. from HOME: %s" % " ".join(shown)[:120])
    app.row('from bash -c, cd "$HOME" && ls .. shows only the work folder', listing)

    def refused():
        a = app.exec_("cd ~; cat ../../shared_prefs/x")
        if "private data" not in a.get("refused", ""):
            return a
    app.row("cd ~; cat ../../shared_prefs/x is refused", refused)

    def one_home():
        shell = app.exec_('echo "$HOME"').get("stdout", "").strip()
        got = {"shell": shell}
        for name, argv in (("python3", ["exec", "python3", "-c", "import os; print(os.environ['HOME'])"]),
                           ("node", ["exec", "node", "-e", "console.log(process.env.HOME)"])):
            got[name] = json.loads(app.call("wkappbot_cli", {"args": argv})).get("stdout", "").strip()
        got["python3 from the shell"] = app.exec_("python3 -c 'import os; print(os.environ[\"HOME\"])'").get("stdout", "").strip()
        if not shell.endswith("/files/work/home") or set(got.values()) != {shell}:
            return got
    app.row("shell, python3 and node have the same HOME", one_home)

    def writable():
        for argv in (["exec", "python3", "-c", "import os; open(os.path.expanduser('~/home-py.txt'), 'w').write('p')"],
                     ["exec", "node", "-e", "require('fs').writeFileSync(process.env.HOME + '/home-js.txt', 'n')"]):
            a = json.loads(app.call("wkappbot_cli", {"args": argv}))
            if not a.get("ok"):
                return a
        a = app.exec_('cat "$HOME/home-py.txt" "$HOME/home-js.txt"')
        if a.get("stdout") != "pn":
            return a
    app.row("python3 and node write under HOME, the shell reads it", writable)


def run(app):
    home_rows(app)
    data_rows.run_rows(AppShell(app), app.row)
    detached_rows(app)
    runtime_rows(app)
    long_rows(app)
    gh_rows(app)
