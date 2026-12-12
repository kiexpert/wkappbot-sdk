"""Serve the WKAppBot Android-window viewer only to the local browser."""

from __future__ import annotations

import argparse
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import sys
import webbrowser

from viewer import Client, ViewerError, Window, actionable

ASSETS = Path(__file__).resolve().parent
MAX_BODY = 8192
STATIC = {
    "/": ("window.html", "text/html; charset=utf-8"),
    "/window.js": ("window.js", "text/javascript; charset=utf-8"),
    "/window.css": ("window.css", "text/css; charset=utf-8"),
}


class WindowViewerServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, client, port=0):
        self.client = client
        self.session = secrets.token_urlsafe(32)
        super().__init__(("127.0.0.1", port), Handler)
        self.host = f"127.0.0.1:{self.server_port}"
        self.origin = f"http://{self.host}"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # Neither tokens nor window content are logged.

    def _send(self, code, content_type, body):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Content-Security-Policy",
            "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "
            "img-src data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        self.end_headers()
        self.wfile.write(body)

    def _json(self, code, value):
        self._send(code, "application/json; charset=utf-8", json.dumps(value).encode())

    def do_GET(self):
        if self.headers.get("Host") != self.server.host or self.path not in STATIC:
            self._json(404, {"error": "not_found"})
            return
        file, mime = STATIC[self.path]
        payload = (ASSETS / file).read_bytes()
        if self.path == "/":
            payload = payload.replace(b"__LOCAL_WK_SESSION__", self.server.session.encode("ascii"))
        self._send(200, mime, payload)

    def do_POST(self):
        # Reject browser cross-origin requests, DNS rebinding and framed access. Pairing stays server-side.
        nonce = self.headers.get("X-WK-Session", "")
        if (self.headers.get("Host") != self.server.host or self.headers.get("Origin") != self.server.origin
            or not nonce.isascii() or not hmac.compare_digest(nonce, self.server.session)):
            self._json(403, {"error": "local_viewer_session_required"})
            return
        if self.headers.get("Content-Type", "").split(";", 1)[0] != "application/json":
            self._json(415, {"error": "json_required"})
            return
        try:
            count = int(self.headers.get("Content-Length", "0"))
            if not 0 < count <= MAX_BODY:
                self._json(413, {"error": "request_too_large_or_empty"})
                return
            a = json.loads(self.rfile.read(count))
            if not isinstance(a, dict):
                raise ValueError
            if self.path == "/api/windows" and not a:
                self._json(200, {"windows": [dict(w.args(), focused=focus) for w, focus in self.server.client.windows()]})
                return
            key = Window.parse(a)
            if self.path in {"/api/view", "/api/frame"} and set(a) == set(key.args()):
                body = {}
                if self.path == "/api/view":
                    body["buttons"] = actionable(self.server.client.tree(key))
                try:
                    png, w, h = self.server.client.frame(key)
                    body["png"], body["width"], body["height"] = png, w, h
                except ViewerError as exc:
                    body["frameError"] = str(exc)
                self._json(200, body)
                return
            if self.path == "/api/click" and set(a) == set(key.args()) | {"viewId", "label"}:
                view_id, label = a["viewId"], a["label"]
                if not isinstance(view_id, str) or not 0 < len(view_id) <= 240 or not isinstance(label, str) or len(label) > 240:
                    raise ValueError
                self.server.client.click(key, view_id, label)
                self._json(200, {"ok": True})
                return
            self._json(404, {"error": "unknown_local_operation"})
        except ViewerError as exc:
            self._json(409, {"error": str(exc)})
        except (ValueError, TypeError):
            self._json(400, {"error": "invalid_arguments"})


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", help="Already paired WKAppBot /mcp endpoint")
    parser.add_argument("--port", type=int, default=0, help="Optional localhost port (default: choose automatically)")
    parser.add_argument("--no-open", action="store_true", help="Print URL without opening the browser")
    args = parser.parse_args(argv)
    if not args.endpoint:
        parser.print_help()
        return 0
    try:
        with WindowViewerServer(Client(args.endpoint, os.environ.get("WKAPPBOT_MCP_TOKEN", "")), args.port) as server:
            print(f"WKAppBot 창 뷰어: {server.origin}/", flush=True)
            if not args.no_open:
                webbrowser.open_new_window(server.origin + "/")
            server.serve_forever()
    except KeyboardInterrupt:
        return 0
    except (ViewerError, OSError) as exc:
        print(str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
