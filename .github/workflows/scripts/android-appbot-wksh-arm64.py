#!/usr/bin/env python3
"""The APK's arm64 shell, really run (qemu-user, bionic from android-appbot-arm64-sysroot.sh): the app's self-check rows, as in
PhoneShell.selfCheck, then the data-safety rows.

usage: android-appbot-wksh-arm64.py PATH/arm64-v8a/libwksh.so   (with no arguments it does nothing)
"""
import os
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import android_appbot_wksh_bytes as data  # noqa: E402

FAILED = []


def row(name, check):
    try:
        problem = check()
    except Exception as e:  # a row that cannot be asked is a failed row
        problem = "%s: %s" % (type(e).__name__, e)
    if problem:
        FAILED.append(name)
    print("%s %s%s" % ("FAIL" if problem else "PASS", name, ": " + str(problem)[:300] if problem else ""), flush=True)


def main(binary):
    shell = data.Local(os.path.abspath(binary), {"PATH": "/system/bin"})
    os.chmod(shell.shell, 0o755)
    with open(binary, "rb") as f:
        head = f.read(20)
    row("the binary is arm64", lambda: None if head[18:20] == b"\xb7\x00" else "ELF machine %s" % head[18:20].hex())

    def says(source, stdout, code=0):
        def check():
            a = shell.run(source)
            if a["stdout"] != stdout or a["exitCode"] != code:
                return "exit %s, stdout %r, stderr %r" % (a["exitCode"], a["stdout"][:80], a["stderr"][-120:])
        return check

    row("self-check: echo", says("echo ready", b"ready\n"))
    row("self-check: pipe into a program", says("echo piped | /system/bin/cat", b"piped\n"))
    row("self-check: exit code", says("exit 7", b"", 7))
    row("self-check: Korean", says("echo 한글", "한글\n".encode()))

    def byte_copy():
        content = bytes(range(256)) * 4
        shell.put("in", content)
        a = shell.run("cat in > out")
        if a["exitCode"] != 0 or shell.get("out") != content:
            return "exit %s, %d bytes" % (a["exitCode"], len(shell.get("out") or b""))

    row("self-check: byte copy", byte_copy)
    data.run_rows(shell, row)
    print("RESULT %s: %d rows failed" % ("FAIL" if FAILED else "PASS", len(FAILED)))
    sys.exit(1 if FAILED else 0)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: %s libwksh.so (nothing run)" % os.path.basename(sys.argv[0]))
        sys.exit(0)
    main(sys.argv[1])
