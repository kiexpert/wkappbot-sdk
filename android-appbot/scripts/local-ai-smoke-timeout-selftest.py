"""Explicit opt-in local fixture: exercise the smoke script's actual HTTP RPC prefix."""
import argparse
import ast
import json
import os
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", action="store_true")
    args = parser.parse_args()
    if not args.run:
        parser.print_help()
        return 0
    counts = []
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            assert self.path == "/mcp"
            assert self.headers.get("Authorization") == "Bearer fixture-only"
            assert self.headers.get("Mcp-Session-Id") == "0" * 32
            assert body["method"] == "tools/call"
            name = body["params"]["name"]
            counts.append(name)
            time.sleep(9)
            answer = {"jsonrpc": "2.0", "id": body["id"],
                      "result": {"content": [{"text": json.dumps(
                          {"ok": True, "result": {"finished": True}})}]}}
            data = json.dumps(answer).encode()
            try:
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except BrokenPipeError:
                pass  # expected only on the intentionally expired negative controls
        def log_message(self, *_args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        os.environ["APPBOT_TEST_LOCAL_TOKEN"] = "fixture-only"
        os.environ["APPBOT_SMOKE_PORT"] = str(server.server_port)
        def load_prefix(file):
            source = Path(__file__).with_name(file).read_text(encoding="utf-8")
            # Execute actual source through the declaration of call(), before the emulator-only
            # top-level scenario. Never execute or change the Android fixture assertions.
            module = ast.parse(source, filename=file)
            idx = next(i for i, node in enumerate(module.body)
                       if isinstance(node, ast.FunctionDef) and node.name == "call")
            module.body = module.body[:idx + 1]
            env = {"__name__": "smoke_fixture"}
            exec(compile(module, file, "exec"), env)
            return env
        candidate = load_prefix("local-ai-smoke.py")
        def timeout_control(call, name):
            try:
                call()
            except TimeoutError:
                return
            raise AssertionError(f"expected timeout for {name}")
        timeout_control(lambda: candidate["rpc"]("tools/call",
            {"name": "browser_open", "arguments": {"url": "data:text/html,test"}},
            "0" * 32, timeout=8), "browser_open with original 8-second limit")
        answer = candidate["call"]("0" * 32, "browser_open", url="data:text/html,test")
        assert answer["ok"] and answer["result"]["finished"]
        timeout_control(lambda: candidate["call"]("0" * 32, "ai_list"), "ai_list")
        assert counts == ["browser_open", "browser_open", "ai_list"], counts
        server.shutdown()
    print("PASS: 8-second browser timeout, configured browser success, other RPC timeout; exactly one request per call")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
