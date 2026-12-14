#!/usr/bin/env python3
"""Opt-in MCP receiver for a named AppBot pairing. Output is data, never executable."""
import argparse
import json
import os
import sys
import time
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("endpoint", help="Exact AppBot /mcp URL")
    parser.add_argument("--once", action="store_true", help="Fetch once without waiting instead of keeping a receive lease")
    if len(sys.argv) == 1:
        parser.print_help()
        return
    args = parser.parse_args()
    url = urllib.parse.urlsplit(args.endpoint)
    if not (url.hostname and url.path == "/mcp" and not (url.username is not None or
            url.password is not None or url.query or url.fragment) and
            (url.scheme == "https" or (url.scheme == "http" and url.hostname in ("127.0.0.1", "::1")))):
        parser.error("Use the exact HTTPS AppBot /mcp URL, or HTTP loopback for a local bridge.")
    token = os.environ.get("APPBOT_MCP_TOKEN", "").strip()
    if not token:
        parser.error("Provide the approved pairing credential via APPBOT_MCP_TOKEN.")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def call(*argv):
        req = urllib.request.Request(args.endpoint, json.dumps({
            "jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": "wkappbot_cli", "arguments": {"args": ["ai", *argv]}},
        }).encode(), {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        with opener.open(req, timeout=25) as response:
            result = json.loads(json.load(response)["result"]["content"][0]["text"])
        if result.get("ok") is not True:
            raise RuntimeError(result.get("error", "mailbox request failed"))
        return result

    seen = {}
    while True:
        now = time.monotonic()
        seen = {k: t for k, t in seen.items() if now - t < 600}
        # `ai recv` blocks until a message arrives or its 15 s default wait ends.
        for msg in call("recv", "0" if args.once else "15000")["messages"]:
            mid = msg["messageId"]
            if mid not in seen:
                print(json.dumps({"messageId": mid, "from": msg["from"], "text": msg["text"]},
                                 ensure_ascii=False), flush=True)
                seen[mid] = now
            call("ack", mid)
        if args.once:
            return


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (OSError, RuntimeError, ValueError, KeyError) as exc:
        # Don't print bodies, credentials, URLs, or server messages on errors.
        print(f"AppBot receiver stopped ({type(exc).__name__})", file=sys.stderr)
        sys.exit(1)
