"""Offline contract tests; simulated HTTP server, never a real Android device."""
import base64
import json
import struct
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import unittest
import zlib

from viewer import Client, ViewerError, Window, actionable

TARGET = Window("kr.wk.fixture", 2, 41)
VIEW_ID = "kr.wk.fixture:id/confirm"
TOKEN = "fixture-bearer-not-a-real-secret"


def make_png():
    def chunk(name, data):
        return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0)) + chunk(
        b"IDAT", zlib.compress(b"\x00\x11\x22\x33\xff")
    ) + chunk(b"IEND", b"")


def text(obj):
    return {"type": "text", "text": json.dumps(obj)}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            self.send_error(401)
            return
        msg = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        call = msg["params"]
        name, a = call["name"], call["arguments"]
        self.server.requests.append((name, a))
        exact = (a.get("package") == TARGET.package_name and a.get("displayId") == TARGET.display_id
                 and a.get("windowId") == TARGET.window_id) if name == "a11y_snapshot" else all(
            a.get(k) == v for k, v in TARGET.args().items())
        error = False
        if name == "a11y_windows":
            content = [text({"windows": [dict(TARGET.args(), focused=False)]})]
        elif not exact or self.server.stale:
            error = True
            content = [text({"error": "target_not_exposed"})]
        elif name == "a11y_snapshot":
            node = {"id": VIEW_ID, "clickable": True, "text": self.server.label}
            content = [text({"ok": True, "package": TARGET.package_name, "windowId": TARGET.window_id,
                             "truncated": False, "tree": {"ref": "0", "children": [node]}})]
        elif name == "a11y_window_click":
            self.server.clicked += 1
            content = [text(dict(TARGET.args(), ok=True, viewId=a["viewId"]))]
        elif self.server.secure:
            error = True
            content = [text({"error": "android_protected_window"})]
        else:
            meta = dict(TARGET.args(), width=1, height=1)
            if self.server.wrong_frame:
                meta["windowId"] += 1
            content = [
                {"type": "image", "mimeType": "image/png", "data": base64.b64encode(make_png()).decode()},
                text(meta),
            ]
        raw = json.dumps({"result": {"isError": error, "content": content}}).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


class DesktopContractTests(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.requests, self.server.clicked = [], 0
        self.server.label = "대상 버튼"
        self.server.stale = self.server.secure = self.server.wrong_frame = False
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.endpoint = f"http://127.0.0.1:{self.server.server_port}/mcp"
        self.client = Client(self.endpoint, TOKEN)

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)

    def test_exact_nonfocused_window_preview_with_deliberate_action(self):
        self.assertEqual(self.client.windows(), [(TARGET, False)])
        self.assertEqual(actionable(self.client.tree(TARGET)), [(VIEW_ID, "대상 버튼")])
        png, width, height = self.client.frame(TARGET)
        self.assertEqual((base64.b64decode(png), width, height), (make_png(), 1, 1))
        self.assertEqual(self.server.clicked, 0)
        self.client.click(TARGET, VIEW_ID, "대상 버튼")
        self.assertEqual(self.server.clicked, 1)
        self.assertEqual(self.server.requests[-1][1], dict(TARGET.args(), viewId=VIEW_ID))

    def test_changed_label_never_clicks(self):
        self.server.label = "다른 버튼"
        with self.assertRaisesRegex(ViewerError, "no longer available"):
            self.client.click(TARGET, VIEW_ID, "대상 버튼")
        self.assertEqual(self.server.clicked, 0)

    def test_stale_window_never_clicks(self):
        self.server.stale = True
        with self.assertRaisesRegex(ViewerError, "target_not_exposed"):
            self.client.click(TARGET, VIEW_ID, "대상 버튼")
        self.assertEqual(self.server.clicked, 0)

    def test_wrong_and_protected_frames_not_displayed(self):
        self.server.wrong_frame = True
        with self.assertRaisesRegex(ViewerError, "different window"):
            self.client.frame(TARGET)
        self.server.secure = True
        with self.assertRaisesRegex(ViewerError, "android_protected_window"):
            self.client.frame(TARGET)

    def test_duplicate_and_redacted_nodes_excluded(self):
        node = {"viewId": VIEW_ID, "clickable": True, "enabled": True}
        self.assertEqual(actionable({"children": [node, node]}), [])
        self.assertEqual(actionable(dict(node, redacted=True)), [])

    def test_bearer_and_cleartext_policy(self):
        with self.assertRaisesRegex(ViewerError, "401"):
            Client(self.endpoint, "bad").windows()
        with self.assertRaisesRegex(ViewerError, "only on localhost"):
            Client("http://example.invalid/mcp", TOKEN)
        self.assertEqual(self.server.requests, [])


if __name__ == "__main__":
    unittest.main()
