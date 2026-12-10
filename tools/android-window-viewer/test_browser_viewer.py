import json
from threading import Thread
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from browser_viewer import WindowViewerServer
from test_viewer import Handler, TARGET, TOKEN, VIEW_ID
from http.server import ThreadingHTTPServer
from viewer import Client


class BrowserBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.mobile = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.mobile.requests, self.mobile.clicked = [], 0
        self.mobile.label = "대상 버튼"
        self.mobile.stale = self.mobile.secure = self.mobile.wrong_frame = False
        self.pc = WindowViewerServer(Client(f"http://127.0.0.1:{self.mobile.server_port}/mcp", TOKEN))
        self.threads = []
        for s in (self.mobile, self.pc):
            t = Thread(target=s.serve_forever, daemon=True)
            t.start()
            self.threads.append(t)

    def tearDown(self):
        for s in (self.pc, self.mobile):
            s.shutdown()
            s.server_close()
        for t in self.threads:
            t.join(timeout=2)

    def post(self, path, body, *, origin=None, session=None):
        q = Request(self.pc.origin + path, data=json.dumps(body).encode(), headers={
            "Content-Type": "application/json",
            "Origin": origin or self.pc.origin,
            "X-WK-Session": self.pc.session if session is None else session,
        })
        with urlopen(q, timeout=3) as result:
            return json.load(result)

    def test_loopback_document_contains_no_phone_bearer(self):
        with urlopen(self.pc.origin, timeout=3) as result:
            self.assertEqual(result.headers["Cache-Control"], "no-store")
            self.assertIn("frame-ancestors 'none'", result.headers["Content-Security-Policy"])
            doc = result.read().decode()
        self.assertIn(self.pc.session, doc)
        self.assertNotIn(TOKEN, doc)
        self.assertEqual(self.mobile.requests, [])

    def test_origin_or_nonce_failure_never_contacts_phone(self):
        for args in ({"origin": "https://example.invalid"}, {"session": "not-local"}):
            with self.assertRaises(HTTPError) as raised:
                self.post("/api/click", dict(TARGET.args(), viewId=VIEW_ID, label="대상 버튼"), **args)
            self.assertEqual(raised.exception.code, 403)
        self.assertEqual(self.mobile.requests, [])

    def test_view_targets_one_window_and_never_auto_clicks(self):
        windows = self.post("/api/windows", {})["windows"]
        self.assertEqual(windows, [dict(TARGET.args(), focused=False)])
        view = self.post("/api/view", TARGET.args())
        self.assertEqual((view["width"], view["height"]), (1, 1))
        self.assertTrue(view["png"].startswith("iVBOR"))
        self.assertEqual(view["buttons"], [[VIEW_ID, "대상 버튼"]])
        self.assertEqual(self.mobile.clicked, 0)
        self.assertTrue(self.post("/api/click", dict(TARGET.args(), viewId=VIEW_ID, label="대상 버튼"))["ok"])
        self.assertEqual(self.mobile.clicked, 1)
        self.mobile.secure = True
        view = self.post("/api/frame", TARGET.args())
        self.assertEqual(view, {"frameError": "android_protected_window"})

    def test_rejects_caller_route_override(self):
        with self.assertRaises(HTTPError) as raised:
            self.post("/api/click", dict(TARGET.args(), viewId=VIEW_ID, label="대상 버튼", endpoint="http://example.invalid"))
        self.assertEqual(raised.exception.code, 404)
        self.assertEqual(self.mobile.requests, [])


if __name__ == "__main__":
    unittest.main()
