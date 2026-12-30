#!/usr/bin/env python3
"""Emulator rows for `exec bash -c` / `exec sh -c`: installs the debug APK, starts the MCP service and asks it.

Usage: android-appbot-wksh-rows.py APK EXPECT_SHELL_IN_APK(true|false). With no arguments it does nothing.
"""
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import android_appbot_wksh_more as more_rows  # noqa: E402

PKG = "kr.kivilab.appbot.debug"
NS = "kr.kivilab.appbot"
URL = "http://127.0.0.1:8765/mcp"
TOKEN = ""
FAILED = []


def adb(*args, data=None, check=False):
    done = subprocess.run(["adb", *args], input=data, capture_output=True, timeout=180)
    if check and done.returncode != 0:
        raise SystemExit("FAIL: adb %s: %s" % (args[:2], done.stderr.decode(errors="replace")[:300]))
    return done.stdout


def ui_nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    try:
        root = ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml"))
    except ET.ParseError:
        return {}
    found = {}
    for node in root.iter("node"):
        box = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
        if node.get("resource-id") and len(box) == 4:
            found.setdefault(node.get("resource-id"), ((box[0] + box[2]) // 2, (box[1] + box[3]) // 2))
    return found


def tap(point):
    adb("shell", "input", "tap", str(point[0]), str(point[1]))
    time.sleep(2)


def healthy():
    try:
        with urllib.request.urlopen("http://127.0.0.1:8765/health", timeout=3) as reply:
            return reply.status == 200
    except OSError:
        return False


def start_server(apk):
    global TOKEN
    adb("wait-for-device")
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
    adb("install", "-r", apk, check=True)
    adb("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
    adb("forward", "tcp:8765", "tcp:8765", check=True)
    launch = ["shell", "am", "start", "-n", PKG + "/" + NS + ".MainActivity", "--ez", "debug_skip_first_setup", "true"]
    adb(*launch)
    time.sleep(8)
    opened = False
    for attempt in range(40):
        if healthy():
            break
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb("shell", "wm", "dismiss-keyguard")
        nodes = ui_nodes()
        if "consent_continue_button" in nodes:
            tap(nodes["consent_continue_button"])
        elif "home_mcp_switch" in nodes:
            tap(nodes["home_mcp_switch"])
            time.sleep(3)
        elif "home_advanced_toggle" in nodes and not opened:
            tap(nodes["home_advanced_toggle"])
            opened = True
        else:
            if attempt % 8 == 7:
                adb(*launch)
                opened = False
            adb("shell", "input", "swipe", "540", "1700", "540", "700", "300")
            time.sleep(1)
    if not healthy():
        raise SystemExit("FAIL: the MCP service did not start")
    # the app keeps only token digests: the debug build's receiver (adb shell only) hands out a client's token
    reply = adb("shell", "am", "broadcast", "-n", PKG + "/" + NS + ".DebugTokenReceiver").decode(errors="replace")
    match = re.search(r'data="([0-9a-f]+)"', reply)
    if not match:
        raise SystemExit("FAIL: the debug receiver gave no token")
    TOKEN = match.group(1)
    adb("shell", "run-as", PKG, "touch", "files/gate-bypass")  # debug builds only: these calls carry no MCP session


def call(name, arguments):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}})
    request = urllib.request.Request(URL, body.encode(), {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as reply:
        return json.load(reply)["result"]["content"][0]["text"]


def exec_(source, shell="bash"):
    """The exec answer; a call that was turned into a task is followed to its end."""
    started = time.time()
    text = call("wkappbot_cli", {"args": ["exec", shell, "-c", source]})
    try:
        answer = json.loads(text)
    except ValueError:
        return {"refused": text}
    if answer.get("status") == "running":
        task, first = answer["task_id"], time.time() - started
        while True:
            time.sleep(2)
            state = json.loads(call("task_status", {"task_id": task}))
            if state.get("status") != "running" or time.time() - started > 90:
                break
        answer = json.loads(state["result"]["content"][0]["text"])
        answer["answeredRunningAfter"] = first
    return answer


def row(name, body):
    try:
        problem = body()
    except Exception as e:  # a row that cannot be asked is a failed row
        problem = "%s: %s" % (type(e).__name__, e)
    if problem:
        FAILED.append(name)
    print("%s %s%s" % ("FAIL" if problem else "PASS", name, ": " + str(problem)[:400] if problem else ""), flush=True)


def says(source, stdout, code=0, shell="bash"):
    def check():
        a = exec_(source, shell)
        if a.get("stdout") != stdout or a.get("exitCode") != code:
            return a
    return check


def main():
    apk, shipped = sys.argv[1], sys.argv[2] == "true"
    start_server(apk)
    sdk = int(adb("shell", "getprop", "ro.build.version.sdk").strip())
    want = "wksh" if shipped and sdk >= 34 else "system-sh"
    print("API %d, APK carries the shell: %s, expecting exec to run on %s" % (sdk, shipped, want))

    def status():
        got = json.loads(call("core_status", {})).get("shell") or {}
        if got.get("name") != want or bool(got.get("reason")) != (want == "system-sh"):
            return got or "core_status names no shell"
        print("     core_status shell: %s %s" % (got["name"], got.get("reason") or ""))
    row("core_status names the shell and why", status)

    def names_shell():
        for name in ("bash", "sh"):
            a = exec_("echo x", name)
            if a.get("shell") != want or (want == "system-sh" and not a.get("shellReason")):
                return a
    row("exec answers name the shell", names_shell)
    row("echo", says("echo hello", "hello\n"))
    row("sh -c", says("echo hello", "hello\n", shell="sh"))
    row("pipe", says("echo hello | tr a-z A-Z", "HELLO\n"))
    row("here doc", says("cat <<E\none\ntwo\nE", "one\ntwo\n"))
    row("Korean", says("x=한글; echo \"$x 나비\"", "한글 나비\n"))
    row("exit code", says("echo before; exit 7", "before\n", 7))
    row("external program", says("toybox uname", "Linux\n"))
    row("bash inside a command", says("bash -c 'echo nested'", "nested\n"))
    row("stdin is closed", says("cat; echo end", "end\n"))

    def script_file():
        a = exec_("x")
        refused = call("wkappbot_cli", {"args": ["exec", "bash", "x.sh"]})
        if "script file is refused" not in refused:
            return refused or a
    row("a script file is still refused", script_file)

    def environment():
        a = exec_('echo "$HOME"; echo "$TMPDIR"; echo "$PATH"')
        lines = a.get("stdout", "").split("\n")
        if (len(lines) < 3 or not lines[0].endswith("/files/work/home") or not lines[1].endswith("/cache")
                or "/system/bin" not in lines[2].split(":") or not more_rows.work_folder(a.get("workDir", ""))):
            return a
    row("HOME, TMPDIR, PATH", environment)
    if want == "wksh":  # the shell itself must give a child without HOME one; system-sh has no $BASH
        child = says('env -u HOME "$BASH" -c \'echo "$HOME"\'', "/\n")

        def without_home():
            problem = child()
            if problem:  # measured, one exec each, to tell which part lost the "$BASH" word
                for source in ("""printf '[%s]' "$BASH" "$0"""", "set | grep ^BASH=", "env -u HOME printenv PATH",
                               """unset HOME; "$BASH" -c 'echo "$HOME"'""", """printf '[%s]' env -u HOME "$BASH" -c x"""):
                    a = exec_(source)
                    print("     measure %s => rc=%s out=%r err=%r" % (source, a.get("exitCode"),
                          a.get("stdout", "")[:300], (a.get("stderr") or a.get("refused") or "")[:200]), flush=True)
            return problem
        row("a shell started without HOME", without_home)

    def work_dir():
        a = exec_("echo made > wksh-row.txt && echo ok")
        folder = a.get("workDir", "")
        seen = adb("exec-out", "run-as", PKG, "cat", "files/work/home/work/wksh-row.txt")
        if not more_rows.work_folder(folder) or seen != b"made\n":
            return a
        print("     work folder: %s" % folder)
    row("cwd is the private work folder under HOME", work_dir)

    def parallel():
        with ThreadPoolExecutor(20) as pool:
            got = list(pool.map(lambda i: exec_("echo answer-%d" % i).get("stdout"), range(20)))
        wrong = [i for i, out in enumerate(got) if out != "answer-%d\n" % i]
        if wrong:
            return "calls %s got %s" % (wrong, [got[i] for i in wrong][:3])
    row("20 parallel calls, each its own answer", parallel)

    def no_state():
        exec_("export WKX=1; cd /; echo set")
        a = exec_('echo "[$WKX]"; pwd')
        lines = a.get("stdout", "").split("\n")
        if lines[0] != "[]" or not more_rows.work_folder(lines[1]):
            return a
    row("no state left between two calls", no_state)

    def five_megabytes():
        a = exec_("toybox head -c 5242880 /dev/zero | cat | wc -c")
        if a.get("stdout", "").strip() != "5242880":
            return a
    row("5 MB through a pipe", five_megabytes)
    row("Korean file name", says("echo 내용 > '한글 파일.txt'; cat '한글 파일.txt'; ls | grep -c '한글 파일'; rm '한글 파일.txt'", "내용\n1\n"))

    def binary_copy():
        data = bytes(range(256)) * 16
        with tempfile.NamedTemporaryFile() as source:
            source.write(data)
            source.flush()
            adb("push", source.name, "/data/local/tmp/all.bin", check=True)
        adb("shell", "cat /data/local/tmp/all.bin | run-as %s sh -c 'cat > files/work/home/all.bin'" % PKG, check=True)
        if adb("exec-out", "run-as", PKG, "cat", "files/work/home/all.bin") != data:
            return "the test file did not reach the app"
        a = exec_('cd "$HOME" && cp all.bin copied.bin && cat all.bin | cat > piped.bin && cat < all.bin > redirected.bin')
        if a.get("exitCode") != 0:
            return a
        for name in ("copied.bin", "piped.bin", "redirected.bin"):
            got = adb("exec-out", "run-as", PKG, "cat", "files/work/home/" + name)
            if got != data:
                return "%s: %d bytes, not the %d written" % (name, len(got), len(data))
    row("binary copy of all 256 byte values", binary_copy)

    def long_command():
        a = exec_("sleep 22; echo late")
        if a.get("stdout") != "late\n" or not 0 < a.get("answeredRunningAfter", 0) < 19:
            return a
    row("a 22 s command answers with a task before 19 s and keeps its result", long_command)

    def time_limit():
        a = exec_("sleep 9973 | sleep 9973 & (sleep 9973; echo) ; sleep 9973")
        if not a.get("timedOut"):
            return a
        time.sleep(1)
        left = [line for line in adb("shell", "ps", "-A", "-o", "ARGS").decode().splitlines() if "sleep 9973" in line]
        if left:
            return "%d processes outlived the call" % len(left)
    row("the time limit kills every process of the call", time_limit)

    def background_job():
        a = exec_("sleep 9967 & echo started")
        if a.get("stdout") != "started\n" or a.get("timedOut"):
            return a
        left = [line for line in adb("shell", "ps", "-A", "-o", "ARGS").decode().splitlines() if "sleep 9967" in line]
        if left:
            return "the background job outlived its call"
    row("a background job does not outlive its call", background_job)
    # A measurement, not a rule: can one exec child read another's environment? It decides where gh may get a token.
    def sibling_environ():
        # The holder is found by its own command line: a shell's exec need not keep the pid.
        held = call("wkappbot_cli", {"args": ["exec", "bash", "-c", "APPBOT_PROBE=seen /system/bin/sleep 47"], "background": True})
        time.sleep(3)
        a = exec_("for p in /proc/[0-9]*; do tr '\\0' ' ' < $p/cmdline 2>/dev/null | grep -q '^/system/bin/sleep 47 $' || continue; "
                  "tr '\\0' '\\n' < $p/environ 2>/dev/null | grep -c '^APPBOT_PROBE=seen$'; break; done")
        if a.get("stdout") not in ("0\n", "1\n"):
            return [held, a]
        print("     MEASURED sibling /proc/PID/environ: %s" % ("readable" if a["stdout"] == "1\n" else "not readable"), flush=True)
    row("measure whether an exec child can read another's environment", sibling_environ)
    # The sign-in road of exec gh with a token that opens nothing: a 401 from GitHub itself means gh reached it through the socket.
    def gh_socket():
        adb("shell", "run-as", PKG, "rm", "-f", "files/gh-socket.txt")
        adb("shell", "am", "broadcast", "-n", PKG + "/" + NS + ".DebugGhSocketReceiver")
        text = ""
        for _ in range(45):
            time.sleep(2)
            text = adb("shell", "run-as", PKG, "cat", "files/gh-socket.txt").decode(errors="replace")
            if "\nEND" in text:
                break
        # Printed pass or fail, so "no network on this emulator" and "our road fails" read differently.
        control = next((line for line in text.splitlines() if line.startswith("CONTROL ")), "no control line")[:600]
        print("     " + control, flush=True)
        for said in re.findall(r"could not reach [^\\\"]{0,300}", text)[:2]:
            print("     " + said, flush=True)
        print("     Bad credentials answers: %d" % text.count("Bad credentials"), flush=True)
        if text.count("Bad credentials") < 2:
            if control.startswith("CONTROL ") and " connected" not in control and "HttpsURLConnection: HTTP " not in control:
                return "the emulator has no road to GitHub (the control connection failed too, without the app's socket): " + control
            return text[-600:] or "no answer"
    row("bundled gh reaches GitHub through the app's socket (401 for a dummy token)", gh_socket)
    more_rows.run(sys.modules[__name__])

    print("RESULT %s: %d rows failed%s" % ("FAIL" if FAILED else "PASS", len(FAILED), " (%s)" % ", ".join(FAILED) if FAILED else ""))
    sys.exit(1 if FAILED else 0)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        print("usage: %s APK true|false (nothing run)" % os.path.basename(sys.argv[0]))
        sys.exit(0)
    main()
