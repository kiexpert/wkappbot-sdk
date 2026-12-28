#!/usr/bin/env python3
"""Refusal checks for dictation-engine-ota-release.py. No signing key is created or read.

With no argument it runs the checks; needs only the standard library.
"""
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).with_name("dictation-engine-ota-release.py")


class ReleaseRefusals(unittest.TestCase):
    def build(self, enabled, *extra):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            policy = root / "policy.json"
            policy.write_text(json.dumps({"schema": "WK15ENGINE1", "localJoin": {"enabled": enabled}}))
            (root / "data").write_bytes(b"x")
            run = subprocess.run(
                [sys.executable, str(SCRIPT), "build", "--version", "1", "--bank", str(root / "data"),
                 "--index", str(root / "data"), "--policy", str(policy), "--out", str(root / "out"), *extra],
                capture_output=True, text=True)
            return run, (root / "out").exists()

    def test_no_arguments_prints_usage(self):
        run = subprocess.run([sys.executable, str(SCRIPT)], capture_output=True, text=True)
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertIn("Subcommands", run.stdout)

    def test_build_without_a_key_fails_and_writes_nothing(self):
        for extra in ((), ("--private-key", "")):
            run, wrote = self.build(True, *extra)
            self.assertNotEqual(0, run.returncode, extra)
            self.assertIn("--private-key", run.stderr)
            self.assertFalse(wrote)

    def test_local_join_enabled_must_be_a_real_boolean(self):
        # The key path does not exist: the policy is rejected before any key is opened.
        for enabled in (1, 0, 1.0, "true", None):
            run, wrote = self.build(enabled, "--private-key", "no-such-key.pem")
            self.assertNotEqual(0, run.returncode, repr(enabled))
            self.assertIn("localJoin.enabled must be a boolean", run.stderr, repr(enabled))
            self.assertFalse(wrote)


if __name__ == "__main__":
    unittest.main()
