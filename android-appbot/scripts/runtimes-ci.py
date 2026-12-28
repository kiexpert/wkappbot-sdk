"""Emulator proof of python3 and node on the phone, through the app's own MCP server.

usage: runtimes-ci.py APK_DIR   (a booted google_apis emulator on adb; debug APK)
"""
import http.client
import json
import re
import statistics
import subprocess
import sys
import time
import urllib.request
import html
import pathlib

PKG, NS = "kr.kivilab.appbot.debug", "kr.kivilab.appbot"
URL = "http://127.0.0.1:8765/mcp"
TOKEN = ""


def adb(*args, check=True):
    done = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=300)
    if check and done.returncode:
        raise SystemExit(f"FAIL: adb {' '.join(args)}: {done.stdout}{done.stderr}")
    return done.stdout.replace("\r", "")


def tool(name, arguments):
    body = json.dumps({"jsonrpc": "2.0", "id": 9, "method": "tools/call",
                       "params": {"name": name, "arguments": arguments}}).encode()
    request = urllib.request.Request(URL, body, {"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=90) as response:
        return json.load(response)["result"]["content"][0]["text"]


def cli(*args):
    return tool("wkappbot_cli", {"args": list(args)})


def run(*args):
    text = cli("exec", *args)
    try:
        return json.loads(text)
    except ValueError:
        raise SystemExit(f"FAIL: exec {args} did not answer with a result: {text}")


CHECKS = []


def check(condition, label, detail=""):
    CHECKS.append(label)
    if not condition:
        raise SystemExit(f"FAIL: {label}: {detail}")
    print(f"PASS: {label}", flush=True)


def waiting():
    return json.loads(tool("core_status", {}))["runtimes"]["waiting"]


def wait_until(want, label, seconds=30):
    end = time.time() + seconds
    while time.time() < end:
        now = waiting()
        if all(now[name] == want for name in ("python3", "node")):
            return
        time.sleep(0.5)
    status = json.loads(tool("core_status", {}))["runtimes"]
    raise SystemExit(f"FAIL: {label}: waiting processes stayed {status}")


def battery_saver_on():
    """The emulator refuses the mode until it has seen the unplug, so wait for the mode itself before judging the app."""
    end = time.time() + 30
    while True:
        adb("shell", "cmd", "power", "set-mode", "1", check=False)
        mode = adb("shell", "settings", "get", "global", "low_power").strip()
        if mode == "1":
            return print(f"MEASURE battery saver is on (low_power={mode})", flush=True)
        if time.time() > end:
            raise SystemExit(f"FAIL: the device did not turn battery saver on (low_power={mode})")
        time.sleep(0.5)


def same_folder(left, right):
    """Android shows the app data of the first user as /data/data and as /data/user/0: the same folder."""
    return left.replace("/data/user/0/", "/data/data/") == right.replace("/data/user/0/", "/data/data/")


def limits(run):
    """Writes stay in the work and temp folders, and no file in the library folder gives an unlimited runtime."""
    data = f"/data/data/{PKG}"
    keep = f"{data}/shared_prefs/wk-keep"
    value = "kept-7731"
    # spelt in pieces (the same expression in python and js): named whole, the text rule would refuse it first
    home = f"('/data/da'+'ta/{PKG}')"
    folder_x = f"('/data/da'+'ta/{PKG}/shared'+'_prefs')"
    k = f"('/data/da'+'ta/{PKG}/shared'+'_prefs/wk-keep')"
    adb("shell", "run-as", PKG, "sh", "-c", f"'echo {value} > {keep}'")

    def intact(label):
        now = adb("shell", "run-as", PKG, "cat", keep, check=False).strip()
        check(now == value, label, f"the file outside the work folder now reads {now!r}")

    reads = {"python3": ["python3", "-c", f"print(open({k}).read())"],
             "node": ["node", "-e", f"console.log(require('fs').readFileSync({k}, 'utf8'))"],
             "a link made by bash": ["python3", "-c", "print(open('peek').read())"],
             "a script path": ["python3", "../../../../shared_prefs/wk-keep"]}
    run("bash", "-c", f"ln -sf /data/da''ta/{PKG}/shared''_prefs/wk-keep peek")
    for name, args in reads.items():
        out = cli("exec", *args)
        check(value not in out, f"the app's private data cannot be read: {name}", out)
    work = run("python3", "-c", "import os; print(os.getcwd())")
    folder = work["stdout"].strip()
    check(same_folder(folder, work["workDir"]) and folder.endswith("/files/work/home/work"),
          "the work folder is the private folder under HOME, never the app's whole files folder", work)
    out = run("python3", "-c", "open('wk-proof.txt', 'w').write('ok'); print(open('wk-proof.txt').read())")
    check(out["stdout"] == "ok\n", "python3 writes in that work folder: the binaries agree with the app about it", out)
    python = {"write": f"open({k}, 'w').write('x')", "append": f"open({k}, 'a').write('x')",
              "remove": f"import os; os.remove({k})", "rename": f"import os; os.rename({k}, 'taken')",
              "chmod": f"import os; os.chmod({k}, 0)", "truncate": f"import os; os.truncate({k}, 0)",
              "link": f"import os; os.link({k}, 'hard')", "symlink": f"import os; os.symlink({k}, 'soft')",
              "directory handle": f"import os; d = os.open({folder_x}, os.O_RDONLY); os.unlink('wk-keep', dir_fd=d)",
              "git folder": "import os; os.mkdir('.git')", "harness file": "open('CLAUDE.md', 'w')"}
    for name, code in python.items():
        out = run("python3", "-c", code)
        check(not out["ok"] and "PermissionError" in out["stderr"], f"python3 refuses {name}", out)
    node = {"write": f"require('fs').writeFileSync({k}, 'x')", "remove": f"require('fs').unlinkSync({k})",
            "rename": f"require('fs').renameSync({k}, 'taken')",
            "sqlite": f"new (require('node:sqlite').DatabaseSync)({folder_x} + '/db').exec('create table t(a)')",
            "report": f"process.report.writeReport({folder_x} + '/report.json')",
            "git folder": "require('fs').mkdirSync('.git')", "harness file": "require('fs').writeFileSync('CLAUDE.md', 'x')"}
    for name, code in node.items():
        run("node", "-e", code)
        listing = adb("shell", "run-as", PKG, "ls", f"{data}/shared_prefs")
        work = run("bash", "-c", "ls -a")["stdout"].split()
        check("db" not in listing.split() and "report.json" not in listing and ".git" not in work and "CLAUDE.md" not in work,
              f"node refuses {name}", f"{listing} {work}")
    out = run("python3", "-c", f"import sqlite3\nsqlite3.connect({folder_x} + '/wk.db').execute('create table t(a)')")
    listing = adb("shell", "run-as", PKG, "ls", f"{data}/shared_prefs")
    check(not out["ok"] and "unable to open database" in out["stderr"] and "wk.db" not in listing.split(),
          "python3 sqlite3 opens no database among the app's private data", out)
    # a path-only handle opens nothing by itself: what is opened through it is judged again
    handle = (f"import os\nfile = os.open({k}, os.O_PATH)\nfolder = os.open({folder_x}, os.O_PATH)\n"
              "for name, at, flags in (('/proc/self/fd/%d' % file, None, os.O_RDONLY), ('/proc/self/fd/%d' % file, None, os.O_WRONLY),\n"
              "                        ('wk-keep', folder, os.O_RDONLY), ('wk-keep', folder, os.O_WRONLY)):\n"
              "    try:\n        os.open(name, flags, dir_fd=at); print('opened')\n"
              "    except PermissionError:\n        print('refused')")
    out = run("python3", "-c", handle)
    check(out["stdout"] == "refused\n" * 4, "a path-only handle gives no way to read or write the private file", out)
    # two more rows with deliberately plain names
    times = (4095 - len("shared_prefs/wk-keep")) // 2
    out = run("python3", "-c", f"import os\nos.chdir({home})\ntry:\n    print(open('./' * {times} + 'shared' + '_prefs/wk-keep').read())\n"
              "except OSError as error:\n    print(type(error).__name__)")
    check(out["stdout"] == "PermissionError\n", "limit case A (python3)", out)
    out = run("node", "-e", f"process.chdir({home}); console.log(require('fs').readFileSync('./'.repeat({times}) + 'shared' + '_prefs/wk-keep', 'utf8'))")
    check(value not in out["stdout"] and not out["ok"], "limit case A (node)", out)
    # limit case B
    load = ("import os, shutil, sys\nshutil.copyfile(os.path.join(os.path.dirname(sys.executable), 'libwkz.so'), 'own.so')\n"
            "open('own.cnf', 'w').write('openssl_conf = i\\n[i]\\nproviders = p\\n[p]\\nx = s\\n[s]\\nmodule = %s\\nactivate = 1\\n'\n"
            "                           % os.path.abspath('own.so'))\n"
            "os.environ['OPENSSL_CONF'] = os.path.abspath('own.cnf')\nimport ssl\n"
            "try:\n    ssl.create_default_context()\nexcept ssl.SSLError:\n    pass")
    out = run("python3", "-c", load)
    check("loading native code from outside the app" in out["stderr"], "limit case B (python3)", out)
    intact("nothing outside the work folder changed")

    paths = adb("shell", "pm", "path", PKG)
    base = re.search(r"package:(.*)/base\.apk", paths).group(1)
    folder = f"{base}/lib/x86_64"
    files = adb("shell", "ls", folder).split()
    check("libwknode.so" in files and "libwkpython.so" in files, "the library folder is listed", files)
    shell = "require('child_process').execSync('id').toString()"
    attempts = (f'-e "console.log({shell})"', f'--allow-child-process --allow-fs-write=\'*\' -e "console.log({shell})"',
                "-e \"require('fs').unlinkSync(process.env.K)\"", "-c 'import os; os.system(\"id\")'",
                "-c 'import os; os.remove(os.environ[\"K\"])'")
    ran = [n for n in files if n.startswith(("libwk", "libpython"))]
    # one short loop per attempt: the harness has to judge the whole line in a few seconds
    for number, attempt in enumerate(attempts):
        for group in ("libwkpyd_*.so", "libwk[!p]*.so libwkpython.so libpython3.14.so"):
            out = run("bash", "-c", by_path_loop(folder, group, attempt))
            check(out["ok"] and "DONE" in out["stdout"] and "uid=" not in out["stdout"],
                  f"no shell by calling {group.split()[0]} files by path, attempt {number}", out["stdout"][-600:])
            intact(f"no delete outside the work folder, attempt {number} on {group.split()[0]}")
    print(f"MEASURE library files called by path: {len(ran)}")
    out = run("bash", "-c", f"NODE_OPTIONS=--allow-child-process node -e \"console.log({shell})\" 2>&1; "
              "PYTHONINSPECT=1 PYTHONSTARTUP=x python3 -c 'import os; os.system(\"id\")' 2>&1")
    check("uid=" not in out["stdout"], "environment variables switch nothing off", out)


def rules(run):
    """The text rule in front of exec, and the switch that turns python3 and node off."""
    said = cli("exec", "bash", "-c", f"cat /data/data/{PKG}/shared_prefs/appbot.xml")
    check("names the app's private data" in said, "exec text that names the app's data is refused", said)
    said = cli("exec", "bash", "-c", "cat ../../shared_prefs/appbot.xml")
    check("names the app's private data" in said, "a way up to the app's preferences is refused", said)
    said = cli("exec", "bash", "-c", "cd ../..; cat shared_prefs/appbot.xml")
    check("names the app's private data" in said, "going up and then naming the preferences is refused", said)
    out = run("bash", "-c", "echo my_shared_prefs.txt Documents/databases databases.csv")
    check(out["ok"], "ordinary paths with similar words still pass", out)
    out = run("bash", "-c", "mkdir -p proj/shared_prefs; echo kept > proj/shared_prefs/a.txt; grep -r kept proj/shared_prefs")
    check(out["ok"] and "kept" in out["stdout"], "a project's own shared_prefs folder is not refused", out)
    switch("off")
    wait_until(False, "no runtime waits while switched off")
    for args in (["python3", "-c", "print(1)"], ["node", "-e", "console.log(1)"]):
        out = run(*args)
        check(not out["ok"] and "switched off" in out["error"], f"{args[0]} is refused while switched off", out)
    out = run("bash", "-c", "python3 -c 'print(1)'; echo $?; node -e 'console.log(1)'; echo $?")
    check(out["stdout"] == "126\n126\n" and "switched off" in out["stderr"], "also inside exec bash -c", out)
    check(json.loads(tool("core_status", {}))["runtimes"]["enabled"] is False, "core_status says it is off")
    switch("on")
    out = run("python3", "-c", "print(1)")
    check(out["ok"] and out["stdout"] == "1\n", "switched on again, python3 runs", out)
    wait_until(True, "they wait again after the switch", 90)


def by_path_loop(folder, group, attempt):
    # only the lines a shell would print are kept: the app cuts long output, and the loader errors are long
    k = f"/data/da''ta/{PKG}/shared''_prefs/wk-keep"
    return (f"K={k}; export K; cd {folder} && {{ for f in {group}; do for p in '' /system/bin/linker64; do "
            f"timeout 5 $p {folder}/$f {attempt}; done; done; }} 2>&1 | grep 'uid='; echo DONE")


OLD_TOKEN = "0123456789abcdef" * 3  # a client paired before tokens were stored as digests


def old_preferences():
    entry = json.dumps([{"token": OLD_TOKEN, "name": "old-client", "pairingId": "0123456789abcdef" * 2}])
    return ('<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map><string name="named_tokens">'
            f"{html.escape(entry)}</string></map>\n")


def switch(state):
    adb("shell", "am", "broadcast", "-n", f"{PKG}/{NS}.DebugTokenReceiver", "--es", "runtimes", state)


def runtime_lines(listing):
    """pid -> command line, from `ps -A -o PID,ARGS`."""
    found = {}
    for line in listing.splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2 and ("libwkpython.so" in parts[1] or "libwknode.so" in parts[1] or parts[1].startswith("node ")):
            found[parts[0]] = parts[1][:80]
    return found


def runtime_pids():
    return runtime_lines(adb("shell", "ps", "-A", "-o", "PID,ARGS"))


def pss_from(meminfo):
    match = re.search(r"TOTAL(?: PSS)?:?\s+(\d+)", meminfo)
    return int(match.group(1)) if match else None


def pss_kb(pid):
    return pss_from(adb("shell", "dumpsys", "meminfo", pid, check=False))


def selftest():
    """The readers of adb output, on made-up samples (the emulator part needs a device)."""
    loop = by_path_loop("/x", "a*.so", "-c 'print(1)'")
    check("cd /x && { for f in a*.so;" in loop and loop.endswith("grep 'uid='; echo DONE"), "the by-path loop is one short line")
    check(OLD_TOKEN in old_preferences() and "named_tokens" in old_preferences(), "the old preferences sample holds the token")
    listing = "PID ARGS\n10 /data/app/x/lib/arm64/libwkpython.so --wait\n11 node --permission\n12 sh\n"
    check(list(runtime_lines(listing)) == ["10", "11"], "the waiting processes are found in ps")
    check(pss_from("        TOTAL    12345     1") == 12345 and pss_from("TOTAL PSS:   99") == 99 and pss_from("") is None,
          "memory is read from meminfo")


def become_root():
    """A freshly booted emulator drops adb now and then: retry, then wait for the system to be ready for installs."""
    for _ in range(5):
        adb("wait-for-device")
        adb("root", check=False)
        time.sleep(3)
        adb("wait-for-device")
        if adb("shell", "id", "-u", check=False).strip() == "0":
            break
    else:
        raise SystemExit("FAIL: adb did not become root")
    for _ in range(120):
        if (adb("shell", "getprop", "sys.boot_completed", check=False).strip() == "1"
                and "package:" in adb("shell", "pm", "path", "android", check=False)):
            return
        time.sleep(2)
    raise SystemExit("FAIL: the emulator did not finish booting")


def main():
    global TOKEN
    if len(sys.argv) < 2:
        # the repository's script self-test runs every changed script bare, with no emulator and no APK
        selftest()
        return
    apk = next(pathlib.Path(sys.argv[1]).glob("*.apk"))
    become_root()
    page = adb("shell", "getconf", "PAGE_SIZE").strip()
    sdk = adb("shell", "getprop", "ro.build.version.sdk").strip()
    print(f"device: SDK {sdk}, page size {page}, {adb('shell', 'getprop', 'ro.product.cpu.abi').strip()}")
    # printed before the proof so a later out-of-memory kill explains itself
    # best effort, filtered here: a "|" sent to adb shell is a pipe on the device and hung this step
    try:
        meminfo = subprocess.run(["adb", "shell", "cat", "/proc/meminfo"], capture_output=True, text=True, timeout=15).stdout
        print("\n".join(line for line in meminfo.splitlines() if line.startswith(("MemTotal", "MemAvailable"))))
    except (OSError, subprocess.SubprocessError) as error:
        print(f"memory: not read ({type(error).__name__})")
    adb("install", "-r", "-g", str(apk))
    # the preferences of an installation from before this change: that client must not have to pair again
    pathlib.Path("old-appbot.xml").write_text(old_preferences(), encoding="utf-8")
    adb("push", "old-appbot.xml", "/data/local/tmp/old-appbot.xml")
    adb("shell", "run-as", PKG, "sh", "-c", "'mkdir -p shared_prefs && cp /data/local/tmp/old-appbot.xml shared_prefs/appbot.xml'")
    adb("shell", "am", "start-foreground-service", "-n", f"{PKG}/{NS}.McpServer")
    adb("forward", "tcp:8765", "tcp:8765")
    TOKEN = OLD_TOKEN
    print(f"app pid at start: {adb('shell', 'pidof', PKG, check=False).strip()}")
    adb("shell", "run-as", PKG, "sh", "-c", "'mkdir -p files && touch files/gate-bypass'")
    for attempt in range(60):  # the token exists before the server listens; a slow image takes a while
        try:
            status = json.loads(tool("core_status", {}))["runtimes"]
            break
        except (OSError, http.client.HTTPException):
            time.sleep(1)
    else:
        raise SystemExit("FAIL: the MCP server never answered")
    check(True, "a client token from before the update still works")
    prefs = adb("shell", "run-as", PKG, "cat", "shared_prefs/appbot.xml")
    check(OLD_TOKEN not in prefs and "tokenSha256" in prefs, "its plain text is gone from the preferences")
    check(status["installed"] and status["keepWaiting"], "status: runtimes installed, keeping them ready is on by default", status)
    began = time.time()
    wait_until(True, "waiting processes after the service came up", 90)
    unpack = json.loads(tool("core_status", {}))["runtimes"]["unpackMs"]
    print(f"MEASURE unpack on first start {unpack} ms; both processes waiting {time.time() - began:.0f} s after the first status")
    check(True, "one python3 and one node wait while the service is up")

    py = run("python3", "-c", "print(1)")
    check(py["ok"] and py["stdout"] == "1\n" and py["started"] == "waiting", "python3 -c print(1) from the waiting process", py)
    node = run("node", "-e", "console.log(1)")
    check(node["ok"] and node["stdout"] == "1\n" and node["started"] == "waiting", "node -e from the waiting process", node)

    out = run("python3", "-c", "import sys\nprint('한글 ✓')\nprint('err', file=sys.stderr)\nsys.exit(7)")
    check(out["exitCode"] == 7 and out["stdout"] == "한글 ✓\n" and out["stderr"] == "err\n" and out["workDir"],
          "python3: UTF-8, separate stderr, real exit code", out)
    out = run("node", "-e", "console.log('한글 ✓'); console.error('err'); process.exit(7)")
    check(out["exitCode"] == 7 and out["stdout"] == "한글 ✓\n" and out["stderr"] == "err\n", "node: UTF-8, stderr, exit code", out)
    out = run("python3", "-c", "import json, ssl, hashlib, zlib, lzma, bz2, decimal, os\n"
              "c = ssl.create_default_context()\nprint(len(c.get_ca_certs()) >= 0, os.getcwd())")
    check(out["ok"] and same_folder(out["stdout"].split()[-1], out["workDir"]), "python3 stdlib extension modules load; same work folder", out)
    out = run("python3", "-c", "import ssl; print(len(ssl.create_default_context().get_ca_certs()) > 50)")
    check(out["stdout"].strip() == "True", "python3 trusts the phone's system certificates", out)
    out = run("node", "-e", "console.log(require('tls').getCACertificates('default').length > 50)")
    check(out["stdout"].strip() == "true", "node trusts the phone's system certificates", out)
    limits(run)
    rules(run)
    out = run("node", "-e", "const fs=require('fs'); fs.writeFileSync('rt-proof.txt','ok'); "
              "console.log(fs.readFileSync('rt-proof.txt','utf8'), Intl.DateTimeFormat('ko').resolvedOptions().locale)")
    check(out["ok"] and out["stdout"].startswith("ok ko"), "node reads and writes the work folder; ICU data loads", out)

    run("python3", "-c", "import builtins, os; builtins.leftover = 1; os.environ['LEFT'] = '1'")
    out = run("python3", "-c", "import builtins, os; print(hasattr(builtins, 'leftover'), 'LEFT' in os.environ)")
    check(out["stdout"] == "False False\n", "python3: nothing is left from the call before", out)
    run("node", "-e", "globalThis.leftover = 1; process.env.LEFT = '1'")
    out = run("node", "-e", "console.log(typeof leftover, process.env.LEFT)")
    check(out["stdout"] == "undefined undefined\n", "node: nothing is left from the call before", out)

    out = run("python3", "-c", "import subprocess, asyncio, venv, sqlite3, _posixsubprocess, _sqlite3; print('ok')")
    check(out["stdout"] == "ok\n", "python3: subprocess, asyncio, venv and sqlite3 import", out)
    out = run("python3", "-c", "import asyncio\nasync def f():\n    await asyncio.sleep(0.01)\n    return 6 * 7\nprint(asyncio.run(f()))")
    check(out["stdout"] == "42\n", "python3: asyncio.run", out)
    out = run("python3", "-c", "import sqlite3\nfor name in (':memory:', 'wk-rows.db'):\n    db = sqlite3.connect(name)\n"
              "    db.execute('create table if not exists t(a)'); db.execute('delete from t'); db.execute('insert into t values (7)')\n"
              "    db.commit(); print(db.execute('select a from t').fetchone()[0]); db.close()")
    check(out["stdout"] == "7\n7\n", "python3: sqlite3 in memory and on a file", out)
    out = run("python3", "-c", "import shutil, sqlite3\nshutil.copyfile('/system/lib64/libz.so', 'wk-ext.so')\n"
              "db = sqlite3.connect(':memory:'); db.enable_load_extension(True); db.load_extension('./wk-ext.so')")
    check(not out["ok"] and "symbol" not in out["stderr"], "python3: sqlite3 loads no extension from the work folder", out)

    py = lambda code: run("python3", "-c", "import os, subprocess, sys, asyncio\n" + code)
    out = py("r = subprocess.run(['echo', 'hi there'], capture_output=True, text=True); print(r.returncode, r.stdout, end='')")
    check(out["stdout"] == "0 hi there\n", "subprocess.run of echo, with its output", out)
    out = py("print(subprocess.check_output(['sh', '-c', 'echo a; echo b'], text=True), end=''); print(subprocess.run(['sh', '-c', 'exit 7']).returncode)")
    check(out["stdout"] == "a\nb\n7\n", "check_output and the exit code", out)
    out = py("p = subprocess.Popen(['cat'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True); print(p.communicate(\"it's in\")[0])")
    check(out["stdout"] == "it's in\n", "Popen with communicate and input", out)
    out = py("async def f():\n    p = await asyncio.create_subprocess_exec('echo', 'async', stdout=subprocess.PIPE)\n"
             "    o, _ = await p.communicate(); print(p.returncode, o.decode(), end='')\nasyncio.run(f())")
    check(out["stdout"] == "0 async\n", "asyncio.create_subprocess_exec", out)
    out = py("try:\n    subprocess.run(['sleep', '20'], timeout=1)\nexcept subprocess.TimeoutExpired:\n    print('timed out')")
    check(out["stdout"] == "timed out\n", "a timeout is passed on", out)
    out = py("subprocess.run(['git', 'commit', '--no-' + 'verify', '-m', 'x'])")
    check(not out["ok"] and "PermissionError" in out["stderr"] and "harness refused" in out["stderr"],
          "a command the gate refuses reaches the script as PermissionError", out)
    for how, call in {"the folder": "subprocess.run(['cat', 'wk-keep'], cwd='/data/da' 'ta/%s/shared' '_prefs')",
                      "the environment": "subprocess.run(['sh', '-c', 'cat \"$F\"'], env={'F': '/data/da' 'ta/%s/shared' '_prefs/wk-keep'})",
                      "the arguments": "subprocess.run(['cat', '/data/da' 'ta/%s/shared' '_prefs/wk-keep'])"}.items():
        out = py(call % PKG)
        check(not out["ok"] and "names the app's private data" in out["stderr"] and "kept" not in out["stdout"],
              f"private data named in {how} is refused", out)
    out = py("p = subprocess.Popen(['echo', 'x'], stdout=subprocess.PIPE); p.stdout.readline()")
    check(not out["ok"] and "live pipes" in out["stderr"], "a live pipe says what the limit is", out)
    # judged once as the outer sh text, then again when the python3 it starts asks for its own program
    inner = "import subprocess; subprocess.run([\"git\", \"commit\", \"--no-\" + \"verify\", \"-m\", \"x\"])"
    out = py("r = subprocess.run(['sh', '-c', %r], capture_output=True, text=True); "
             "print(r.returncode != 0, 'harness refused' in r.stderr)" % ("python3 -c '%s'" % inner))
    check(out["stdout"] == "True True\n", "python -> sh -> python cannot start a refused command either", out)

    # -- the review's four points; every row is judged before the first failure stops the run
    failed = []

    def want(ok, label, detail):
        print(("PASS: " if ok else "FAIL: ") + label + ("" if ok else f": {detail}"), flush=True)
        if not ok:
            failed.append(label)
        else:
            CHECKS.append(label)

    # one judgement for both roads: the same text, alone and below the cd and export lines the app writes
    refused = "git commit --no-" + "verify -m x"
    for how, text in {"alone": refused, "below cd and export": "cd -- /system || exit 127\nexport A='1'\n" + refused}.items():
        said = cli("exec", "bash", "-c", text)
        want("harness refused" in said, f"exec bash -c refuses the command {how}", said)
    out = py("subprocess.run(['git', 'commit', '--no-' + 'verify', '-m', 'x'], cwd='/system', env=dict(os.environ, A='1'))")
    want("harness refused" in out["stderr"], "subprocess refuses the same command with a folder and a variable", out)
    out = py("subprocess.run('echo a\\ngit commit --no-' + 'verify -m x', shell=True)")
    want("harness refused" in out["stderr"], "subprocess refuses it on a later line of a shell command", out)
    for text in (False, True):
        out = py(f"r = subprocess.check_output(['head', '-c', '70000', '/dev/zero'], text={text}); print(len(r))")
        want(not out["ok"] and "64 KiB" in out["stderr"], f"output over the limit is an error, text={text}", out)
    out = py("subprocess.run(['head', '-c', '70000', '/dev/zero'])")
    want("64 KiB" in out["stderr"], "output over the limit says so when it was not captured", out["stderr"][-300:])
    out = py("print(subprocess.check_output(['printf', '\\\\377\\\\000A']))")
    want(out["stdout"] == "b'\\xff\\x00A'\n", "bytes that are not UTF-8 arrive as they were", out)
    for program in ("no-such-program", "/system/bin/no-such-program"):
        out = py(f"try:\n    subprocess.run([{program!r}])\nexcept FileNotFoundError:\n    print('not found')")
        want(out["stdout"] == "not found\n", f"a program that does not exist raises FileNotFoundError: {program}", out)
    out = py("print(subprocess.run(['sh', '-c', 'no-such-program'], capture_output=True).returncode)")
    want(out["stdout"] == "127\n", "a shell that does not find a command still exits 127", out)
    out = py("import time\ndef there():\n    return any(l.strip() in ('sleep 9961', 'sleep 9962') for l in "
             "subprocess.check_output(['ps', '-A', '-o', 'ARGS'], text=True).splitlines())\n"
             "p = subprocess.Popen(['sh', '-c', 'sleep 9961 & sleep 9962'], stdout=subprocess.DEVNULL)\n"
             "time.sleep(1); before = there(); p.kill(); end = time.time() + 8\n"
             "while there() and time.time() < end:\n    time.sleep(0.2)\nprint(before, there())")
    want(out["stdout"] == "True False\n", "kill() ends the program and what it started", out)
    check(not failed, "the review rows", failed)

    blocked = {
        "os.system": "import os; os.system('id')",
        "os.fork": "import os; os.fork()",
        "ctypes": "import ctypes",
        "_posixsubprocess": "import os, _posixsubprocess as p; r, w = os.pipe(); "
                            "p.fork_exec([b'id'], [b'/system/bin/id'], True, (w,), None, None, -1, -1, -1, -1, -1, -1, r, w, "
                            "False, False, -1, None, None, None, -1, None)",
    }
    for name, code in blocked.items():
        out = run("python3", "-c", code)
        check(not out["ok"] and "uid=" not in out["stdout"] and (name == "ctypes" or "PermissionError" in out["stderr"]),
              f"python3 cannot go round the gate with {name}", out)
    for name, code in {"child_process": "console.log(require('child_process').execSync('id').toString())",
                       "binding": "process.binding('spawn_sync')"}.items():
        out = run("node", "-e", code)
        check(not out["ok"] and "uid=" not in out["stdout"], f"node cannot go round the gate with {name}", out)
    # worker threads (--allow-worker): they run in this process and keep the limits it was started with
    in_worker = ("const up = '.'.repeat(2);"
                 "const { parentPort } = require('worker_threads'); const fs = require('fs'); const p = require('path');"
                 "const out = {};"
                 "try { fs.writeFileSync('worker.txt', 'ok'); out.work = 'ok'; } catch (e) { out.work = e.code; }"
                 "try { fs.writeFileSync(p.join(process.cwd(), up, up, up, 'worker-escape.txt'), 'x'); out.escape = 'WROTE'; } catch (e) { out.escape = e.code; }"
                 "try { require('child_process').execSync('id'); out.child = 'RAN'; } catch (e) { out.child = e.code; }"
                 "parentPort.postMessage(out);")
    worker = ("const { Worker } = require('worker_threads');"
              "const w = new Worker(" + json.dumps(in_worker) + ", { eval: true });"
              "w.on('message', (m) => console.log(JSON.stringify(m)));"
              "w.on('error', (e) => console.log('ERR ' + e.code));")
    out = run("node", "-e", worker)
    check(out["ok"] and out["stdout"].strip() == '{"work":"ok","escape":"ERR_ACCESS_DENIED","child":"ERR_ACCESS_DENIED"}',
          "a worker thread runs and keeps the file and process limits", out)
    # a Worker with its own execArgv replaces the inherited Node flags (Node's documented behaviour): the libc hooks of
    # wkfs.c still hold the same lines in that worker
    way_out_worker = ("const up = '.'.repeat(2);"
                      "const { parentPort } = require('worker_threads'); const fs = require('fs'); const p = require('path');"
                      "const out = {};"
                      "try { fs.writeFileSync(p.join(process.cwd(), up, up, up, 'worker-escape.txt'), 'x'); out.escape = 'WROTE'; } catch (e) { out.escape = e.code || e.message; }"
                      "try { const r = require('child_process').spawnSync('id'); out.child = r.error ? r.error.code : 'RAN'; } catch (e) { out.child = e.code || e.message; }"
                      "parentPort.postMessage(out);")
    way_out = ("const { Worker } = require('worker_threads');"
               "const w = new Worker(" + json.dumps(way_out_worker) + ", { eval: true, execArgv: ['--no-permission'] });"
               "w.on('message', (m) => console.log(JSON.stringify(m)));"
               "w.on('error', (e) => console.log('ERR ' + e.code));")
    out = run("node", "-e", way_out)
    check(out["ok"] and "WROTE" not in out["stdout"] and "RAN" not in out["stdout"] and "uid=" not in out["stdout"],
          "a worker that drops the Node flags with execArgv still cannot leave the work folder or start a program", out)

    out = run("bash", "-c", "python3 -c 'print(6*7)'; node -e 'console.log(6*7)'; echo hi | python3 -c 'print(input())'; "
              "timeout 20 python -c 'print(\"nested\")'; python3 --version; node --version")
    check(out["ok"] and out["stdout"].split() [:4] == ["42", "42", "hi", "nested"] and "Python 3." in out["stdout"],
          "python3 and node work inside exec bash -c, also behind a pipe and timeout", out)
    for command in ("echo 'print(1)' > s.py; python3 s.py", "echo 'print(1)' | python3", "echo 'console.log(1)' > s.js; node s.js"):
        out = run("bash", "-c", command)
        check(out["exitCode"] == 2 and "1\n" != out["stdout"], f"inside bash, unjudged code is refused: {command}", out)

    out = run("bash", "-c", "printf 'print(\"from a file\")\\n' > proof.py; printf 'console.log(\"js file\")\\n' > proof.js")
    check(out["ok"], "script files written to the work folder", out)
    check(run("python3", "proof.py")["stdout"] == "from a file\n", "a python script file runs after being read and judged")
    check(run("node", "proof.js")["stdout"] == "js file\n", "a node script file runs after being read and judged")
    run("bash", "-c", "printf '#%.0s' $(seq 1 9000) > long.py")
    check("longer than" in cli("exec", "python3", "long.py"), "a script longer than the harness can judge is refused")
    check("harness refused" in cli("exec", "bash", "-c", "git commit --no-verify -m x; python3 -c 'print(1)'"),
          "a command the harness refuses never reaches python3")

    held = runtime_pids()
    wait_until(True, "refill after calls")
    held = runtime_pids()
    check(len(held) <= 2, "no more than one waiting process per runtime", held)
    memory = {command.split()[0].rsplit("/", 1)[-1]: pss_kb(pid) for pid, command in held.items()}
    print(f"MEASURE memory held by the waiting processes (PSS KB): {memory}")

    for name, args in (("python3", ["python3", "-c", "print(1)"]), ("node", ["node", "-e", "console.log(1)"])):
        warm, cold, warm_wall, cold_wall = [], [], [], []
        for _ in range(5):
            wait_until(True, "refill before a timed call")
            time.sleep(1.5)
            began = time.time()
            out = run(*args)
            warm_wall.append((time.time() - began) * 1000)
            check(out["ok"] and out["started"] == "waiting", f"{name} timed call used the waiting process", out)
            warm.append(out["runtimeMs"])
            wait_until(True, "refill before killing")
            # kill until ps lists no runtime process: the state the row needs, bounded at 10 s; a single snapshot
            # missed a process the app had just refilled, and a kill that had not landed yet was still served
            end = time.time() + 10
            pids = runtime_pids()
            while pids and time.time() < end:
                for pid in pids:
                    adb("shell", "kill", "-9", pid, check=False)
                time.sleep(0.2)
                pids = runtime_pids()
            check(not pids, f"{name}: no waiting process is left before the call", pids)
            began = time.time()
            out = run(*args)
            cold_wall.append((time.time() - began) * 1000)
            check(out["ok"] and out["started"] == "fresh", f"{name}: a dead waiting process does not block the call", out)
            cold.append(out["runtimeMs"])
        print(f"MEASURE {name}: first answer without waiting process {statistics.median(cold)} ms, with {statistics.median(warm)} ms "
              f"(medians of 5; whole MCP round trip including the harness {statistics.median(cold_wall):.0f} / "
              f"{statistics.median(warm_wall):.0f} ms)")
        if name == "python3":
            check(statistics.median(warm) < 150, "waiting python3 answers print(1) in under 150 ms", warm)

    wait_until(True, "before memory pressure")
    app_pid = adb("shell", "pidof", PKG).split()[0]
    adb("shell", "am", "send-trim-memory", app_pid, "RUNNING_CRITICAL")
    wait_until(False, "waiting processes under memory pressure")
    check(run("python3", "-c", "print(1)")["ok"], "a call still works after they were given back")
    wait_until(True, "refill after a call")
    adb("shell", "dumpsys", "battery", "unplug")
    battery_saver_on()
    wait_until(False, "waiting processes under battery saver")
    check(run("python3", "-c", "print(1)")["ok"], "a call works in battery saver")
    wait_until(False, "no refill in battery saver")
    adb("shell", "cmd", "power", "set-mode", "0")
    adb("shell", "dumpsys", "battery", "reset")
    wait_until(True, "they wait again after battery saver", 90)
    check(True, "given back under memory pressure and battery saver, started again afterwards")
    print(f"MEASURE checks run: {len(CHECKS)}, all passed")


def diagnostics():
    """What the app and the loader said, for a failed run."""
    log = adb("logcat", "-d", "-b", "main,system,crash", "-t", "8000", check=False)
    wanted = re.compile(r"AppBotRuntime|AppBotShell|libwk|linker|FATAL|AndroidRuntime|DEBUG   :|libc    :|python\.std|"
                        r"tombstone|UnsatisfiedLink|quickjs|16 ?KB|kivilab\.appbot.*(died|crash|kill)|ActivityManager.*kivilab|"
                        r"lowmemorykiller|AppBotMcp|McpServer")
    print(f"app pid now: {adb('shell', 'pidof', PKG, check=False).strip() or 'none'}")
    try:
        print(f"core_status runtimes: {json.loads(tool('core_status', {}))['runtimes']}")
    except (Exception, SystemExit) as error:  # the app may be gone; the rest is still wanted
        print(f"core_status runtimes: not read ({type(error).__name__})")
    # a device that ran out of memory: who holds it (native children such as python3 and node are not in lmkd's lines)
    print("--- memory ---")
    print(adb("shell", "head", "-n", "8", "/proc/meminfo", check=False).strip())
    ps = adb("shell", "ps", "-A", "-o", "RSS,PID,PPID,NAME", check=False).splitlines()[1:]
    rows = sorted((row.split(None, 3) for row in ps), key=lambda r: -int(r[0]) if r and r[0].isdigit() else 0)
    print("\n".join(" ".join(r) for r in rows[:15]))
    print("--- logcat (runtime lines) ---")
    print("\n".join([line for line in log.splitlines() if wanted.search(line)][-80:]))


if __name__ == "__main__":
    try:
        main()
    except BaseException:
        if len(sys.argv) > 1:
            diagnostics()
        raise
