"""Host-only UIAutomator regression; run this file with Python 3."""

import runpy
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

PARSER = Path(__file__).resolve().parents[1] / "android-appbot-advanced-state.py"
advanced_state = runpy.run_path(str(PARSER))["advanced_state"]


def toolbar_dump(label):
    # Sanitized from run 50636524327: the list is a sibling, and the
    # tagged/clickable node's own text is empty; its child holds the label.
    return f"""<hierarchy rotation="0">
      <node class="androidx.compose.ui.platform.ComposeView">
        <node class="android.view.View">
          <node scrollable="true" bounds="[0,422][1080,2091]">
            <node resource-id="home_dictation_card" bounds="[42,422][1038,805]" />
          </node>
          <node scrollable="false" bounds="[0,254][1080,422]">
            <node resource-id="home_advanced_toggle" text="" clickable="true"
                  bounds="[861,276][1069,402]">
              <node class="android.widget.TextView" text="{label}" />
              <node class="android.widget.Button" text="" />
            </node>
          </node>
        </node>
      </node>
    </hierarchy>"""


def legacy_dump(label, bounds):
    return f"""<hierarchy><node scrollable="true" bounds="[0,422][1080,2091]">
      <node resource-id="home_advanced_toggle" text="{label}" bounds="{bounds}" />
    </node></hierarchy>"""


class AdvancedStateTest(unittest.TestCase):
    def test_toolbar_is_not_clipped_even_above_scroll_view(self):
        for label, expected in (
            ("고급 설정", "closed"),
            ("고급 설정 접기", "open_visible"),
        ):
            with self.subTest(label=label):
                self.assertEqual(advanced_state(ET.fromstring(toolbar_dump(label))), expected)

    def test_legacy_scroll_row_respects_its_own_viewport(self):
        cases = [
            ("고급 설정", "[42,460][1038,510]", "closed"),
            ("고급 설정 접기", "[42,460][1038,510]", "open_visible"),
            ("고급 설정", "[42,191][1038,243]", "closed_clipped"),
            ("고급 설정 접기", "[42,-53][1038,0]", "open_clipped"),
        ]
        for label, bounds, expected in cases:
            with self.subTest(label=label, bounds=bounds):
                self.assertEqual(advanced_state(ET.fromstring(legacy_dump(label, bounds))), expected)

    def test_missing_toggle_requires_expanded_only_evidence(self):
        for body, expected in (
            ('<node resource-id="home_dictation_card" />', "none"),
            ('<node resource-id="home_mcp_switch" />', "open_hidden"),
        ):
            with self.subTest(expected=expected):
                self.assertEqual(
                    advanced_state(ET.fromstring(f"<hierarchy>{body}</hierarchy>")), expected
                )

    def test_unrecognized_label_does_not_default_to_closed(self):
        self.assertEqual(advanced_state(ET.fromstring(toolbar_dump("다른 메뉴"))), "none")

    def test_cli_cannot_reuse_state_after_dump_is_corrupted_or_removed(self):
        def invoke(path):
            return subprocess.check_output([sys.executable, str(PARSER), str(path)], text=True).strip()

        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "ui.xml"
            path.write_text(toolbar_dump("고급 설정 접기"), encoding="utf-8")
            self.assertEqual(invoke(path), "open_visible")
            path.write_text("<hierarchy><node", encoding="utf-8")
            self.assertEqual(invoke(path), "none")
            path.unlink()
            self.assertEqual(invoke(path), "none")


if __name__ == "__main__":
    unittest.main()
