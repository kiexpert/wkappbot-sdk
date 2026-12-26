"""Contract tests for independent Guide QA and Android release trigger separation.

Only the literal, '*' and '**' path forms used in these exact workflows are
modeled. An unfamiliar filter format fails closed rather than silently ignored.
GitHub still evaluates the actual event; these are local classification tests.
"""
from pathlib import Path
import re
import unittest

REPO = Path(__file__).resolve().parents[3]
WF = REPO / ".github/workflows"
QA = "android-appbot/scripts/dictation-real-guide-e2e/"
EXCLUSION = "!" + QA + "**"
BUILD = ".github/workflows/android-appbot-build.yml"
ACTUAL_QA = ".github/workflows/android-real-guide-mic-e2e.yml"
SOURCE_CHECK = ".github/workflows/android-real-guide-source-check.yml"


def event_block(source, name):
    top = source.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
    match = re.search(r"^  " + re.escape(name) + r":\n(.*?)(?=^  [a-z_]+:|\Z)", top, re.M | re.S)
    if match is None:
        raise ValueError("missing event: " + name)
    return match.group(1)


def event_paths(source, name):
    block = event_block(source, name)
    lines = block.splitlines()
    index = lines.index("    paths:")
    result = []
    for line in lines[index + 1:]:
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        match = re.fullmatch(r"""      - (["'])([^"']+)\1""", line)
        if match is None:
            raise ValueError("unsupported path syntax: " + line)
        result.append(match.group(2))
    if not result:
        raise ValueError("empty paths")
    return result


def selected(patterns, path):
    include = False
    for pattern in patterns:
        literal = pattern.removeprefix("!")
        if not re.fullmatch(r"[A-Za-z0-9_.*/-]+", literal):
            raise ValueError("unsupported path glob: " + literal)
        regex = "".join(".*" if token == "**" else "[^/]*" if token == "*" else re.escape(token)
                        for token in re.findall(r"\*\*|\*|[^*]+", literal))
        if re.fullmatch(regex, path):
            include = not pattern.startswith("!")
    return include


def any_path(patterns, paths):
    return any(selected(patterns, path) for path in paths)


class ReleasePathContract(unittest.TestCase):
    def setUp(self):
        self.build = (REPO / BUILD).read_text()
        self.pr = event_paths(self.build, "pull_request")
        self.push = event_paths(self.build, "push")
        self.actual = (REPO / ACTUAL_QA).read_text()
        self.source = (REPO / SOURCE_CHECK).read_text()

    def test_main_exclusion_only_pr_manual_and_publish_gates_preserved(self):
        self.assertNotIn(EXCLUSION, self.pr)
        self.assertEqual(self.push.count(EXCLUSION), 1)
        self.assertEqual([p for p in self.push if p != EXCLUSION], self.pr)
        self.assertGreater(self.push.index(EXCLUSION), self.push.index("android-appbot/**"))
        self.assertEqual(event_block(self.build, "workflow_dispatch").strip(), "")
        self.assertIn("branches: [main]", event_block(self.build, "push"))
        # Source check has no actual injection or signing dispatch; actual Guide's
        # exact-candidate workflow_call + workflow_dispatch inputs stay unchanged.
        self.assertIn("artifact_id:", event_block(self.actual, "workflow_dispatch"))
        self.assertIn("artifact_id:", event_block(self.actual, "workflow_call"))

    def test_mixed_changes_still_trigger_product(self):
        qa = QA + "renderer_profile.py"
        paths = [
            (["android-appbot/app/src/main/java/Test.kt"], (True, True)),
            ([qa], (True, False)),
            ([qa, ACTUAL_QA], (True, False)),
            ([qa, "skills/foo.skill.json"], (True, False)),
            ([qa, "android-appbot/cloudflare-gateway/index.js"], (True, False)),
            (["android-appbot/cloudflare-gateway/index.js"], (False, False)),
            ([ACTUAL_QA], (False, False)),
            ([SOURCE_CHECK], (False, False)),
            ([qa, "android-appbot/app/src/main/assets/token.bin"], (True, True)),
            ([qa, "android-appbot/app/build.gradle.kts"], (True, True)),
            ([qa, "android-appbot/scripts/dictation-native/build-direct-arm64.sh"], (True, True)),
            ([qa, "android-git-proof/dictation-android-proof/Test.kt"], (True, True)),
            ([qa, BUILD], (True, True)),  # one-time build workflow edit itself triggers release
            ([qa, ".github/workflows/scripts/android-appbot-wksh-build.sh"], (True, True)),
            ([qa, ".github/workflows/scripts/android-dictation-local-git-proof.sh"], (True, True)),
            ([qa, ".github/scripts/clone-core.sh"], (True, True)),
        ]
        for changed, expected in paths:
            with self.subTest(paths=changed):
                self.assertEqual((any_path(self.pr, changed), any_path(self.push, changed)), expected)
                # Changed-file order must not affect the event decision.
                self.assertEqual(any_path(self.push, reversed(changed)), expected[1])

    def test_main_source_check_exact_narrow_trigger_and_identical_tests(self):
        self.assertIn("branches: [main]", event_block(self.source, "push"))
        paths = event_paths(self.source, "push")
        self.assertEqual(paths, [QA + "**", ACTUAL_QA, SOURCE_CHECK])
        self.assertTrue(any_path(paths, [QA + "test_release_paths.py"]))
        self.assertTrue(any_path(paths, [ACTUAL_QA]))
        self.assertTrue(any_path(paths, [SOURCE_CHECK]))
        self.assertFalse(any_path(paths, ["android-appbot/app/src/main/java/Test.kt"]))
        commands = (
            'python -m unittest discover -s android-appbot/scripts/dictation-real-guide-e2e -p "test_*.py"',
            "bash -n android-appbot/scripts/dictation-real-guide-e2e/run_e2e.sh",
        )
        for command in commands:
            self.assertEqual(self.source.count(command), 1)
            self.assertIn(command, self.actual)
        self.assertIn("if: github.repository == 'kiexpert/wkappbot-sdk'", self.source)
        self.assertIn("contents: read", self.source)
        for forbidden in ("workflow_dispatch:", "workflow_call:", "${{ secrets.", "upload-artifact", "download-artifact",
                          "contents: write", "actions: write", "android-emulator-runner", "inject_public_mic"):
            self.assertNotIn(forbidden, self.source)


if __name__ == "__main__":
    unittest.main()
