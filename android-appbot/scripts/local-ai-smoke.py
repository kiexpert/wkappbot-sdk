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


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def rpc(method, params=None, session=None):
    headers = {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"}
    if session:
        headers["Mcp-Session-Id"] = session
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}).encode()
    with OPENER.open(urllib.request.Request(f"http://127.0.0.1:{PORT}/mcp", body, headers), timeout=8) as res:
        return json.load(res)["result"], res.headers.get("Mcp-Session-Id")


def start(name):
    _, sid = rpc("initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                              "clientInfo": {"name": name, "version": "1"}})
    assert re.fullmatch(r"[0-9a-f]{32}", sid or "")
    return sid


def call(sid, name, **params):
    res, _ = rpc("tools/call", {"name": name, "arguments": params}, sid)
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
    opened = call(a, "browser_open", url="data:text/html,%3Ctitle%3EAppBot%20control%20fixture%3C%2Ftitle%3E")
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

    def bounds(node):
        return tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))

    def center(node):
        l, t, r, b = bounds(node)
        assert r > l and b > t, "UI target must have visible bounds"
        return (l + r) // 2, (t + b) // 2

    def tag(node):
        # Android may export either the bare Compose test tag or a qualified resource name.
        return (node.get("resource-id") or "").rsplit(":id/", 1)[-1]

    def find(root, rid, text=None):
        for n in root.iter("node"):
            if tag(n) == rid and (text is None or any(text in (d.get("text") or "") for d in n.iter("node"))):
                return n
        return None

    def tap(node):
        x, y = center(node)
        adb("input", "tap", str(x), str(y))

    def ui(check, message):
        return eventually(lambda: check(dump()), message)

    # Bringing the activity forward does not select the Guide tab; select it by its own test tag.
    guide = ui(lambda r: find(r, "appbot_guide_tab"), "AppBot Guide tab not visible after app_focus")
    tap(guide)
    ui(lambda r: find(r, "chat_input"), "Guide did not show its chat input")
    ready = call(a, "ai_list")
    recipient = [p for p in ready["recipients"] if p["recipientId"] == target]
    assert len(recipient) == 1 and recipient[0]["name"] == "local-proof-B", "exact B seat not registered for A"
    wanted = recipient[0]["name"]

    def visible_chips(root):
        return [n for n in root.iter("node") if re.fullmatch(r"chat_peer_\d+", tag(n))
                and len(bounds(n)) == 4 and all(x > 0 for x in
                    (bounds(n)[2] - bounds(n)[0], bounds(n)[3] - bounds(n)[1]))]

    def chip_for(peers):
        return next((n for n in peers if any(d.get("text") == wanted for d in n.iter("node"))), None)

    def scroll_row(root, peers):
        parents = {child: p for p in root.iter("node") for child in p}
        n = peers[0]
        while n in parents:
            n = parents[n]
            rect = bounds(n)
            if n.get("scrollable") == "true" and len(rect) == 4:
                l, t, r, btm = rect
                if r - l > btm - t > 0:
                    return rect
        # Without the scrollable semantics node, the chip proves the row's y-range
        # and its immediately preceding target label gives the screen-aligned horizontal extent.
        title = find(root, "chat_target")
        assert title is not None and len(bounds(title)) == 4, "chat peer row could not be located"
        l, _, r, _ = bounds(title)
        field = find(root, "chat_input")
        assert field is not None and len(bounds(field)) == 4, "chat input bounds missing below peer row"
        # A single-line label can be narrower than the scroll row; the input is aligned to the same left edge.
        r = max(r, bounds(field)[2])
        _, t, _, btm = bounds(peers[0])
        assert r - l > btm - t > 0, "chat peer row has no horizontal swipe span"
        return l, t, r, btm

    def guide_with_peers():
        r = dump()
        return r if visible_chips(r) else None

    root = eventually(guide_with_peers, "Guide chat mounted, but no peer chip was visible for verified local seats")
    chip = None
    # The chip row is horizontal, so an offscreen recipient is absent from the visible UI tree.
    # Use its actual bounds; stop if a swipe cannot advance, and still require the exact B chip.
    for _ in range(len(ready["recipients"]) + 1):
        peers = visible_chips(root)
        assert peers, "Guide chat peer row disappeared while scrolling"
        chip = chip_for(peers)
        if chip is not None:
            break
        l, t, r, btm = scroll_row(root, peers)
        y, dx = (t + btm) // 2, (r - l) // 6
        previous = [(tag(n), bounds(n)) for n in peers]
        adb("input", "swipe", str(r - dx), str(y), str(l + dx), str(y), "350")
        root = dump()
        if [(tag(n), bounds(n)) for n in visible_chips(root)] == previous:
            break
    assert chip is not None, "Guide chat exposed peer chips but not the exact verified B chip"
    exact_tag = tag(chip)
    app_package = main_activity.split("/", 1)[0]

    def descendants(node):
        yield node
        for child in node.get("children", []):
            yield from descendants(child)

    def peer_snapshot():
        snap = call(a, "a11y_snapshot", package=app_package, displayId=0, compact=False, maxNodes=800, budget=48000)
        if snap.get("ok") is not True or snap.get("package") != app_package or type(snap.get("windowId")) is not int:
            return None
        nodes = list(descendants(snap["tree"]))
        matches = [n for n in nodes if (n.get("id") or "").rsplit(":id/", 1)[-1] == exact_tag
                   and any(d.get("text") == wanted for d in descendants(n))]
        if len(matches) == 1 and matches[0].get("clickable") is True and matches[0].get("ref"):
            return snap["windowId"], matches[0]
        return None

    # A clipped Compose peer chip can appear in a UI dump yet not get a coordinate tap.
    # Use that very chip's accessible click action on the exact current Guide window.
    win, b_action = eventually(peer_snapshot, "exact B chip did not expose a readable click action")
    pressed = call(a, "a11y_click", ref=b_action["ref"], package=app_package, windowId=win, displayId=0)
    assert pressed.get("ok") is True and pressed.get("performed"), "exact B chip click was not accepted"
    assert (pressed.get("screen") or {}).get("windowId") == win, "Guide window changed during B selection"

    def selected_input():
        tree = dump()
        field = find(tree, "chat_input")
        if field is None or field.get("enabled") != "true":
            return None
        if find(tree, "chat_target", wanted) is not None:
            return field
        # Device/Compose versions may expose the chosen state on the chip rather than the label.
        observed = peer_snapshot()
        return field if observed is not None and observed[0] == win and observed[1].get("selected") is True else None

    field = eventually(selected_input, "exact B click completed but Guide did not report B selected with enabled input")
    tap(field)
    adb("input", "text", "hello%sfrom%sowner")
    ui(lambda r: find(r, "chat_send"), "send button missing")
    tap(find(dump(), "chat_send"))
    adb("input", "keyevent", "111")  # ESC closes the soft keyboard so later screens get their full height back
    got = eventually(lambda: call(b, "ai_receive")["messages"], "the typed text never reached B's ai_recv queue")
    assert got[0]["text"] == "hello from owner" and got[0]["from"] == "appbot-owner" and got[0]["trust"] == "data", got
    assert not call(c, "ai_receive")["messages"] and not call(a, "ai_receive")["messages"]
    assert call(b, "ai_ack", messageId=got[0]["messageId"])["state"] == "delivered"
    me = call(b, "ai_list")["app"]["recipientId"]
    assert me == "appbot-owner"
    assert call(b, "ai_send", route="local", recipientId=me, text="reply-from-B", requestId=uuid.uuid4().hex)["state"] == "delivered"
    ui(lambda r: any("reply-from-B" in (n.get("text") or "") for n in r.iter("node")) or None, "the reply never showed in the chat feed")
    print("PASS: chat bar selects a connected AI, sends through the ai_send mailbox, and the reply appears under it")
