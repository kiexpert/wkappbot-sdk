"""Assert that the Settings notification screen renders the delivered receipt."""

import re
import sys
import xml.etree.ElementTree as ET

DELIVERED = {"전달됐어요.", "알림 · 전달됐어요."}


def has_delivered_receipt(root, package):
    nodes = [n for n in root.iter("node") if n.get("package") == package]
    if not any(n.get("resource-id") == "ai_notification_back" for n in nodes):
        return False
    for node in nodes:
        if node.get("resource-id") != "ai_notification_status":
            continue
        if node.get("text", "").strip() not in DELIVERED:
            continue
        if node.get("visible-to-user") == "false":
            continue
        coords = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",
                              node.get("bounds", ""))
        if coords:
            l, t, r, b = map(int, coords.groups())
            if l >= 0 and t >= 0 and r > l and b > t:
                return True
    return False


if __name__ == "__main__":
    try:
        ok = has_delivered_receipt(ET.parse(sys.stdin).getroot(), sys.argv[1])
    except (IndexError, OSError, ET.ParseError):
        ok = False
    sys.exit(0 if ok else 1)
