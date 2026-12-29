#!/usr/bin/env python3
"""Actual emulator metric analyzer proof, in the existing public FLEURS voice phase only.

No args: deterministic stdlib-only UI/status parser tests. Never connects to a phone on its own.
The caller supplies the existing real emulator microphone proof and current authorized MCP session.
No recognized text or raw XML is written by this helper.
"""
import json
import math
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

BADGE = "dictation_status_badge"
DETAILS = "dictation_status_badge_details"
QUEUE = "dictation_queue_graph"
RTF = "dictation_rtf_graph"
STRIP = "dictation_live_source_strip"
TIMELINE = "local_dictation_timeline"
SCREEN_W, SCREEN_H = 720, 1600


def shown_nodes(xml):
    result = {}
    for node in ET.fromstring(xml).iter("node"):
        tag = node.get("resource-id", "").split("/")[-1]
        if tag not in (BADGE, DETAILS, QUEUE, RTF, STRIP, TIMELINE):
            continue
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if not m:
            continue
        l, t, r, b = map(int, m.groups())
        if not (0 <= l < r <= SCREEN_W and 0 <= t < b <= SCREEN_H):
            continue
        if tag in result:
            raise ValueError("duplicate visible metric tag")
        result[tag] = {"text": node.get("text", ""), "description": node.get("content-desc", ""),
                       "clickable": node.get("clickable") == "true", "centre": ((l + r) // 2, (t + b) // 2),
                       "bounds": (l, t, r, b)}
    return result


def measured(status):
    if not status.get("dictation_active"):
        return None
    q = status.get("capture_queue") or {}
    l = (q.get("worker_timing") or {}).get("lexical_asr") or {}
    keys = {"count": l.get("count"), "audio_ms": l.get("total_audio_ms"),
            "wall_us": l.get("total_wall_us"), "peak_queue_ms": q.get("peak_queued_ms")}
    if any(type(v) is not int or v < 0 for v in keys.values()):
        return None
    if keys["count"] <= 0 or keys["audio_ms"] <= 0:
        return None
    return keys


def expanded(nodes, after):
    if not all(k in nodes for k in (BADGE, DETAILS, QUEUE, RTF)):
        return None
    badge, details = nodes[BADGE]["text"], nodes[DETAILS]["text"]
    if not re.search(r"화면 행 \d+ · 큐 \d+ms · 어절검토 RTF \d+\.\d{2}", badge):
        return None
    if "음향 트래커(WK-Hush): 미연결" not in details:
        return None
    if not re.search(r"드롭 프레임 \d+ · 드롭 샘플 \d+", details):
        return None
    count = re.search(r"어절검토 (\d+)회", details)
    queue = re.fullmatch(r"실측 큐 시간 그래프, 최고 (\d+)밀리초", nodes[QUEUE]["description"])
    rtf = re.fullmatch(r"실측 누적 어절검토 RTF 그래프, 최고 (\d+\.\d{2})", nodes[RTF]["description"])
    if not (count and queue and rtf):
        return None
    count, queue, rtf = int(count[1]), int(queue[1]), float(rtf[1])
    if not (0 < count <= after["count"] and 0 <= queue <= after["peak_queue_ms"] and math.isfinite(rtf) and rtf >= 0):
        return None
    return {"rendered_lexical_count": count, "rendered_history_max_queue_ms": queue,
            "rendered_history_max_cumulative_lexical_rtf": rtf}


class MetricsFailure(RuntimeError):
    """Fixed-sentence proof failure, safe to record."""


def swipe_view(poll, nodes, toward_top):
    # Scroll only the actual tagged live/records viewport, not arbitrary coordinates.
    view = nodes.get(STRIP) or nodes.get(TIMELINE)
    if view is None:
        return False
    l, t, r, b = view["bounds"]
    if b - t < 80:
        return False
    x = (l + r) // 2
    upper, lower = t + (b - t) // 4, b - (b - t) // 4
    start, end = (upper, lower) if toward_top else (lower, upper)
    poll.adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "300")
    return True


