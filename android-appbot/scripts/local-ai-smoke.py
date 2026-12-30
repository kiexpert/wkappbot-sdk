"""Same-device MCP check against a disposable Android fixture, loopback only."""
import json
import os
import re
import subprocess
import time
import urllib.request
import sys
import uuid

if not os.getenv("APPBOT_TEST_LOCAL_TOKEN"):
    print("SKIP: local fixture token not provided; emulator-only smoke")
    sys.exit(0)
TOKEN = os.environ["APPBOT_TEST_LOCAL_TOKEN"]
PORT = int(os.getenv("APPBOT_SMOKE_PORT", "8765"))
assert 1 <= PORT <= 65535
RPC_TIMEOUT_SECONDS = 8
# BrowserController.open can wait 45s for page load before querying the page.
# Keep this one request bounded but allow the server to return its actual result.
BROWSER_OPEN_TIMEOUT_SECONDS = 120


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def rpc(method, params=None, session=None, timeout=RPC_TIMEOUT_SECONDS):
    headers = {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"}
    if session:
        headers["Mcp-Session-Id"] = session
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}).encode()
    with OPENER.open(urllib.request.Request(f"http://127.0.0.1:{PORT}/mcp", body, headers), timeout=timeout) as res:
        return json.load(res)["result"], res.headers.get("Mcp-Session-Id")


