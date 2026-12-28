"""Local loopback tests for read-only transition polling. No emulator, credentials or writes to a real app."""
import http.client
import http.server
import importlib.util
import json
import os
from pathlib import Path
import socket
import sys
import threading
import time
import unittest
from unittest.mock import patch
import urllib.error

SPEC = importlib.util.spec_from_file_location("guarded_fixture", Path(__file__).with_name("android-node-write-check.py"))
fixture = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fixture)


class Scenario:
    def __init__(self, plans):
        self.plans = list(plans)
        self.calls = []
        self.lock = threading.Lock()
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                method = data["params"]["name"]
                with outer.lock:
                    outer.calls.append(method)
                    plan = outer.plans.pop(0) if outer.plans else "close"
                if plan == "close":
                    self.connection.shutdown(socket.SHUT_RDWR)
                    self.close_connection = True
                    return
                if isinstance(plan, tuple):  # (seconds, answer): a slow snapshot
                    time.sleep(plan[0])
                    plan = plan[1]
                if plan == "delay":
                    time.sleep(0.2)
                    plan = []
                if isinstance(plan, int):
                    self.send_response(plan)
                    self.end_headers()
                    return
                body = json.dumps({"result": {"content": [{"text": json.dumps(plan)}], "isError": False}}).encode()
                try:
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                except OSError:
                    pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        self.args = patch.object(sys, "argv", ["fixture", f"http://127.0.0.1:{self.server.server_port}", "synthetic"])
        self.env = patch.dict(os.environ, {"MCP_FIXTURE_TOKEN": "synthetic-only"})
        self.args.start()
        self.env.start()
        return self

    def __exit__(self, *args):
        self.env.stop()
        self.args.stop()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()


def node(window=2, text="verified", desc="editor"):
    return {"windowId": window, "desc": desc, "editable": True, "text": text, "packageName": "fixture.synthetic"}


class TestReadiness(unittest.TestCase):
    def test_read_only_transport_then_new_exact_window(self):
        with Scenario(["close", "delay", [node(1)], [node(2)]]) as s:
            self.assertEqual(fixture.wait_for_editor("editor", old_window=1, timeout=2, per_read=0.05), [node(2)])
            self.assertEqual(s.calls, ["a11y_find"] * 4)

    def test_bounded_persistent_failure_and_no_false_success(self):
        with Scenario(["close"] * 8) as s:
            start = time.monotonic()
            with self.assertRaises(AssertionError):
                fixture.wait_for_editor("editor", timeout=0.4, per_read=0.05)
            self.assertLess(time.monotonic() - start, 0.8)
            self.assertTrue(all(x == "a11y_find" for x in s.calls))

    def test_http401_and_503_are_not_retried(self):
        for status in [401, 503]:
            with self.subTest(status=status), Scenario([status, [node()]]) as s:
                with self.assertRaises(urllib.error.HTTPError) as cm:
                    fixture.wait_for_editor("editor", timeout=1)
                self.assertEqual(cm.exception.code, status)
                self.assertEqual(s.calls, ["a11y_find"])

    def test_wrong_window_or_ambiguous_not_accepted(self):
        with Scenario([[node(1)], [node(2), node(3)], [node(2)]]) as s:
            self.assertEqual(fixture.wait_for_editor("editor", old_window=1, timeout=2), [node(2)])
            self.assertEqual(s.calls, ["a11y_find"] * 3)

    def test_mutation_disconnect_is_never_replayed(self):
        with Scenario(["close", [node()]]) as s:
            with self.assertRaises(http.client.RemoteDisconnected):
                fixture.call("a11y_type", {"target": "synthetic", "text": "one-write"})
            self.assertEqual(s.calls, ["a11y_type"])

    def test_readback_retries_only_inspection_and_requires_exact(self):
        with Scenario(["close", [node(text="prior")], [node(text="verified")]]) as s:
            fixture.expect_readback("editor", "verified")
            self.assertEqual(s.calls, ["a11y_find"] * 3)

    def test_readback_one_slow_snapshot_then_the_right_text(self):
        # Seen on the emulator: one snapshot slower than 3 s. It must not use up the whole readback.
        with Scenario([(3.5, [node(text="prior")]), [node(text="verified")]]) as s:
            fixture.expect_readback("editor", "verified")
            self.assertEqual(s.calls, ["a11y_find"] * 2)

    def test_readback_never_the_right_text_fails_in_bounded_time(self):
        with Scenario([[node(text="prior")]] * 20) as s:
            start = time.monotonic()
            with self.assertRaises(AssertionError):
                fixture.expect_readback("editor", "verified", total=0.6)
            self.assertLess(time.monotonic() - start, 1.5)
            self.assertTrue(all(x == "a11y_find" for x in s.calls))


if __name__ == "__main__":
    unittest.main(verbosity=2)