def prove(mcp, out, theme, poll, screen, picture, redacted):
    """Run only from the ordinary voice proof, after its original timing/continuity assertions.

    The poll's existing bounded UI waits are reused in spirit, with a single
    monotonic 30s deadline and no fixed sleep for a graph to materialize.
    Scroll only within the existing records viewport; tap the collapsed badge
    once when its real visible tag and clickable semantics are present.
    """
    if poll.adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise MetricsFailure("metric proof is emulator-only")
    before = measured(mcp.status())
    if before is None or not poll.in_front():
        raise MetricsFailure("no measured real lexical decode or foreground records screen")
    deadline = time.monotonic() + 30
    tapped = False
    collapsed = None
    detail = None
    scrolls = 0
    reason = "metric badge not visible"
    while time.monotonic() < deadline:
        try:
            ui = screen()
            nodes = shown_nodes(ui)
        except (ET.ParseError, ValueError, subprocess.CalledProcessError):
            continue
        badge = nodes.get(BADGE)
        if not tapped:
            if badge is not None and badge["clickable"] and "화면 행 " in badge["text"]:
                x, y = badge["centre"]
                collapsed = badge
                poll.adb("shell", "input", "tap", str(x), str(y))
                tapped = True
                reason = "metric graph did not show measured values after tap"
            else:
                # Saved speech rows may have scrolled the badge above the viewport.
                if scrolls < 4 and swipe_view(poll, nodes, toward_top=True):
                    scrolls += 1
            continue
        if DETAILS in nodes:
            detail = nodes[DETAILS]
        if detail is not None and QUEUE in nodes and RTF in nodes:
            # Bracket the screenshot with the same real active status and verify
            # the expanded graph still exists after the image is captured.
            png = picture()
            after = measured(mcp.status())
            confirmation = screen()
            if after is None or not poll.in_front():
                raise MetricsFailure("capture or records foreground closed while taking metric screenshot")
            # The badge/details may scroll out of the constrained live strip;
            # they were observed by this same proof. Graph tags themselves
            # must remain visible both before and after the screenshot.
            observed = {BADGE: collapsed, DETAILS: detail, **nodes}
            confirmed_nodes = {BADGE: collapsed, DETAILS: detail, **shown_nodes(confirmation)}
            metrics = expanded(observed, after)
            confirmed = expanded(confirmed_nodes, after)
            if metrics is not None and confirmed is not None and after["count"] >= before["count"]:
                if not png.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise MetricsFailure("invalid metric screenshot")
                (out / f"{theme}-metrics.png").write_bytes(png)
                (out / f"{theme}-metrics-ui.xml").write_text(redacted(confirmation), encoding="utf-8")
                (out / f"{theme}-metrics.json").write_text(json.dumps(
                    {"before": before, "after": after, "rendered": metrics,
                     "status": "PASS: measured graph visible before and after screenshot; no text persisted"},
                    indent=2), encoding="utf-8")
                return "metrics: active measured queue and RTF graphs visible (screenshot + counts)"
        else:
            # Expanded content may be larger than the fixed live viewport.
            # At most two sweeps each way, no repeat of the actual toggle.
            if scrolls < 4 and swipe_view(poll, nodes, toward_top=(detail is None or scrolls >= 2)):
                scrolls += 1
    raise MetricsFailure(reason)


def self_test():
    def node(tag, text="", desc="", bounds="[10,20][100,100]", clickable=False):
        return ET.tostring(ET.Element("node", {"resource-id": "pkg:id/" + tag, "text": text,
                                               "content-desc": desc, "bounds": bounds,
                                               "clickable": str(clickable).lower()}), encoding="unicode")

    def xml(*rows):
        return "<hierarchy>" + "".join(rows) + "</hierarchy>"

    status = {"dictation_active": True, "capture_queue": {"peak_queued_ms": 200,
              "worker_timing": {"lexical_asr": {"count": 3, "total_audio_ms": 1000, "total_wall_us": 12000}}}}
    sample = measured(status)
    b = node(BADGE, "화면 행 1 · 큐 0ms · 어절검토 RTF 0.01 ▴", clickable=True)
    d = node(DETAILS, "음향 트래커(WK-Hush): 미연결 · 무음 스트림 0\n드롭 프레임 0 · 드롭 샘플 0\n최대 큐 200ms · 어절검토 2회")
    q = node(QUEUE, desc="실측 큐 시간 그래프, 최고 100밀리초")
    r = node(RTF, desc="실측 누적 어절검토 RTF 그래프, 최고 0.01")
    good = shown_nodes(xml(b, d, q, r))
    checks = [
        ("positive actual status", sample is not None),
        ("inactive status rejected", measured({**status, "dictation_active": False}) is None),
        ("missing timing rejected", measured({"dictation_active": True}) is None),
        ("no fabricated zero-duration decode", measured({"dictation_active": True, "capture_queue": {"peak_queued_ms": 0, "worker_timing": {"lexical_asr": {"count": 0, "total_audio_ms": 0, "total_wall_us": 0}}}}) is None),
        ("both visible measured graphs", expanded(good, sample) == {"rendered_lexical_count": 2, "rendered_history_max_queue_ms": 100, "rendered_history_max_cumulative_lexical_rtf": 0.01}),
        ("one graph missing fails", expanded(shown_nodes(xml(b,d,q)),sample) is None),
        ("offscreen graph fails", expanded(shown_nodes(xml(b,d,q,node(RTF, desc="실측 누적 어절검토 RTF 그래프, 최고 0.01", bounds="[10,1600][100,1600]"))), sample) is None),
        ("unknown instead of numeric fails", expanded(shown_nodes(xml(b,d,q,node(RTF, desc="—"))), sample) is None),
        ("impossible queue peak fails", expanded(shown_nodes(xml(b,d,node(QUEUE, desc="실측 큐 시간 그래프, 최고 201밀리초"),r)), sample) is None),
        ("row, not acoustic tracker label", expanded(shown_nodes(xml(node(BADGE, "트랙 1 · 큐 0ms · 어절검토 RTF 0.01"),d,q,r)),sample) is None),
        ("no invented connected tracker", expanded(shown_nodes(xml(b,d.replace("미연결", "53"),q,r)),sample) is None),
        ("future lexical count fails", expanded(shown_nodes(xml(b,d.replace("2회", "4회"),q,r)),sample) is None),
    ]
    for name, ok in checks:
        print(("ok   " if ok else "FAIL ") + name)
    return 0 if all(ok for _, ok in checks) else 1


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    sys.exit("usage: metrics.py (offline parser self-test; real proof called by voices.py)")
