"""Host proof of the phone's `wkappbot` client (runtimes/wkcli.c) against a stand-in for the app's socket (CliBroker.kt).

usage: wkcli-test.py    (needs cc; Linux only: abstract sockets)

Compiles the client with the host cc, answers on an abstract socket the way the app does (the arguments, each ending in
NUL, then one more NUL; back: '0' ok or '1' failed, then the text) and checks the wire and the exit codes.
"""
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


def server(answer, seen, hold=False):
    """An abstract socket that records one request and answers with [answer]; returns its name."""
    name = "wkcli-" + uuid.uuid4().hex
    listener = socket.socket(socket.AF_UNIX)
    listener.bind("\0" + name)
    listener.listen(8)

    def serve():
        while True:
            client, _ = listener.accept()
            with client:
                data = b""
                while True:
                    part = client.recv(65536)
                    if not part:
                        break
                    data += part
                    if data == b"\0" or data.endswith(b"\0\0"):
                        break
                fields = data.split(b"\0")
                args = []
                for field in fields:
                    if field == b"":
                        break
                    args.append(field.decode("utf-8", "replace"))
                seen.append(args)
                if hold:
                    time.sleep(5)
                try:
                    client.sendall(answer)
                except OSError:
                    pass

    threading.Thread(target=serve, daemon=True).start()
    return name


def main():
    # the client speaks Linux abstract sockets; nowhere else is there anything to prove
    if not sys.platform.startswith("linux"):
        print("PASS: nothing to do outside Linux (abstract sockets)")
        return 0
    if shutil.which("cc") is None:
        print("PASS: nothing to do without cc")
        return 0
    failed = []

    def check(condition, label):
        print(("PASS " if condition else "FAIL ") + label)
        if not condition:
            failed.append(label)

    with tempfile.TemporaryDirectory() as folder:
        client = pathlib.Path(folder) / "libwkcli.so"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", str(HERE.parent / "runtimes" / "wkcli.c"), "-o", str(client)],
                       check=True)
        seen = []

        def run(args, socket_name=None, timeout=30):
            env = {"PATH": "/usr/bin:/bin"}
            if socket_name is not None:
                env["WKAPPBOT_CLI_SOCKET"] = socket_name
            done = subprocess.run([str(client)] + args, env=env, capture_output=True, timeout=timeout)
            return done.returncode, done.stdout, done.stderr

        code, out, err = run(["skill", "read", "demo"], server(b"0# demo\n", seen))
        check(code == 0 and out == b"# demo\n", "an ok answer is exit 0 and its text")
        check(seen and seen[-1] == ["skill", "read", "demo"], "the arguments travel one by one as they were typed")

        code, out, err = run(["skill", "read", "missing"], server(b"1no such skill", seen))
        check(code == 1 and out == b"no such skill", "a failed answer is exit 1 and still prints its text")

        code, out, err = run(["skill", "list"], server(b"0" + b"x" * 300000, seen))
        check(code == 0 and out == b"x" * 300000, "a large answer is streamed whole")

        code, out, err = run(["help"])
        check(code == 2 and b"WKAPPBOT_CLI_SOCKET" in err and out == b"", "without the app's socket in the environment it says so")

        code, out, err = run(["skill", "list"], "wkcli-" + uuid.uuid4().hex)
        check(code == 2 and out == b"", "a socket nobody listens on is exit 2")

        before = len(seen)
        code, out, err = run(["skill", "read", ""], server(b"0never", seen))
        check(code == 2 and len(seen) == before, "an empty argument is refused before anything is sent")

        code, out, err = run(["skill", "read", "x" * 70000], server(b"0never", seen))
        check(code == 2 and len(seen) == before, "arguments over the size limit are refused before anything is sent")

        code, out, err = run([], server(b"1usage: wkappbot <command>", seen))
        check(code == 1 and out.startswith(b"usage: wkappbot") and seen and seen[-1] == [], "no arguments is still one request")

        code, out, err = run(["skill", "list"], server(b"", seen))
        check(code == 2, "an answer with no status byte is exit 2")

        code, out, err = run(["skill", "list"], server(b"2bad", seen))
        check(code == 2, "an unknown status byte is exit 2")

        code, out, err = run(["skill", "list"], server(b"0late", seen, hold=True))
        check(code == 0 and out == b"late", "a slow answer inside the time limit arrives")

        # the same wkcli.c compiled again as wkhippo (libwkhippo.so): own name, own socket variable, same wire
        hippo = pathlib.Path(folder) / "libwkhippo.so"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", '-DWKCLI_NAME="wkhippo"', '-DWKCLI_ENV="WKHIPPO_SOCKET"',
                        '-DWKCLI_TOKEN="WKHIPPO_TOKEN"', str(HERE.parent / "runtimes" / "wkcli.c"), "-o", str(hippo)], check=True)

        def run_hippo(args, socket_name=None, timeout=30, token=None):
            env = {"PATH": "/usr/bin:/bin"}
            if token is not None:
                env["WKHIPPO_TOKEN"] = token
            if socket_name is not None:
                env["WKHIPPO_SOCKET"] = socket_name
            done = subprocess.run([str(hippo)] + args, env=env, capture_output=True, timeout=timeout)
            return done.returncode, done.stdout, done.stderr

        code, out, err = run_hippo(["help"], server(b"0usage: wkhippo <command>", seen))
        check(code == 0 and out.startswith(b"usage: wkhippo") and seen and seen[-1] == ["-", "help"],
              "wkhippo: its arguments reach the app on its own socket and the answer is printed, with no token as -")
        run_hippo(["list"], server(b"0{}", seen), token="abc123")
        check(seen[-1] == ["abc123", "list"], "wkhippo: the launch's token travels ahead of its arguments")
        code, out, err = run_hippo(["remember", "x"], server(b"1wkhippo on this phone is read-only", seen))
        check(code == 1 and b"read-only" in out, "wkhippo: a refused verb is exit 1 with the app's text")
        code, out, err = run_hippo(["help"])
        check(code == 2 and b"wkhippo: this shell was not started by the app (WKHIPPO_SOCKET is not set)" in err and out == b"",
              "wkhippo: without its socket variable it says so under its own name")
        code, out, err = run_hippo(["help"], "wkhippo-" + uuid.uuid4().hex)
        check(code == 2 and err.startswith(b"wkhippo:") and out == b"",
              "wkhippo: a socket nobody listens on is exit 2 under its own name")

    print("PASS: wkappbot and wkhippo clients" if not failed else f"FAIL: {len(failed)} rows")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
