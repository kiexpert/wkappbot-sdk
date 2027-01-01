#!/usr/bin/env python3
"""browser_screenshot after a scroll must be the page as it is NOW, over and over: never blank, never an old picture.

  browser-shot-scroll-proof.py      run with URL and TOKEN set, on the booted emulator, from the MCP check
  browser-shot-scroll-proof.py      without them: check the PNG reader itself; needs no device

One tall synthetic page (a 2500 px band over a 4500 px band) is scrolled between its two bands 24 times, and every
request paints both bands new colours first. Each picture must carry the colour of the state that was asked for, and
must be the frame the page's private display drew (`source` = frame): a blank frame of the page background, a
picture of the state before, or a software-draw fallback fails its row. The browser stays behind the home screen
the whole time, so every request takes the private-display path.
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

ROUNDS = 24
TALL = ("<title>wk-shot-scroll</title><body style='margin:0'>"
        "<div style='height:2500px;background:rgb(12,200,90)'></div>"
        "<div style='height:4500px;background:rgb(200,30,90)'></div></body>")


def colours(round_no):
    """Two colours for one round, far apart, and both away from the round before (an old picture cannot pass)."""
    top = (40 + (round_no * 7) % 120, 150 + (round_no * 11) % 90, 40 + (round_no * 13) % 90)
    low = (150 + (round_no * 5) % 90, 30 + (round_no * 3) % 70, 170 + (round_no * 17) % 70)
    return top, low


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


def judge(png, colour):
    """None when the picture shows [colour] all over, else what it shows instead."""
    width, height, pixel = pixels(png)
    seen = [pixel(width * i // 8, height * j // 8) for i in range(1, 8) for j in range(1, 8)]
    right = sum(all(abs(a - b) <= 6 for a, b in zip(p, colour)) for p in seen)
    return None if right >= 45 else "%dx%d, %d of %d points have rgb%s, first point %s" % (
        width, height, right, len(seen), colour, seen[0])


def tool(name, arguments):
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}}
    request = urllib.request.Request(os.environ["URL"], data=json.dumps(body).encode(), headers={
        "Authorization": "Bearer " + os.environ["TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=120) as reply:
        result = json.load(reply)["result"]
    return result.get("isError", False), result["content"][0]["text"]


def adb(*args):
    return subprocess.run(["adb", "shell", *args], check=True, capture_output=True, text=True, timeout=60).stdout


def focused():
    """The activity on top. `dumpsys window` can hold a second, stale focus line, so the activity stack is asked."""
    return next((line.strip() for line in adb("dumpsys", "activity", "activities").splitlines()
                 if "topResumedActivity=" in line), "")


def cover():
    """Put the home screen in front and wait until it really is: the browser is then not on screen."""
    for tick in range(60):
        if tick % 5 == 0:
            adb("input", "keyevent", "HOME")
        if "launcher" in focused().lower():
            time.sleep(3)
            return
        time.sleep(1)
    raise SystemExit("FAIL: the home screen never came to the front: " + focused())


def restore():
    """The suite's next steps expect the AppBot app in front, as it was before the first round."""
    adb("am", "start", "-n", "kr.kivilab.appbot.debug/kr.kivilab.appbot.MainActivity")
    for _ in range(30):
        if "kr.kivilab.appbot.debug" in focused():
            return
        time.sleep(1)
    raise SystemExit("FAIL: AppBot did not come back to the front: " + focused())


def paint_and_scroll(top, low, y):
    return ("(function(){var d=document.querySelectorAll('div');"
            "d[0].style.background='rgb(%d,%d,%d)';d[1].style.background='rgb(%d,%d,%d)';"
            "window.scrollTo(0,%d);return window.scrollY;})()" % (top + low + (y,)))


def row(round_no, down, top, low):
    """One request: new colours for both bands and the scroll asked for, then the picture must be that state."""
    want, y = (low if down else top), (3000 if down else 0)
    refused, text = tool("browser_eval", {"js": paint_and_scroll(top, low, y)})
    if refused:
        return "round %d: scroll refused: %s" % (round_no, text[:120])
    time.sleep(0.8)
    refused, text = tool("browser_screenshot", {})
    if refused:  # a refusal is plain words, not JSON
        return "round %d: refused: %s" % (round_no, text[:200])
    try:
        answer = json.JSONDecoder().raw_decode(text[text.index("{"):])[0]
    except ValueError:
        return "round %d: the answer is not JSON: %s" % (round_no, text[:200])
    if not answer.get("ok", True):
        return "round %d: refused: %s" % (round_no, text[:200])
    wrong = judge(base64.b64decode(answer["result"]), want)
    source = answer.get("source")
    if wrong:
        return "round %d (%s, y=%d, source=%s): %s" % (
            round_no, "down" if down else "top", y, source, wrong)
    if source != "frame":
        return "round %d (%s, y=%d): the picture is source=%s, not the frame the display drew" % (
            round_no, "down" if down else "top", y, source)
    return None


def proof():
    cover()
    refused, text = tool("browser_open", {"url": "data:text/html," + TALL})
    assert not refused and "wk-shot-scroll" in text, text
    time.sleep(2)
    tool("browser_screenshot", {})  # warm-up: the first picture right after a load may still be refused; no row uses it
    failed = []
    for round_no in range(ROUNDS):
        top, low = colours(round_no)
        down = round_no % 2 == 1
        failure = row(round_no, down, top, low)
        print("FAIL: " + failure if failure else
              "PASS: round %d: the %s band, colour rgb%s" % (round_no, "lower" if down else "top", low if down else top),
              flush=True)
        if failure:
            failed.append(failure)
    restore()
    if failed:
        raise SystemExit("FAIL: %d of %d rounds: %s" % (len(failed), ROUNDS, "; ".join(failed[:6])))


def self_test():
    def png(colour):
        rows = b"".join(b"\x00" + bytes(colour) * 16 for _ in range(16))

        def chunk(kind, body):
            return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))

        return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 16, 16, 8, 6, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))

    assert judge(png((12, 200, 90) + (255,)), (12, 200, 90)) is None
    assert "0 of 49" in judge(png((0, 0, 0, 0)), (12, 200, 90))
    assert "0 of 49" in judge(png((255, 255, 255, 255)), (12, 200, 90))
    for round_no in range(ROUNDS):
        top, low = colours(round_no)
        assert judge(png(top + (255,)), top) is None and judge(png(top + (255,)), low) is not None, round_no
        assert judge(png(low + (255,)), low) is None and judge(png(low + (255,)), top) is not None, round_no
        if round_no:
            before_top, before_low = colours(round_no - 1)
            assert judge(png(before_top + (255,)), top) is not None, round_no
            assert judge(png(before_low + (255,)), low) is not None, round_no
    print("PASS: a blank frame, the other band and the round before are all told apart from the colour asked for")


if __name__ == "__main__":
    proof() if os.environ.get("URL") and os.environ.get("TOKEN") else self_test()
