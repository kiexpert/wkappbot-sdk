"""Synthetic AppBot Git QA origin; loopback only, temp files only, fake credential only."""
from base64 import b64encode
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit
import argparse, hmac, json, os, re, ssl, subprocess

CREDENTIAL = "x-access-token:WKAPPBOT_SYNTHETIC_ONLY"
AUTH = "Basic " + b64encode(CREDENTIAL.encode()).decode()
PATH = re.compile(r"/fixture\.git/(?:info/refs|git-upload-pack|git-receive-pack)")
def git(*args, cwd=None):
    return subprocess.check_output(["git", *args], cwd=cwd, stderr=subprocess.DEVNULL).decode().strip()

HOOK = '''#!/bin/sh
set -eu
while read -r old new ref; do
  case "$ref" in refs/heads/appbot-test/*) ;; *) echo 'fixture: protected destination' >&2; exit 1 ;; esac
  case "$new" in 0000000000000000000000000000000000000000) exit 1 ;; esac
  case "$old" in 0000000000000000000000000000000000000000) old=$(git rev-parse refs/heads/main) ;; esac
  git merge-base --is-ancestor "$old" "$new" || { echo 'fixture: non-fast-forward' >&2; exit 1; }
done
'''

def seed(root):
    repo, seed = root / "fixture.git", root / "seed"
    git("init", "--bare", "--initial-branch=main", str(repo))
    git("init", "--initial-branch=main", str(seed))
    git("config", "user.name", "Synthetic Fixture", cwd=seed)
    git("config", "user.email", "fixture@example.invalid", cwd=seed)
    (seed / "fixture.txt").write_text("Base fixture\n")
    git("add", "--", "fixture.txt", cwd=seed)
    git("commit", "-m", "Seed synthetic fixture", cwd=seed)
    git("push", str(repo), "HEAD:refs/heads/main", cwd=seed)
    git("config", "http.receivepack", "true", cwd=repo)
    hook = repo / "hooks" / "pre-receive"
    hook.write_text(HOOK)
    hook.chmod(0o700)
    return repo

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_):
        pass
    def do_GET(self):
        self.serve_git()
    def do_POST(self):
        self.serve_git()
    def read_body(self):
        ceiling = 2 << 20
        transfer = self.headers.get("Transfer-Encoding", "").strip().lower()
        length = self.headers.get("Content-Length")
        if transfer == "chunked" and length is None:
            out = bytearray()
            while True:
                line = self.rfile.readline(74)
                if not re.fullmatch(rb"[0-9a-fA-F]{1,8}\r\n", line):
                    raise ValueError("invalid chunk size")
                chunk = int(line[:-2], 16)
                if chunk == 0:
                    if self.rfile.read(2) != b"\r\n":
                        raise ValueError("invalid chunk terminator")
                    return bytes(out)
                if chunk > ceiling - len(out):
                    raise OverflowError("body too large")
                fragment = self.rfile.read(chunk)
                if len(fragment) != chunk or self.rfile.read(2) != b"\r\n":
                    raise ValueError("invalid chunk data")
                out.extend(fragment)
        if transfer:
            raise ValueError("unsupported transfer framing")
        n = int(length or "0")
        if not 0 <= n <= ceiling:
            raise OverflowError("body too large")
        body = self.rfile.read(n)
        if len(body) != n:
            raise ValueError("truncated body")
        return body
    def serve_git(self):
        self.connection.settimeout(8)
        url = urlsplit(self.path)
        if not PATH.fullmatch(url.path):
            return self.send_error(404)
        if not hmac.compare_digest(self.headers.get("Authorization",""), AUTH):
            self.send_response(401)
            self.send_header("WWW-Authenticate", 'Basic realm="synthetic-git"')
            self.send_header("Content-Length","0")
            self.send_header("Connection","close")
            self.end_headers()
            self.close_connection = True
            return
        try:
            body = self.read_body()
        except OverflowError:
            return self.send_error(413)
        except (ValueError, OSError):
            return self.send_error(400)
        try:
            env = {**os.environ,"GIT_PROJECT_ROOT":str(self.server.root),"GIT_HTTP_EXPORT_ALL":"1",
                   "PATH_INFO":url.path,"QUERY_STRING":url.query,"REQUEST_METHOD":self.command,
                   "CONTENT_TYPE":self.headers.get("Content-Type",""),"CONTENT_LENGTH":str(len(body)),
                   "REMOTE_USER":"appbot","HTTP_GIT_PROTOCOL":self.headers.get("Git-Protocol","")}
            out = subprocess.run(["git","http-backend"],env=env,input=body,capture_output=True,timeout=8).stdout
            head, body = out.split(b"\r\n\r\n", 1)
            headers = dict(line.decode().split(": ", 1) for line in head.split(b"\r\n"))
        except (ValueError,OSError,subprocess.TimeoutExpired):
            return self.send_error(502)
        self.send_response(int(headers.pop("Status","200").split()[0]))
        for k,v in headers.items():
            if k.lower() not in {"connection","content-length"}:
                self.send_header(k,v)
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--cert")
    parser.add_argument("--key")
    args = parser.parse_args()
    if bool(args.cert) != bool(args.key):
        parser.error("provide both --cert and --key or neither")
    with TemporaryDirectory(prefix="appbot-git-qa-") as scratch:
        root = Path(scratch)
        repo = seed(root)
        with ThreadingHTTPServer(("127.0.0.1",args.port),Handler) as server:
            server.root = root
            scheme = "http"
            if args.cert:
                tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                tls.load_cert_chain(args.cert,args.key)
                server.socket = tls.wrap_socket(server.socket,server_side=True)
                scheme = "https"
            print(json.dumps({"url":f"{scheme}://127.0.0.1:{server.server_port}/fixture.git",
                "main":git("rev-parse","refs/heads/main",cwd=repo),"fixture":str(repo)}),flush=True)
            server.serve_forever()
