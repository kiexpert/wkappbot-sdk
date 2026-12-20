"""Prove APK update diagnostics fail closed and do not disclose response data."""

import json
from pathlib import Path
import subprocess
import sys
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "android-appbot-update-result.py"


def run(raw):
    return subprocess.run([sys.executable, str(SCRIPT)], input=raw,
                          text=True, capture_output=True, check=False)


def reply(body, err=False):
    return json.dumps(dict(jsonrpc="2.0", id=9, result={
        "isError": err, "content": [{"type": "text", "text": body}],
    }))


class UpdateResponseTest(unittest.TestCase):
    def test_accepts_only_explicit_boolean_success(self):
        self.assertEqual(run(reply('{"accepted":true}')).returncode, 0)
        for value in ('{}', '{"accepted":false}', '{"accepted":1}', '{"accepted":"true"}'):
            with self.subTest(value=value):
                result = run(reply(value))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("did not accept", result.stderr)

    def test_discloses_only_known_refusal_codes(self):
        result = run(reply("REFUSED[skills-lock]: must not disclose fixture", True))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("(skills-lock)", result.stderr)
        self.assertNotIn("fixture", result.stderr)
        result = run(reply("REFUSED[private-fixture]: must not disclose fixture", True))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("tool returned an error", result.stderr)
        self.assertNotIn("fixture", result.stderr)

    def test_transport_envelope_and_content_are_distinct(self):
        for raw, diagnostic in [
            ("", "empty HTTP body"),
            ("invalid fixture", "invalid JSON-RPC response"),
            ('{"jsonrpc":"2.0","id":9,"error":{"message":"fixture"}}', "JSON-RPC error envelope"),
            (reply("unexpected fixture"), "non-JSON MCP status"),
        ]:
            with self.subTest(diagnostic=diagnostic):
                result = run(raw)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(diagnostic, result.stderr)
                self.assertNotIn("fixture", result.stderr)


if __name__ == "__main__":
    unittest.main()
