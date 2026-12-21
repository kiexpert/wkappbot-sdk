"""Validate one Android emulator updater RPC response without logging payloads."""

import json
import re
import sys


def verify(raw):
    if not raw.strip():
        return "empty HTTP body"
    try:
        envelope = json.loads(raw)
    except (UnicodeError, ValueError):
        return "invalid JSON-RPC response"
    if not isinstance(envelope, dict) or envelope.get("jsonrpc") != "2.0" or envelope.get("id") != 9:
        return "unexpected JSON-RPC envelope"
    if "error" in envelope:
        return "JSON-RPC error envelope"
    result = envelope.get("result")
    if not isinstance(result, dict):
        return "missing JSON-RPC result"
    content = result.get("content")
    if not isinstance(content, list) or not content or not isinstance(content[0], dict):
        return "missing MCP content"
    body = content[0].get("text")
    if not isinstance(body, str):
        return "missing MCP text"
    if result.get("isError") is True:
        refusal = re.match(r"\AREFUSED\[(no-session-lock|on-load-lock|skills-lock|intent-lock)\]:", body)
        if refusal:
            return f"MCP refused ({refusal[1]})"
        return "MCP tool returned an error"
    try:
        status = json.loads(body)
    except ValueError:
        return "non-JSON MCP status"
    if not isinstance(status, dict) or status.get("accepted") is not True:
        return "updater did not accept the check"
    return None


if __name__ == "__main__":
    problem = verify(sys.stdin.buffer.read())
    if problem:
        sys.exit(f"FAIL: Android emulator APK update check: {problem}")
