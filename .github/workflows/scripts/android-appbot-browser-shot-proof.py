#!/usr/bin/env python3
"""browser_screenshot while another app is in front must return the real page picture, never a blank one.

  android-appbot-browser-shot-proof.py      run with URL and TOKEN set, on the booted emulator, from the MCP check
  android-appbot-browser-shot-proof.py      without them: check the PNG reader itself; needs no device

Two rows: a page the agent opened and nobody has seen, and a page that was on screen and then got covered.
The page is one known colour, so a blank picture cannot pass.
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


def judge(png):
    """None when the picture shows the page's colour, else what it shows instead."""
    width, height, pixel = pixels(png)
    seen = [pixel(width * i // 8, height * j // 8) for i in range(1, 8) for j in range(1, 8)]
    right = sum(all(abs(a - b) <= 6 for a, b in zip(p, COLOUR)) for p in seen)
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
    return next((line.strip() for line in adb("dumpsys", "window").splitlines() if "mCurrentFocus" in line), "")


def cover():
    """Put the system Settings in front and wait until it really is."""
    adb("am", "start", "-a", "android.settings.SETTINGS")
    for _ in range(60):
        if "com.android.settings" in focused():
            time.sleep(3)
            return
        time.sleep(1)
    raise SystemExit("FAIL: Settings never came to the front: " + focused())


def shot(row):
    refused, text = tool("browser_screenshot", {})
    answer = json.loads(text)
    if refused or not answer.get("ok", True):
        return "%s: refused: %s" % (row, text[:200])
    wrong = judge(base64.b64decode(answer["result"]))
    front = focused()
    if "com.android.settings" not in front:
        return "%s: the screenshot brought something else forward: %s" % (row, front)
    if wrong:
        return "%s: %s" % (row, wrong)
    print("PASS: %s: the page's own colour, with Settings still in front" % row)
    return None


def proof():
    page = "data:text/html,<title>wk-shot</title><body style='margin:0;background:rgb(%d,%d,%d)'></body>" % COLOUR
    refused, text = tool("browser_open", {"url": page})
    assert not refused and "wk-shot" in text, text
    cover()
    failed = [shot("a page nobody has seen, another app in front")]
    refused, text = tool("browser_need_human", {"reason": "shot proof", "touchToTakeover": True})
    assert not refused, text
    for _ in range(60):
        if "BrowserActivity" in focused():
            break
        time.sleep(1)
    else:
        raise SystemExit("FAIL: the browser never came to the front: " + focused())
    time.sleep(3)
    cover()
    failed.append(shot("a page that was on screen, another app in front now"))
    adb("am", "force-stop", "com.android.settings")
    time.sleep(2)
    if "BrowserActivity" in focused():  # the owner's screen is as it was: put the browser away again
        adb("input", "keyevent", "BACK")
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
