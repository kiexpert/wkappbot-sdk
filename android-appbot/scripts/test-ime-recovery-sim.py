#!/usr/bin/env python3
"""Compile exact IME control methods against a fake UI, archive worker and Android editor."""
from pathlib import Path
import argparse
import os
import subprocess
import tempfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--source", type=Path, help="alternate AppBotImeService.kt for before/after replay")
args = parser.parse_args()
if not os.environ.get("WK_KOTLIN_CACHE"):
    if args.source is not None:
        parser.error("WK_KOTLIN_CACHE is required for the explicit source replay")
    parser.print_help()
    print("SKIP IME replay: set WK_KOTLIN_CACHE to the pinned Kotlin compiler jars; no replay executed.")
    raise SystemExit(0)
here = Path(__file__).resolve().parent
source = args.source or here.parent / "app/src/main/java/kr/kivilab/appbot/AppBotImeService.kt"
code = source.read_text(encoding="utf-8")
start = code.index("    private fun resetStrip()")
end = code.rindex("}")
methods = code[start:end]
left = methods.index("    private fun latestCaptions()")
right = methods.index("    private fun insertCaption(", left)
methods = methods[:left] + methods[right:]
fixture = (here / "dictation-ime-sim/Replay.kt").read_text(encoding="utf-8")
assert fixture.count("/* APPBOT_PRODUCTION_METHODS */") == 1
cache = Path(os.environ["WK_KOTLIN_CACHE"]).resolve()
jars = tuple(sorted(cache.glob("*.jar")))
compiler = os.pathsep.join(map(str, jars))
stdlib = next(cache.glob("kotlin-stdlib-*.jar"))
with tempfile.TemporaryDirectory() as temp:
    output = Path(temp)
    replay = output / "Replay.kt"
    replay.write_text(fixture.replace("/* APPBOT_PRODUCTION_METHODS */", methods), encoding="utf-8")
    policy = here.parent / "app/src/main/java/kr/kivilab/appbot/ui/WhisperImeReviewHint.kt"
    commit = here.parent / "app/src/main/java/kr/kivilab/appbot/ImeTextCommit.kt"
    fake_json = here / "dictation-ime-sim/FakeJson.kt"
    subprocess.run(["java", "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-Werror", "-no-stdlib", "-no-reflect", "-classpath", str(stdlib),
                    "-d", str(output), str(replay), str(policy), str(policy.with_name("VoiceHangulReview.kt")),
                    str(commit), str(fake_json)], check=True)
    subprocess.run(["java", "-cp", os.pathsep.join(map(str, (output, stdlib))), "ReplayKt"], check=True)
