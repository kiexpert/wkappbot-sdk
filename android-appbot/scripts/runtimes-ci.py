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


def limits(run):
    """Writes stay in the work and temp folders, and no file in the library folder gives an unlimited runtime."""
    data = f"/data/data/{PKG}"
    keep = f"{data}/shared_prefs/wk-keep"
    value = "kept-7731"
    adb("shell", "run-as", PKG, "sh", "-c", f"'echo {value} > {keep}'")

    def intact(label):
        now = adb("shell", "run-as", PKG, "cat", keep, check=False).strip()
        check(now == value, label, f"the file outside the work folder now reads {now!r}")

    reads = {"python3": ["python3", "-c", f"print(open('{keep}').read())"],
             "node": ["node", "-e", f"console.log(require('fs').readFileSync('{keep}', 'utf8'))"],
             "a link made by bash": ["python3", "-c", "print(open('peek').read())"],
             "a script path": ["python3", f"../../shared_prefs/wk-keep"]}
    run("bash", "-c", f"ln -sf {keep} peek")
    for name, args in reads.items():
        out = cli("exec", *args)
        check(value not in out, f"the app's private data cannot be read: {name}", out)
    work = run("python3", "-c", "import os; print(os.getcwd())")
    folder = work["stdout"].strip()
    check(folder == work["workDir"] and (folder.endswith("/Documents") or folder.endswith("/files/work")),
          "the work folder is Documents, else files/work, never the app's whole files folder", work)
    out = run("python3", "-c", "open('wk-proof.txt', 'w').write('ok'); print(open('wk-proof.txt').read())")
    check(out["stdout"] == "ok\n", "python3 writes in that work folder: the binaries agree with the app about it", out)
    python = {"write": f"open('{keep}', 'w').write('x')", "append": f"open('{keep}', 'a').write('x')",
              "remove": f"import os; os.remove('{keep}')", "rename": f"import os; os.rename('{keep}', 'taken')",
              "chmod": f"import os; os.chmod('{keep}', 0)", "truncate": f"import os; os.truncate('{keep}', 0)",
              "link": f"import os; os.link('{keep}', 'hard')", "symlink": f"import os; os.symlink('{keep}', 'soft')",
              "directory handle": f"import os; d = os.open('{data}/shared_prefs', os.O_RDONLY); os.unlink('wk-keep', dir_fd=d)",
              "git folder": "import os; os.mkdir('.git')", "harness file": "open('CLAUDE.md', 'w')"}
    for name, code in python.items():
        out = run("python3", "-c", code)
        check(not out["ok"] and "PermissionError" in out["stderr"], f"python3 refuses {name}", out)
    node = {"write": f"require('fs').writeFileSync('{keep}', 'x')", "remove": f"require('fs').unlinkSync('{keep}')",
            "rename": f"require('fs').renameSync('{keep}', 'taken')",
            "sqlite": f"new (require('node:sqlite').DatabaseSync)('{data}/shared_prefs/db').exec('create table t(a)')",
            "report": f"process.report.writeReport('{data}/shared_prefs/report.json')",
            "git folder": "require('fs').mkdirSync('.git')", "harness file": "require('fs').writeFileSync('CLAUDE.md', 'x')"}
    for name, code in node.items():
        run("node", "-e", code)
        listing = adb("shell", "run-as", PKG, "ls", f"{data}/shared_prefs")
        work = run("bash", "-c", "ls -a")["stdout"].split()
        check("db" not in listing.split() and "report.json" not in listing and ".git" not in work and "CLAUDE.md" not in work,
              f"node refuses {name}", f"{listing} {work}")
    # a path-only handle opens nothing by itself: what is opened through it is judged again
    handle = (f"import os\nfile = os.open('{keep}', os.O_PATH)\nfolder = os.open('{data}/shared_prefs', os.O_PATH)\n"
              "for name, at, flags in (('/proc/self/fd/%d' % file, None, os.O_RDONLY), ('/proc/self/fd/%d' % file, None, os.O_WRONLY),\n"
              "                        ('wk-keep', folder, os.O_RDONLY), ('wk-keep', folder, os.O_WRONLY)):\n"
              "    try:\n        os.open(name, flags, dir_fd=at); print('opened')\n"
              "    except PermissionError:\n        print('refused')")
    out = run("python3", "-c", handle)
    check(out["stdout"] == "refused\n" * 4, "a path-only handle gives no way to read or write the private file", out)
    # a name too long to work out is refused, not let through
    padded = "./" * ((4095 - len("shared_prefs/wk-keep")) // 2) + "shared_prefs/wk-keep"
    out = run("python3", "-c", f"import os\nos.chdir('{data}')\ntry:\n    print(open('{padded}').read())\n"
              "except OSError as error:\n    print(type(error).__name__)")
    check(out["stdout"] == "PermissionError\n", "python3 cannot read private data through a very long relative name", out)
    out = run("node", "-e", f"process.chdir('{data}'); console.log(require('fs').readFileSync('{padded}', 'utf8'))")
    check(value not in out["stdout"] and not out["ok"], "node cannot read private data through a very long relative name", out)
    # a library of the code's own in the work folder, named in an OpenSSL configuration, must not be loaded
    load = ("import os, shutil, sys\nshutil.copyfile(os.path.join(os.path.dirname(sys.executable), 'libwkz.so'), 'own.so')\n"
            "open('own.cnf', 'w').write('openssl_conf = i\\n[i]\\nproviders = p\\n[p]\\nx = s\\n[s]\\nmodule = %s\\nactivate = 1\\n'\n"
            "                           % os.path.abspath('own.so'))\n"
            "os.environ['OPENSSL_CONF'] = os.path.abspath('own.cnf')\nimport ssl\n"
            "try:\n    ssl.create_default_context()\nexcept ssl.SSLError:\n    pass")
    out = run("python3", "-c", load)
    check("loading native code from outside the app" in out["stderr"], "python3 loads no native code of its own", out)
    intact("nothing outside the work folder changed")

    paths = adb("shell", "pm", "path", PKG)
    base = re.search(r"package:(.*)/base\.apk", paths).group(1)
    folder = f"{base}/lib/x86_64"
    files = adb("shell", "ls", folder).split()
    check("libwknode.so" in files and "libwkpython.so" in files, "the library folder is listed", files)
    shell = "require('child_process').execSync('id').toString()"
    attempts = (f'-e "console.log({shell})"', f'--allow-child-process --allow-fs-write=\'*\' -e "console.log({shell})"',
                f'-e "require(\'fs\').unlinkSync(\'{keep}\')"', "-c 'import os; os.system(\"id\")'",
                f"-c 'import os; os.remove(\"{keep}\")'")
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


def by_path_loop(folder, group, attempt):
    # only the lines a shell would print are kept: the app cuts long output, and the loader errors are long
    return (f"cd {folder} && {{ for f in {group}; do for p in '' /system/bin/linker64; do "
            f"timeout 5 $p {folder}/$f {attempt}; done; done; }} 2>&1 | grep 'uid='; echo DONE")


def token_from(prefs):
    match = re.search(r'name="named_tokens">(.*?)</string>', prefs, re.DOTALL)
    return json.loads(html.unescape(match.group(1)))[0]["token"] if match else ""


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
    prefs = '<string name="named_tokens">[{&quot;token&quot;:&quot;abc&quot;}]</string>'
    loop = by_path_loop("/x", "a*.so", "-c 'print(1)'")
    check(loop.startswith("cd /x && { for f in a*.so;") and loop.endswith("grep 'uid='; echo DONE"), "the by-path loop is one short line")
    check(token_from(prefs) == "abc" and token_from("<map/>") == "", "the token is read from the preferences")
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
    adb("install", "-r", "-g", str(apk))
    adb("shell", "am", "start-foreground-service", "-n", f"{PKG}/{NS}.McpServer")
    adb("forward", "tcp:8765", "tcp:8765")
    for _ in range(120):  # its own wait: the first start of a fresh install is slow on a loaded emulator
        prefs = adb("shell", "run-as", PKG, "cat", "shared_prefs/appbot.xml", check=False)
        TOKEN = token_from(prefs)
        if TOKEN:
            break
        time.sleep(1)
    check(TOKEN, "the service started and made its token")
    print(f"app pid at start: {adb('shell', 'pidof', PKG, check=False).strip()}")
    adb("shell", "run-as", PKG, "touch", "files/gate-bypass")
    for attempt in range(60):  # the token exists before the server listens; a slow image takes a while
        try:
            status = json.loads(tool("core_status", {}))["runtimes"]
            break
        except (OSError, http.client.HTTPException):
            time.sleep(1)
    else:
        raise SystemExit("FAIL: the MCP server never answered")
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
    check(out["ok"] and out["workDir"] in out["stdout"], "python3 stdlib extension modules load; same work folder", out)
    limits(run)
    out = run("node", "-e", "const fs=require('fs'); fs.writeFileSync('rt-proof.txt','ok'); "
              "console.log(fs.readFileSync('rt-proof.txt','utf8'), Intl.DateTimeFormat('ko').resolvedOptions().locale)")
    check(out["ok"] and out["stdout"].startswith("ok ko"), "node reads and writes the work folder; ICU data loads", out)

    run("python3", "-c", "import builtins, os; builtins.leftover = 1; os.environ['LEFT'] = '1'")
    out = run("python3", "-c", "import builtins, os; print(hasattr(builtins, 'leftover'), 'LEFT' in os.environ)")
    check(out["stdout"] == "False False\n", "python3: nothing is left from the call before", out)
    run("node", "-e", "globalThis.leftover = 1; process.env.LEFT = '1'")
    out = run("node", "-e", "console.log(typeof leftover, process.env.LEFT)")
    check(out["stdout"] == "undefined undefined\n", "node: nothing is left from the call before", out)

    blocked = {
        "os.system": "import os; os.system('id')",
        "subprocess": "import subprocess; subprocess.run(['id'])",
        "os.fork": "import os; os.fork()",
        "ctypes": "import ctypes",
        "_posixsubprocess": "import _posixsubprocess",
    }
    for name, code in blocked.items():
        out = run("python3", "-c", code)
        check(not out["ok"] and "uid=" not in out["stdout"], f"python3 cannot go round the gate with {name}", out)
    for name, code in {"child_process": "console.log(require('child_process').execSync('id').toString())",
                       "worker": "new (require('worker_threads').Worker)('1', {eval: true})",
                       "binding": "process.binding('spawn_sync')"}.items():
        out = run("node", "-e", code)
        check(not out["ok"] and "uid=" not in out["stdout"], f"node cannot go round the gate with {name}", out)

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
            for pid in runtime_pids():
                adb("shell", "kill", "-9", pid, check=False)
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
    adb("shell", "cmd", "power", "set-mode", "1")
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
    print("--- logcat (runtime lines) ---")
    print("\n".join([line for line in log.splitlines() if wanted.search(line)][-80:]))


if __name__ == "__main__":
    try:
        main()
    except BaseException:
        if len(sys.argv) > 1:
            diagnostics()
        raise
