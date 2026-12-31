#!/usr/bin/env python3
"""The bundled gh (the pinned x86_64 release) sends REST and GraphQL as plain HTTP over http_unix_socket, with the
placeholder as its only credential. A stand-in answers on the socket; nothing here reaches GitHub through gh."""
import hashlib, io, json, os, pathlib, platform, socket, subprocess, sys, tarfile, tempfile, threading, urllib.request

PLACEHOLDER = "appbot-adds-the-sign-in"
READ_SECONDS = 20  # one read on one connection; gh writes its request at once
PINS = pathlib.Path(__file__).resolve().parents[1] / "runtimes" / "tools-pins.json"


def pinned():
    found = []

    def walk(node):
        if isinstance(node, dict):
            if "gh_" in str(node.get("url", "")) and "linux_amd64" in node["url"]:
                found.append(node)
            for value in node.values():
                walk(value)

    walk(json.loads(PINS.read_text()))
    assert len(found) == 1, found
    return found[0]


def handle(conn, seen):
    """One connection. A client that closes early or sends nothing is dropped, never waited on for ever."""
    with conn:
        try:
            conn.settimeout(READ_SECONDS)
            data = b""
            while b"\r\n\r\n" not in data:
                part = conn.recv(4096)
                if not part:
                    return
                data += part
            head, _, body = data.partition(b"\r\n\r\n")
            lines = head.decode("latin-1").split("\r\n")
            headers = dict((k.lower(), v.strip()) for k, v in (line.split(":", 1) for line in lines[1:]))
            while len(body) < int(headers.get("content-length", 0)):
                part = conn.recv(4096)
                if not part:
                    return
                body += part
            seen.append((lines[0], headers, body))
            answer = b'{"login":"stand-in","data":{"viewer":{"login":"stand-in"}}}'
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\n"
                         b"Connection: close\r\n\r\n%s" % (len(answer), answer))
        except OSError:  # the read timeout, or the client went away
            return


def serve(server, seen):
    while True:
        try:
            conn, _ = server.accept()
        except OSError:
            return
        threading.Thread(target=handle, args=(conn, seen), daemon=True).start()


def stand_in_rows():
    """A client that sends nothing must not keep the stand-in from answering the next one."""
    failed = []
    for shape, stays in (("closed without sending", False), ("connected and stayed idle", True)):
        with tempfile.TemporaryDirectory() as root, socket.socket(socket.AF_UNIX) as server, \
                socket.socket(socket.AF_UNIX) as silent, socket.socket(socket.AF_UNIX) as client:
            path = os.path.join(root, "row.sock")
            server.bind(path)
            server.listen(4)
            seen = []
            threading.Thread(target=serve, args=(server, seen), daemon=True).start()
            silent.connect(path)
            if not stays:
                silent.close()
            client.settimeout(5)
            client.connect(path)
            client.sendall(b"GET /row HTTP/1.1\r\nHost: stand-in\r\n\r\n")
            try:
                reply = client.recv(4096)
            except socket.timeout:
                reply = b""
            ok = reply.startswith(b"HTTP/1.1 200") and [line for line, _, _ in seen] == ["GET /row HTTP/1.1"]
            print("%s: the stand-in answers the next request after a client that %s" % ("PASS" if ok else "FAIL", shape))
            if not ok:
                failed.append(shape)
    assert not failed, failed


def main():
    # it runs the linux_amd64 gh over a unix socket
    if sys.platform != "linux" or platform.machine() != "x86_64":
        print("gh-socket-proof: nothing to run here (not Linux x86_64); it runs in android-appbot-build's JVM host job")
        return
    stand_in_rows()
    pin = pinned()
    with tempfile.TemporaryDirectory() as root:
        root = pathlib.Path(root)
        data = urllib.request.urlopen(pin["url"], timeout=120).read()
        assert hashlib.sha256(data).hexdigest() == pin["sha256"], "the gh download does not match its pin"
        with tarfile.open(fileobj=io.BytesIO(data)) as tar:
            member = next(m for m in tar.getmembers() if m.name.endswith("/bin/gh"))
            (root / "gh").write_bytes(tar.extractfile(member).read())
        (root / "gh").chmod(0o700)
        (root / "config").mkdir()
        path = str(root / "gh.sock")
        (root / "config" / "config.yml").write_text('version: "1"\nhttp_unix_socket: "%s"\n' % path)
        server = socket.socket(socket.AF_UNIX)
        server.bind(path)
        server.listen(4)
        seen = []
        threading.Thread(target=serve, args=(server, seen), daemon=True).start()
        env = {"HOME": str(root), "GH_CONFIG_DIR": str(root / "config"), "PATH": str(root / "empty"),
               "GH_TOKEN": PLACEHOLDER, "GH_DEBUG": "api"}
        for args, start in (([ "api", "user"], "GET /user "),
                            (["api", "graphql", "-f", "query=query{viewer{login}}"], "POST /graphql ")):
            before = len(seen)
            done = subprocess.run([str(root / "gh")] + args, env=env, capture_output=True, text=True, timeout=60)
            assert done.returncode == 0 and "stand-in" in done.stdout, (args, done.returncode, done.stderr[-800:])
            line, headers, _ = seen[before]
            assert line.startswith(start) and headers["host"] == "api.github.com", (line, headers.get("host"))
            assert headers["authorization"] == "token " + PLACEHOLDER, "unexpected credential"
            print("PASS: gh %s carries %s over the socket" % (pin.get("version"), line.split(" HTTP")[0]))
        server.close()
    print("GH SOCKET RESULT 2/2")


if __name__ == "__main__":
    main()
