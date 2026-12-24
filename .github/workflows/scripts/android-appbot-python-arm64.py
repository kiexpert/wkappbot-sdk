#!/usr/bin/env python3
"""The APK's arm64 python3, really run (on an arm64 machine, bionic from android-appbot-arm64-sysroot.sh), laid out as an installed
app: phones are arm64 only and the emulator rows are x86_64. No app answers here, so no program can be started at all.

usage: android-appbot-python-arm64.py unpack APK     puts the files where the phone would (needs sudo)
       android-appbot-python-arm64.py rows           runs the rows
(with no arguments it does nothing)
"""
import json
import os
import subprocess
import sys
import zipfile

PKG = "kr.kivilab.appbot.debug"
LIB = "/data/app/%s-ci/lib/arm64" % PKG
FILES = "/data/user/0/%s/files" % PKG
HOME = FILES + "/runtimes/python"


def unpack(apk):
    subprocess.run(["sudo", "mkdir", "-p", "/data"], check=True)
    subprocess.run(["sudo", "chown", str(os.getuid()), "/data"], check=True)
    for folder in (LIB, HOME, FILES + "/work", "/data/user/0/%s/cache" % PKG):
        os.makedirs(folder, exist_ok=True)
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if name.startswith("lib/arm64-v8a/"):
                target = os.path.join(LIB, os.path.basename(name))
                with open(target, "wb") as out:
                    out.write(z.read(name))
                os.chmod(target, 0o755)
        index = json.loads(z.read("assets/runtimes/index.json"))
        with z.open("assets/runtimes/python-stdlib.zip") as packed, zipfile.ZipFile(packed) as stdlib:
            stdlib.extractall(HOME)
    for name, library in index["abis"]["arm64-v8a"].items():
        os.makedirs(os.path.dirname(os.path.join(HOME, name)), exist_ok=True)
        os.symlink(os.path.join(LIB, library), os.path.join(HOME, name))


def rows():
    failed = []

    def row(name, code, expect, fails=False):
        done = subprocess.run([LIB + "/libwkpython.so", "-c", code], capture_output=True, text=True, timeout=120,
                              env={"WKRT_HOME": HOME, "HOME": FILES + "/work", "PATH": "/system/bin"}, cwd=FILES + "/work")
        ok = (done.returncode != 0 and expect in done.stderr) if fails else (done.returncode == 0 and done.stdout == expect)
        if not ok:
            failed.append(name)
        print("%s %s%s" % ("PASS" if ok else "FAIL", name, "" if ok else ": exit %s, %r %r" % (
            done.returncode, done.stdout[-200:], done.stderr[-600:])), flush=True)

    row("print", "print(6 * 7)", "42\n")
    row("the standard modules import", "import subprocess, asyncio, venv, sqlite3, ssl, lzma, bz2, zlib, decimal, _posixsubprocess; print('ok')", "ok\n")
    row("asyncio.run", "import asyncio\nasync def f():\n    await asyncio.sleep(0.01)\n    return 7\nprint(asyncio.run(f()))", "7\n")
    row("sqlite3 in memory and on a file", "import sqlite3\nfor name in (':memory:', 'rows.db'):\n    db = sqlite3.connect(name)\n"
        "    db.execute('create table if not exists t(a)'); db.execute('insert into t values (7)'); db.commit()\n"
        "    print(db.execute('select a from t').fetchone()[0]); db.close()", "7\n7\n")
    row("subprocess needs the app", "import subprocess; subprocess.run(['id'])", "PermissionError", fails=True)
    row("the launcher itself starts nothing", "import os; os.system('id')", "PermissionError", fails=True)
    print("RESULT %s: %d rows failed" % ("FAIL" if failed else "PASS", len(failed)))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    if sys.argv[1:2] == ["unpack"] and len(sys.argv) == 3:
        unpack(sys.argv[2])
    elif sys.argv[1:] == ["rows"]:
        rows()
    else:
        print("usage: %s unpack APK | rows (nothing done)" % os.path.basename(sys.argv[0]))
