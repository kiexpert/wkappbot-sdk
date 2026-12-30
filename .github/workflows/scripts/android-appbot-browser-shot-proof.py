#!/usr/bin/env python3
"""browser_screenshot while another app (the home screen) is in front must return the real page picture, never a blank one.

  android-appbot-browser-shot-proof.py      run with URL and TOKEN set, on the booted emulator, from the MCP check
  android-appbot-browser-shot-proof.py      without them: check the PNG reader itself; needs no device

Each row's page is one known colour, so a blank picture cannot pass, and every new page has its own colour, so
an old picture cannot pass either.
"""
import base64
import json
import os
import struct
import subprocess
import sys
import time
import urllib.request
import zlib

COLOUR = (12, 200, 90)
# A real site paints from script: these pages have the colour only if their frames run.
PAGES = {
    "plain": "<body style='margin:0;background:rgb(%d,%d,%d)'></body>",
    "frame": "<body style='margin:0'><script>requestAnimationFrame(function(){requestAnimationFrame(function(){"
             "document.body.style.cssText='margin:0;height:100vh;background:rgb(%d,%d,%d)'})})</script></body>",
}


def pixels(png):
    """(width, height, pixel(x, y)) of an 8-bit RGB or RGBA PNG."""
    assert png[:8] == b"\x89PNG\r\n\x1a\n", "not a PNG"
    at, data = 8, b""
    while at < len(png):
        size, kind = struct.unpack(">I4s", png[at:at + 8])
        body = png[at + 8:at + 8 + size]
        at += 12 + size
        if kind == b"IHDR":
            width, height, depth, colour = struct.unpack(">IIBB", body[:10])
            assert depth == 8 and colour in (2, 6), (depth, colour)
            n = 3 if colour == 2 else 4
        elif kind == b"IDAT":
            data += body
    raw, rows, stride = zlib.decompress(data), [], width * n
    previous = bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        method, row = raw[start], bytearray(raw[start + 1:start + 1 + stride])
        for i in range(stride):
            a = row[i - n] if i >= n else 0
            b = previous[i]
            c = previous[i - n] if i >= n else 0
            if method == 1:
                row[i] = (row[i] + a) & 255
            elif method == 2:
                row[i] = (row[i] + b) & 255
            elif method == 3:
                row[i] = (row[i] + (a + b) // 2) & 255
            elif method == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                row[i] = (row[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append(row)
        previous = row
    return width, height, lambda x, y: tuple(rows[y][x * n:x * n + 3])


def judge(png, colour=COLOUR):
    """None when the picture shows the page's colour, else what it shows instead."""
    width, height, pixel = pixels(png)
    seen = [pixel(width * i // 8, height * j // 8) for i in range(1, 8) for j in range(1, 8)]
    right = sum(all(abs(a - b) <= 6 for a, b in zip(p, colour)) for p in seen)
    return None if right >= 45 else "%dx%d, %d of %d points have the page colour, first point %s" % (
        width, height, right, len(seen), seen[0])


def tool(name, arguments):
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}}
    request = urllib.request.Request(os.environ["URL"], data=json.dumps(body).encode(), headers={
        "Authorization": "Bearer " + os.environ["TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=90) as reply:
        result = json.load(reply)["result"]
    return result.get("isError", False), result["content"][0]["text"]


def adb(*args):
    return subprocess.run(["adb", "shell", *args], check=True, capture_output=True, text=True, timeout=60).stdout


def focused():
    """The activity on top. `dumpsys window` can hold a second, stale focus line, so the activity stack is asked."""
    return next((line.strip() for line in adb("dumpsys", "activity", "activities").splitlines()
                 if "topResumedActivity=" in line), "")


def covered():
    return "launcher" in focused().lower()


def cover():
    """Put another app, the home screen, in front and wait until it really is."""
    for tick in range(60):
        if tick % 5 == 0:
            adb("input", "keyevent", "HOME")
        if covered():
            time.sleep(3)
            return
        time.sleep(1)
    raise SystemExit("FAIL: the home screen never came to the front: " + focused())


def restore():
    """The suite's next steps expect the AppBot app in front, as it was before the first row."""
    adb("am", "start", "-n", "kr.kivilab.appbot.debug/kr.kivilab.appbot.MainActivity")
    for _ in range(30):
        if "kr.kivilab.appbot.debug" in focused():
            return
        time.sleep(1)
    raise SystemExit("FAIL: AppBot did not come back to the front: " + focused())


def shot(row, colour):
    failure = picture(row, colour)
    print(("FAIL: " + failure) if failure else
          "PASS: %s: the page's own colour, with the home screen still in front" % row, flush=True)
    return failure


def picture(row, colour):
    refused, text = tool("browser_screenshot", {})
    if refused:  # a refusal is plain words, not JSON
        return "%s: refused: %s" % (row, text[:200])
    answer = json.loads(text)
    if not answer.get("ok", True):
        return "%s: refused: %s" % (row, text[:200])
    wrong = judge(base64.b64decode(answer["result"]), colour)
    front = focused()
    if not covered():
        return "%s: the screenshot brought something else forward: %s" % (row, front)
    if wrong:
        return "%s: %s" % (row, wrong)
    return None


def open_page(kind, colour):
    page = "data:text/html,<title>wk-shot</title>" + PAGES[kind] % colour
    refused, text = tool("browser_open", {"url": page})
    assert not refused and "wk-shot" in text, text
    time.sleep(2)


def why():
    """For a browser that is not in front: every focus line, the activity stack, and what happened since it started."""
    for command, wanted in [(["dumpsys", "window"], ("mCurrentFocus", "mFocusedApp", "Display: mDisplayId")),
                            (["dumpsys", "activity", "activities"], ("Hist ", "ResumedActivity", "Display #"))]:
        print("\n".join(line[:300] for line in adb(*command).splitlines() if any(w in line for w in wanted))[:6000])
    lines = adb("logcat", "-d", "-v", "time").splitlines()
    start = max([i for i, line in enumerate(lines) if "START u0" in line and "BrowserActivity" in line] or [len(lines) - 400])
    words = ("kivilab", "AndroidRuntime", "ActivityTaskManager", "WindowManager", "InputDispatcher", "ANR ", "nexuslauncher")
    print("\n".join([line[:400] for line in lines[max(0, start - 30):] if any(w in line for w in words)][:200]))


def show():
    """The browser comes to the front, as for a login the owner does himself; the agent keeps control until a touch."""
    refused, text = tool("browser_need_human", {"reason": "shot proof", "touchToTakeover": True})
    assert not refused, text
    for _ in range(60):
        if "BrowserActivity" in focused():
            time.sleep(3)
            return
        time.sleep(1)
    why()
    raise SystemExit("FAIL: the browser never came to the front: %s; the tool had answered: %s" % (focused(), text[:300]))


def proof():
    failed = []
    cover()
    open_page("plain", COLOUR)
    failed.append(shot("a page nobody has seen", COLOUR))
    # As on a phone: AppBot has been behind another app for a while, past Android's grace for a fresh background start.
    time.sleep(15)
    show()
    cover()
    failed.append(shot("a page that was on screen, now covered", COLOUR))
    open_page("plain", (200, 30, 90))
    failed.append(shot("a new page opened while the browser is covered", (200, 30, 90)))
    open_page("frame", (30, 60, 210))
    failed.append(shot("a script-painted page opened while covered", (30, 60, 210)))
    show()
    adb("input", "keyevent", "BACK")  # put away: the page was in a window once and is in none now
    time.sleep(2)
    cover()
    open_page("frame", (220, 140, 20))
    failed.append(shot("a script-painted page after the browser was put away", (220, 140, 20)))
    restore()
    failed = [f for f in failed if f]
    if failed:
        raise SystemExit("FAIL: " + "; ".join(failed))


def self_test():
    def png(colour):
        rows = b"".join(b"\x00" + bytes(colour) * 16 for _ in range(16))

        def chunk(kind, body):
            return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))

        return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 16, 16, 8, 6, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))

    assert judge(png(COLOUR + (255,))) is None
    assert "0 of 49" in judge(png((0, 0, 0, 0)))
    assert "0 of 49" in judge(png((255, 255, 255, 255)))
    print("PASS: a blank or wrong picture is told apart from the page")


if __name__ == "__main__":
    proof() if os.environ.get("URL") and os.environ.get("TOKEN") else self_test()
