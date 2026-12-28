#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ $# == 0 ]]; then
    echo 'Usage: run.sh --unit KOTLIN_JARS JUNIT_JARS | --benchmark KOTLIN_JARS JUNIT_JARS ESPEAK_TGZ REPORT'
    exit 0
fi
mode=$1; shift
[[ "$mode" == --unit || "$mode" == --benchmark ]] || exit 2
[[ $# -ge 2 ]] || exit 2
kotlin="$(cd "$1" && pwd)"; junit="$(cd "$2" && pwd)"; shift 2
repo="$(git rev-parse --show-toplevel)"
source="$repo/android-appbot/app/src/main/java/kr/kivilab/appbot/ui/DeferredRecognitionQueue.kt"
expected=a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4
[[ "$(sha256sum "$source" | cut -d' ' -f1)" == "$expected" ]] || { echo 'Pinned rank15 source differs; refuse misattribution' >&2; exit 1; }
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
stdlib="$kotlin/kotlin-stdlib-2.0.20.jar"
cp="$stdlib:$junit/junit-4.13.2.jar:$junit/hamcrest-core-1.3.jar"
java -cp "$kotlin/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -Werror -classpath "$cp" \
    -d "$work/extract.jar" Rank15BandOnset.kt Rank15BandOnsetTest.kt FallingConsensus.kt FallingConsensusTest.kt Rank15BoundaryOnsetFlow.kt Rank15BoundaryOnsetFlowTest.kt Extract.kt "$source"
java -cp "$work/extract.jar:$cp" org.junit.runner.JUnitCore kr.kivilab.appbot.ui.Rank15BandOnsetTest kr.kivilab.appbot.ui.FallingConsensusTest kr.kivilab.appbot.ui.Rank15BoundaryOnsetFlowTest
python3 rerank.py
if [[ "$mode" == --benchmark ]]; then
    [[ $# == 2 ]] || exit 2
    tarfile="$1"; report="$2"
    [[ "$(sha256sum "$tarfile" | cut -d' ' -f1)" == 01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05 ]] || { echo 'Pinned eSpeak archive differs' >&2; exit 1; }
    tar xf "$tarfile" -C "$work"
    ONSET_KOTLIN_STDLIB="$stdlib" ONSET_EXTRACT_JAR="$work/extract.jar" \
        ONSET_ESPEAK_MODULE="$work/package/dist/espeak-ng.js" ONSET_REPORT="$report" python3 evaluate.py --run
fi
