"""Host fixtures for the Settings UI receipt check (no device data)."""

import subprocess
import sys
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "android-appbot-notification-receipt.py"
PACKAGE = "kr.kivilab.appbot.debug"


def matches(label, *, tag="ai_notification_status", package=PACKAGE,
            bounds="[2,30][80,60]", screen=True, visible="true"):
    back = f'<node package="{PACKAGE}" resource-id="ai_notification_back"/>' if screen else ""
    fixture = (f'<hierarchy><node>{back}<node package="{package}" resource-id="{tag}" '
               f'text="{label}" bounds="{bounds}" visible-to-user="{visible}"/></node></hierarchy>')
    return subprocess.run([sys.executable, str(SCRIPT), PACKAGE], input=fixture,
                          text=True, check=False).returncode == 0


class ReceiptTest(unittest.TestCase):
    def test_exact_legacy_label(self):
        self.assertTrue(matches("전달됐어요."))

    def test_exact_timeline_label(self):
        self.assertTrue(matches("알림 · 전달됐어요."))

    def test_stale_queued_and_inexact_labels(self):
        for label in ("알림 · 대기 중", "알림 · 전달됐어요. (다른 알림)", "전달되지 않았어요."):
            with self.subTest(label=label):
                self.assertFalse(matches(label))

    def test_untagged_lookalike_wrong_screen_or_package(self):
        self.assertFalse(matches("알림 · 전달됐어요.", tag=""))
        self.assertFalse(matches("알림 · 전달됐어요.", screen=False))
        self.assertFalse(matches("알림 · 전달됐어요.", package="another.app"))

    def test_unrendered_or_hidden_status(self):
        for bounds in ("", "[3,5][3,40]", "[5,5][40,5]", "[1,-5][40,-1]"):
            with self.subTest(bounds=bounds):
                self.assertFalse(matches("알림 · 전달됐어요.", bounds=bounds))
        self.assertFalse(matches("알림 · 전달됐어요.", visible="false"))

    def test_incomplete_dump_fails_closed(self):
        result = subprocess.run([sys.executable, str(SCRIPT), PACKAGE],
                                input="<hierarchy>", text=True, check=False)
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