def start(name):
    _, sid = rpc("initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                              "clientInfo": {"name": name, "version": "1"}})
    assert re.fullmatch(r"[0-9a-f]{32}", sid or "")
    return sid


def call(sid, name, **params):
    timeout = BROWSER_OPEN_TIMEOUT_SECONDS if name == "browser_open" else RPC_TIMEOUT_SECONDS
    res, _ = rpc("tools/call", {"name": name, "arguments": params}, sid, timeout=timeout)
    return json.loads(res["content"][0]["text"])


a, b, c = [start("local-proof-" + i) for i in "ABC"]
assert len({a, b, c}) == 3
peers = call(a, "ai_list")
own = peers["self"]
target = call(b, "ai_list")["self"]["recipientId"]
row = next(x for x in peers["recipients"] if x["recipientId"] == target)
assert row["route"] == "local" and row["machineIdHint"] == own["machineIdHint"]
assert re.fullmatch(r"[0-9a-f]{8}", row["machineIdHint"])
assert not any(k in json.dumps(peers) for k in (a, b, c))
assert call(None, "ai_receive")["error"] == "local_session_required"
# Without a local session the shared ai_* names reach the pairing tools, not the local mailbox.
assert "self" not in call(None, "ai_list")
payload = dict(route="local", recipientId=target, text="synthetic local proof", requestId=uuid.uuid4().hex)
sent = call(a, "ai_send", **payload)
assert sent["state"] == "queued" and call(a, "ai_send", **payload) == sent
mid = sent["messageId"]
assert call(b, "ai_ack", messageId=mid)["error"] == "not_found"
assert not call(c, "ai_receive")["messages"]
assert call(c, "ai_ack", messageId=mid)["error"] == "not_found"
received = call(b, "ai_receive")["messages"]
assert len(received) == 1 and received[0]["messageId"] == mid and received[0]["trust"] == "data"
assert call(b, "ai_ack", messageId=mid)["state"] == "delivered"
assert call(a, "ai_status", messageId=mid)["state"] == "delivered"
assert call(a, "ai_send", **{**payload, "route": "pr_comment"})["error"] == "unsupported_route"
note = call(a, "ai_send", **{**payload, "recipientId": own["recipientId"], "requestId": uuid.uuid4().hex})
assert any(x["messageId"] == note["messageId"] for x in call(a, "ai_receive")["messages"])
assert call(a, "ai_ack", messageId=note["messageId"])["state"] == "delivered"
print("PASS: same-device machine hint, exact recipient, isolation, retry, self-send, ACK")


main_activity = os.getenv("APPBOT_TEST_BROWSER_ACTIVITY")
if main_activity:
    def adb(*args):
        return subprocess.check_output(["adb", "shell", *args], timeout=12, text=True)

    def eventually(check, message):
        for _ in range(25):
            value = check()
            if value:
                return value
            time.sleep(.3)
        raise AssertionError(message)

    browser_activity = main_activity.replace(".MainActivity", ".BrowserActivity").split("/")[-1]
    adb("am", "start", "-W", "-n", main_activity)
    before_open = time.monotonic()
    opened = call(a, "browser_open", url="data:text/html,%3Ctitle%3EAppBot%20control%20fixture%3C%2Ftitle%3E")
    outcome = opened.get("result")
    outcome = outcome if isinstance(outcome, dict) else {}
    print("browser handoff fixture:", {"elapsedMs": round((time.monotonic() - before_open) * 1000),
          "ok": opened.get("ok") is True, "finished": outcome.get("finished") is True,
          "errorPresent": bool(opened.get("error") or outcome.get("error")),
          "expectedTitle": outcome.get("title") == "AppBot control fixture",
          "lent": outcome.get("lent") is True}, flush=True)
    if not (opened.get("ok") is True and outcome.get("finished") is True) or outcome.get("lent") is True:
        try:
            # Only fixed booleans/counters from this debug diagnostic, never page text or URL.
            rows = adb("logcat", "-d", "-s", "AppBotBrowserProof:D", "*:S")
            pattern = r"open_wait finished=(?:true|false) started=(?:true|false) jump=(?:true|false) " \
                      r"ignoredFinishes=\d+ dropped=(?:true|false) current=(?:true|false) errorPresent=(?:true|false)"
            for line in re.findall(pattern, rows)[-3:]:
                print("browser handoff diagnostic:", line, flush=True)
            word = r"(?:none|asked|sdk-home|other-data|about|other-web|other)"
            document = (r"open_doc view=" + word + r" progress=\d+ ready=(?:loading|interactive|complete|unknown) "
                        r"titleLen=-?\d+ startedBy=" + word + r" starts=\d+ attached=(?:true|false) shown=(?:true|false) "
                        r"freeMb=\d+ viewAgeS=\d+ appAgeS=\d+")
            for line in re.findall(document, rows)[-3:]:
                print("browser handoff document:", line, flush=True)
            sight = r"windowVisibility=\d+ hasFocus=(?:true|false)"
            lend = (r"open_lend finished=(?:true|false) movedMs=-?\d+ finishedMs=-?\d+ before " + sight + " after " + sight +
                    r" priority=\d+ waived=(?:true|false) screenOn=(?:true|false)")
            for line in re.findall(lend, rows)[-3:]:
                print("browser handoff lending:", line, flush=True)
        except (subprocess.SubprocessError, OSError):
            print("browser handoff diagnostic unavailable", flush=True)
    assert opened["ok"] and opened["result"]["finished"]
    assert call(a, "browser_need_human", reason="Synthetic browser-control fixture")["ok"]

    def browser_on_top():
        return any("topResumedActivity" in line and browser_activity in line
                   for line in adb("dumpsys", "activity", "activities").splitlines())

    eventually(browser_on_top, "fixture never entered the human browser")
    assert not call(a, "ai_receive")["messages"]
    adb("input", "keyevent", "4")  # the owner closes the human UI and hands back control
    messages = eventually(lambda: call(a, "ai_receive")["messages"], "opener did not receive handoff")
    assert len(messages) == 1, messages
    event = messages[0]
    assert event["event"] == "browser_control_returned" and event["tabSlot"] == 1
    assert event["from"] == "AppBot" and event["trust"] == "data"
    assert not call(b, "ai_receive")["messages"]
    assert call(b, "ai_ack", messageId=event["messageId"])["error"] == "not_found"
    assert call(a, "ai_ack", messageId=event["messageId"])["state"] == "delivered"
    assert not call(a, "ai_receive")["messages"]
    print("PASS: real browser handoff is notified once to the opening AI only")


# The chat bar (owner 2026-12-19): select a connected AI, type, send, and the text reaches that session's ai_receive queue; its reply shows in the feed.
if main_activity:
    import xml.etree.ElementTree as ET

    focus = call(a, "app_focus")
    assert focus.get("ok") and focus.get("foregroundVerified"), focus
    print("PASS: app_focus brought AppBot to the front and verified it as the top resumed activity")

    def dump():
        adb("uiautomator", "dump", "/sdcard/chat-ui.xml")
        return ET.fromstring(adb("cat", "/sdcard/chat-ui.xml"))

    def center(node):
        l, t, r, b = map(int, re.findall(r"\d+", node.get("bounds")))
        return (l + r) // 2, (t + b) // 2

    def find(root, rid, text=None):
        for n in root.iter("node"):
            if (n.get("resource-id") or "").endswith(rid) or (n.get("resource-id") or "") == rid:
                if text is None or any(text in (d.get("text") or "") for d in n.iter("node")):
                    return n
        return None

    def tap(node):
        x, y = center(node)
        adb("input", "tap", str(x), str(y))

    def ui(check, message):
        return eventually(lambda: check(dump()), message)

    # chips are polled once a second: wait until B appears, select it, then type + send
    chip = ui(lambda r: next((n for n in r.iter("node") if (n.get("resource-id") or "").startswith("chat_peer_")
                              and any("local-proof-B" in (d.get("text") or "") for d in n.iter("node"))), None),
              "the chat bar never listed the connected AI local-proof-B")
    tap(chip)
    def ime_visible():
        # The served editor may persist after the IME hides; query actual visibility.
        dump = adb("dumpsys", "input_method")
        values = re.findall(r"(?:^|\s)mInputShown=(true|false)(?=\s|$)", dump)
        assert len(values) == 1, "emulator did not report one IME visibility flag"
        return values[0] == "true"

    setting = "show_ime_with_hard_keyboard"
    previous = adb("settings", "get", "secure", setting).strip()
    assert previous in ("null", "0", "1"), "unexpected emulator keyboard setting"
    adb("settings", "put", "secure", setting, "1")
    try:
        field = ui(lambda r: find(r, "chat_input"), "chat input missing")
        tap(field)
        eventually(ime_visible, "the keyboard was never visible before Send")
        adb("input", "text", "hello%sfrom%sowner")
        # The bar rides up with the keyboard animation: tap only once Send has stopped moving.
        seen = []
        def settled_send(root):
            node = find(root, "chat_send")
            if node is None:
                return None
            seen.append(node.get("bounds"))
            return node if len(seen) >= 3 and len(set(seen[-3:])) == 1 else None
        send = ui(settled_send, "send button missing or still moving")
        assert ime_visible(), "the keyboard closed before Send"
        print("diag chat_send:", {k: send.get(k) for k in ("bounds", "enabled")})
        tap(send)
        try:
            eventually(lambda: not ime_visible(), "Send did not hide the keyboard on its own")
        except AssertionError:
            # Say whether Send fired at all (text cleared, focus dropped) before failing.
            node = find(dump(), "chat_input")
            print("diag chat_input:", None if node is None else {k: node.get(k) for k in ("text", "focused", "bounds")})
            print("diag texts:", [n.get("text") for n in dump().iter("node") if n.get("text")][-12:])
            print("diag windows:", [l.strip() for l in adb("dumpsys", "window").splitlines() if "InputMethod" in l and "mFrame" in l][:3])
            raise
        def input_blurred(root):
            node = find(root, "chat_input")
            return node is not None and node.get("focused") == "false"

        ui(input_blurred, "Send did not clear chat input focus")
    finally:
        if previous == "null":
            adb("settings", "delete", "secure", setting)
        else:
            adb("settings", "put", "secure", setting, previous)
    print("PASS: Send dismisses the visible keyboard and clears chat input focus without an extra key")
    got = eventually(lambda: call(b, "ai_receive")["messages"], "the typed text never reached B's ai_recv queue")
    assert got[0]["text"] == "hello from owner" and got[0]["from"] == "appbot-owner" and got[0]["trust"] == "data", got
    assert not call(c, "ai_receive")["messages"] and not call(a, "ai_receive")["messages"]
    assert call(b, "ai_ack", messageId=got[0]["messageId"])["state"] == "delivered"
    me = call(b, "ai_list")["app"]["recipientId"]
    assert me == "appbot-owner"
    assert call(b, "ai_send", route="local", recipientId=me, text="reply-from-B", requestId=uuid.uuid4().hex)["state"] == "delivered"
    ui(lambda r: any("reply-from-B" in (n.get("text") or "") for n in r.iter("node")) or None, "the reply never showed in the chat feed")
    print("PASS: chat bar selects a connected AI, sends through the ai_send mailbox, and the reply appears under it")
