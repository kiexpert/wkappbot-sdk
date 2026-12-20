"""Read the Advanced toggle state from an Android UIAutomator XML dump."""

import re
import sys
import xml.etree.ElementTree as ET

TOGGLE = "home_advanced_toggle"
EXPANDED_ONLY = {
    "home_a11y_switch", "home_mcp_switch", "home_eye_overlay_switch",
    "settings_ai_notifications_button", "settings_add_token_field",
    "settings_add_token_button", "settings_skip_ad_switch", "core_check_button",
    "device_bridge_card", "home_consent_review_button",
}


def vertical_bounds(node):
    coords = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]",
                          node.get("bounds", ""))
    return None if coords is None else (int(coords[2]), int(coords[4]))


def advanced_state(root):
    nodes = list(root.iter("node"))
    ids = {n.get("resource-id") for n in nodes}
    toggle = next((n for n in nodes if n.get("resource-id") == TOGGLE), None)
    if toggle is None:
        return "open_hidden" if EXPANDED_ONLY & ids else "none"

    labels = " ".join(n.get("text", "") for n in toggle.iter("node"))
    if "접기" in labels:
        state = "open_visible"
    elif "고급 설정" in labels:
        state = "closed"
    else:
        return "open_hidden" if EXPANDED_ONLY & ids else "none"

    # Only a toggle IN a scroll container can be occluded by the list's
    # header. A fixed toolbar action is a sibling, not a clipped list row.
    parent = {c: p for p in root.iter() for c in p}
    ancestor = parent.get(toggle)
    while ancestor is not None:
        if ancestor.get("scrollable") == "true":
            bounds, viewport = vertical_bounds(toggle), vertical_bounds(ancestor)
            if bounds and viewport and sum(bounds) // 2 < viewport[0] + 10:
                state = "open_clipped" if state == "open_visible" else "closed_clipped"
            break
        ancestor = parent.get(ancestor)
    return state


if __name__ == "__main__":
    try:
        print(advanced_state(ET.parse(sys.argv[1]).getroot()))
    except (IndexError, OSError, ET.ParseError):
        print("none")
