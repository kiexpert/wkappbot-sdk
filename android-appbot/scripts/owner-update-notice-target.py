"""Locate ordinary SystemUI notification child, never use summary text as install action."""
import re
import sys
import unittest
import xml.etree.ElementTree as ET

TITLE = "WKAppBot 업데이트하시겠습니까?"
BODY = "눌러서 Android 설치 확인을 여세요. 자동으로 설치되지 않습니다."
SYSTEM_UI = "com.android.systemui"
# AOSP android-14.0.0_r1 packages/SystemUI/res/layout/status_bar_notification_row.xml
ROW = SYSTEM_UI + ":id/expandableNotificationRow"


def center(node):
    values = [int(v) for v in re.findall(r"-?\d+", node.get("bounds", ""))]
    if len(values) != 4:
        return None
    l, t, r, b = values
    if r <= l or b <= t:
        return None
    return f"{(l+r)//2} {(t+b)//2}"


def target(root):
    parents = {child: parent for parent in root.iter() for child in parent}
    title = [n for n in root.iter("node")
             if n.get("package") == SYSTEM_UI and n.get("text") == TITLE]
    if len(title) != 1:
        return ""
    def nearest_row(node):
        while node is not None and node.get("package") == SYSTEM_UI:
            if node.get("resource-id") == ROW:
                return node
            node = parents.get(node)
        return None

    row = nearest_row(title[0])
    if row is None:
        return ""
    # Never cross into a sibling or nested notification row when matching content.
    owned = [n for n in row.iter("node") if nearest_row(n) is row]
    body = [n for n in owned if n.get("text") == BODY
            and n.get("resource-id") == "android:id/text"]
    if (title[0].get("resource-id") == "android:id/title"
            and len(body) == 1 and row.get("clickable") == "true"):
        point = center(title[0])
        return f"tap {point}" if point else ""
    expand = [n for n in owned if n.get("clickable") == "true"
              and n.get("resource-id") in ("android:id/expand_button",
                  SYSTEM_UI + ":id/expand_button", SYSTEM_UI + ":id/expandButton")
              and "expand" in n.get("content-desc", "").lower()]
    if len(expand) == 1 and not body:
        point = center(expand[0])
        return f"expand {point}" if point else ""
    return ""


class TestTarget(unittest.TestCase):
    def node(self, body, title_id="android:id/title", extra=""):
        return ET.fromstring(f'<hierarchy><node package="{SYSTEM_UI}" resource-id="{ROW}" clickable="true">'
            f'<node package="{SYSTEM_UI}" text="{TITLE}" resource-id="{title_id}" bounds="[0,0][20,20]"/>'
            f'{body}{extra}</node></hierarchy>')

    def test_child_and_summary(self):
        body = f'<node package="{SYSTEM_UI}" text="{BODY}" resource-id="android:id/text"/>'
        self.assertEqual(target(self.node(body)), "tap 10 10")
        self.assertEqual(target(self.node(body, "com.android.systemui:id/summary_text")), "")
        self.assertEqual(target(self.node("")), "")

    def test_expand(self):
        button = f'<node package="{SYSTEM_UI}" clickable="true" resource-id="com.android.systemui:id/expand_button" content-desc="Expand" bounds="[20,0][40,20]"/>'
        self.assertEqual(target(self.node("", "android:id/title", button)), "expand 30 10")
        self.assertEqual(target(self.node("", "android:id/title", button + button)), "")

    def test_sibling_and_nested_rows(self):
        title = f'<node package="{SYSTEM_UI}" text="{TITLE}" resource-id="android:id/title" bounds="[0,0][20,20]"/>'
        body = f'<node package="{SYSTEM_UI}" text="{BODY}" resource-id="android:id/text"/>'
        def row(content):
            return f'<node package="{SYSTEM_UI}" resource-id="{ROW}" clickable="true">{content}</node>'
        outer = f'<node package="{SYSTEM_UI}" clickable="true">'
        self.assertEqual(target(ET.fromstring(outer+row(title)+row(body)+"</node>")), "")
        self.assertEqual(target(ET.fromstring(row(title+row(body)))), "")
        self.assertEqual(target(ET.fromstring(outer+title+body+"</node>")), "")
        self.assertEqual(target(ET.fromstring(row(row(title+body)))), "tap 10 10")


if __name__ == "__main__":
    if len(sys.argv) == 1:
        unittest.main()
    elif len(sys.argv) == 2:
        try:
            print(target(ET.parse(sys.argv[1]).getroot()))
        except (OSError, ET.ParseError):
            print("")
    else:
        sys.exit(2)
