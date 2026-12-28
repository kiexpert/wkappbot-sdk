"""Host proof of the judge client (runtimes/wkjudge.c), alone and inside the family hook. Linux only: abstract sockets.

usage: wkjudge-test.py HOOK GATE_FILE    (needs cc; GATE_FILE is prepare-harness.py's wkharness-lite.sh)
       wkjudge-test.py                   (nothing to do without them)
"""
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid

HERE = pathlib.Path(__file__).resolve().parent


def server(answer, seen, delay=0.0):
    """An abstract socket that answers every request with [answer]; returns its name."""
    name = "wkjudge-" + uuid.uuid4().hex
    listener = socket.socket(socket.AF_UNIX)
    listener.bind("\0" + name)
    listener.listen(8)

    def serve():
        while True:
            client, _ = listener.accept()
            with client:
                data = b""
                while not data.endswith(b"\n"):
                    part = client.recv(65536)
                    if not part:
                        break
                    data += part
                seen.append(data)
                time.sleep(delay)
                try:
                    client.sendall(answer)
                except OSError:
                    pass

    threading.Thread(target=serve, daemon=True).start()
    return name


def main():
    if len(sys.argv) < 3:
        print("PASS: nothing to do without a hook and a gate")
        return 0
    hook, gate = (pathlib.Path(a).resolve() for a in sys.argv[1:3])
    failed = []

    def check(condition, label):
        print(("PASS " if condition else "FAIL ") + label)
        if not condition:
            failed.append(label)

    with tempfile.TemporaryDirectory() as folder:
        root = pathlib.Path(folder)
        client = root / "libwkjudge.so"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", str(HERE.parent / "runtimes" / "wkjudge.c"), "-o", str(client)],
                       check=True)
        seen = []

        def ask(name, text='"ls"', seconds="3"):
            began = time.monotonic()
            code = subprocess.run([client, name, seconds], input=text.encode(), capture_output=True, timeout=30).returncode
            return code, time.monotonic() - began

        check(ask(server(b"allow\n", seen))[0] == 0, "an allow is exit 0")
        check(seen and seen[-1] == b'judge "ls"\n', "the request is the one judge line")
        for answer in (b"refused\n", b"", b"allow", b"allowed\n", b"allow\nrefused\n", b'{"allow":true}\n'):
            check(ask(server(answer, seen))[0] != 0, f"the answer {answer!r} is a refusal")
        code, took = ask(server(b"allow\n", seen, delay=5), seconds="1")
        check(code != 0 and took < 4, "a late answer is a refusal")
        check(ask("wkjudge-" + uuid.uuid4().hex)[0] != 0, "a missing socket is a refusal")
        before = len(seen)
        check(ask(server(b"allow\n", seen), text='"a\nb"')[0] != 0 and len(seen) == before, "a raw line break is never sent")
        check(ask(server(b"allow\n", seen), text='"' + "x" * 70000 + '"')[0] != 0, "an oversize command is refused")

        app = root / "app"
        files = root / "kr.kivilab.appbot" / "files"
        work = files / "work"
        for made in (app, work, files / "home"):
            made.mkdir(parents=True)
        shutil.copy(hook, app / "wk-family-hook.sh")
        shutil.copy(gate, app / "wkharness-lite.sh")
        shutil.copy(gate.parent / "wkharness-lite-gate.sh", app / "wkharness-lite-gate.sh")
        long = "echo " + "e" * 3000 + ' "quoted" \\ end'

        def decide(family, name, command=long):
            env = {"PATH": "/usr/bin:/bin", "HOME": str(files / "home")}
            if name is not None:
                env.update(WK_JUDGE=str(client), WK_JUDGE_SOCKET=name)
            payload = json.dumps({"tool_name": "run_command", "tool_input": {"CommandLine": command}})
            done = subprocess.run(["sh", app / "wk-family-hook.sh", family, "pre", app / "wkharness-lite.sh", work],
                                  input=payload.encode(), capture_output=True, env=env, timeout=30)
            out = json.loads(done.stdout)
            if family == "agy":  # the per-call grant goes with an allow and with nothing else
                want = [f"command({command})"] if out["decision"] == "allow" else None
                check(out.get("permissionOverrides") == want, f"agy: the grant matches the {out['decision']}")
            return out.get("decision") or out["hookSpecificOutput"]["permissionDecision"]

        for family in ("agy", "codex"):
            check(decide(family, server(b"allow\n", seen)) == "allow", f"{family}: a long command the app allows passes")
            sent = json.loads(seen[-1].decode()[len("judge "):])
            check(sent == long, f"{family}: the app is asked about the whole command as it is")
            check(decide(family, server(b"refused\n", seen)) == "deny", f"{family}: a long command the app refuses is denied")
            check(decide(family, "wkjudge-" + uuid.uuid4().hex) == "deny", f"{family}: no socket is a deny")
            check(decide(family, None) == "deny", f"{family}: without the client a long command is denied")
        before = len(seen)
        check(decide("agy", server(b"allow\n", seen), "cat " + str(files / "home" / "k") + " " + "e" * 3000) == "deny"
              and len(seen) == before, "app private data is denied before the app is asked")
    print("PASS: judge client and hook" if not failed else f"FAIL: {len(failed)} rows")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
