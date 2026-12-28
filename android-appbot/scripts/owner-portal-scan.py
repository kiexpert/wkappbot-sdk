#!/usr/bin/env python3
"""Read a strictly filtered Android navigation summary through owner-authorized MCP.

Never print raw phone screen, token, HMAC secret, or API responses. Store only
generic navigation labels in the owner's private GitHub repository.
"""
import base64
import datetime
import hashlib
import hmac
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.request

GATEWAY = "https://wkappbot-mcp.kiexpert.workers.dev/owner-probe"
PRIVATE_API = "https://api.github.com/repos/kiexpert/personal-docs/contents/appbot/portal/last-scan.json"
# Only approved navigation commands, no login credentials or private data.
REQUEST = json.loads(Path("android-appbot/portal-request.json").read_text())
assert REQUEST.get("mode") in ("portal-summary", "portal-action")
if REQUEST["mode"] == "portal-action":
    assert REQUEST.get("action") in ("home", "back", "click", "type_portal_url", "open_browser", "open_portal")
BODY = json.dumps(REQUEST, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
assert len(BODY) <= 512
HEADERS = {"User-Agent": "curl/8.5.0", "Accept": "application/vnd.github+json"}


def call(url, method="GET", data=None, headers=None):
    request = urllib.request.Request(url, data=data, method=method, headers=headers or HEADERS)
    try:
        with urllib.request.urlopen(request, timeout=70) as reply:
            return reply.status, json.load(reply)
    except urllib.error.HTTPError as exc:
        if url == GATEWAY and exc.code == 409:
            try: return exc.code, json.loads(exc.read(4096))
            except (ValueError, OSError): pass
        # Never expose raw phone or API error bodies.
        return exc.code, None


def owner_probe(token, body):
    stamp = str(int(time.time() * 1000))
    signed = ("owner-probe:v2:" + stamp + ":" + hashlib.sha256(body).hexdigest()) if body else ("owner-probe:v1:" + stamp)
    signature = hmac.new(token.encode(), signed.encode(), hashlib.sha256).hexdigest()
    headers = dict(HEADERS, **{"X-AppBot-Time": stamp, "X-AppBot-Signature": signature})
    if body:
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(GATEWAY, data=body, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=70) as reply:
            return reply.status, json.load(reply), None
    except urllib.error.HTTPError as exc:
        # The stage header contains only one of three static diagnostic categories.
        stage = exc.headers.get("X-AppBot-Auth-Stage", "")
        if stage not in ("timestamp", "signature-format", "signature-mismatch"):
            stage = "unknown"
        if exc.code == 409:
            try: return exc.code, json.loads(exc.read(4096)), stage
            except (ValueError, OSError): pass
        return exc.code, None, stage


def try_gateway(token):
    return owner_probe(token, BODY)[:2]

def save_private(token, result):
    headers = dict(HEADERS,
                   **{"Authorization": "Bearer " + token,
                      "Content-Type": "application/json"})
    status, old = call(PRIVATE_API + "?ref=main", headers=headers)
    if status not in (200, 404):
        return False
    body = {
        "message": "chore(portal): store redacted Android registration navigation",
        "branch": "main",
        "content": base64.b64encode(
            (json.dumps(result, ensure_ascii=False, indent=2) + "\n").encode()).decode(),
    }
    if status == 200 and isinstance(old, dict):
        body["sha"] = old["sha"]
    created, _ = call(PRIVATE_API, "PUT", json.dumps(body).encode(), headers)
    return created in (200, 201)


def main():
    health_status, health = call(GATEWAY.replace("/owner-probe", "/health"))
    print("diagnostic_health_http=" + str(health_status))
    if isinstance(health, dict):
        for key in ("ok", "configured", "device_online", "deviceOnline", "bridge_configured", "ready"):
            if isinstance(health.get(key), bool):
                print("diagnostic_health_" + key + "=" + str(health[key]))
    last_status = 0
    candidates = []
    for name in ("GH_A", "GH_B", "GH_C"):
        token = os.environ.get(name, "").lstrip("\ufeff").strip()
        print("diagnostic_" + name + "_present=" + str(bool(token)))
        if not token:
            continue
        gh_status, _ = call(PRIVATE_API + "?ref=main", headers=dict(HEADERS, Authorization="Bearer " + token))
        print("diagnostic_" + name + "_vault_read_http=" + str(gh_status))
        candidates.append((name, token, gh_status))
    for name, token, gh_status in candidates:
        v1_status, _, v1_stage = owner_probe(token, b"")
        print("diagnostic_" + name + "_v1_http=" + str(v1_status))
        if v1_status == 401: print("diagnostic_" + name + "_v1_stage=" + str(v1_stage))
        # The same active PAT is used in the Worker, but no token is sent to it.
        status, data, v2_stage = owner_probe(token, BODY)
        last_status = status
        print("diagnostic_" + name + "_v2_http=" + str(status))
        if status == 401: print("diagnostic_" + name + "_v2_stage=" + str(v2_stage))
        if status == 401:
            continue
        if status not in (200, 409) or not isinstance(data, dict):
            print("portal_gateway_http=" + str(status))
            if REQUEST["mode"] == "portal-summary":
                continue
            return 1
        screen = data.get("screen")
        if REQUEST["mode"] == "portal-summary" and (not data.get("ok") or not isinstance(screen, dict)):
            print("portal_scan_unavailable")
            return 1
        if isinstance(screen, dict) and len(screen.get("labels", [])) > 45:
            print("portal_summary_invalid")
            return 1
        snapshot = {
            "at_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "request": REQUEST,
            "status": status,
            "ok": bool(data.get("ok")),
            "mode": REQUEST["mode"],
        }
        if isinstance(screen, dict):
            snapshot["screen"] = screen
        if REQUEST["mode"] == "portal-action":
            snapshot["performed"] = bool(data.get("performed", False))
            snapshot["reason"] = str(data.get("reason", ""))[:80]
        if not save_private(token, snapshot):
            print("portal_private_write_failed")
            if REQUEST["mode"] == "portal-summary":
                continue
            return 1
        print("portal_private_write=PASS")
        print("portal_mode=" + REQUEST["mode"])
        if isinstance(screen, dict):
            print("portal_navigation_label_count=" + str(len(screen.get("labels", []))))
            print("portal_screen_node_count=" + str(screen.get("nodes", 0)))
        if REQUEST["mode"] == "portal-action":
            print("portal_action_performed=" + str(data.get("performed", False)))
        return 0 if status == 200 and data.get("ok") else 1
    print("portal_scan_authorization_unavailable_http=" + str(last_status))
    return 1


if __name__ == "__main__":
    sys.exit(main())
