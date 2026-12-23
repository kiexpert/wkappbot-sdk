#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
repo="${1:?Pass exact SDK checkout path}"
jars="${2:?Pass Kotlin 2.0.20 compiler dependencies directory}"
repo="$(cd "$repo" && pwd)"
jars="$(cd "$jars" && pwd)"
expected=eecbbbabb544b64f18bae7d334e5356cefe0c183
git -C "$repo" cat-file -e "$expected^{commit}" || { echo "Fetch the pinned SDK commit; refusing to misattribute test" >&2; exit 1; }
src="$repo/android-appbot/app/src/main/java/kr/kivilab/appbot/ui"
files=(LocalPcmCapture DictationCaptureLifecycle OfflineDictationResults LocalCaptionPreview DeferredRecognitionQueue DictationRecordBuffer DictationBacklogMonitor DictationStatusTimeline DictationFeedOrder)
paths=()
for base in "${files[@]}"; do
    path="android-appbot/app/src/main/java/kr/kivilab/appbot/ui/$base.kt"
    [[ "$(git -C "$repo" hash-object "$repo/$path")" == "$(git -C "$repo" rev-parse "$expected:$path")" ]] || { echo "Changed SDK source: $base" >&2; exit 1; }
    paths+=("$src/$base.kt")
done
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
java -cp "$jars/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -Werror -jvm-target 17 -no-stdlib -no-reflect -classpath "$jars/kotlin-stdlib-2.0.20.jar" -d "$out/proof.jar" AsyncCaptureSeam.kt AsyncCaptureSeamTest.kt "${paths[@]}"
for _ in 1 2 3; do
    java -cp "$out/proof.jar:$jars/kotlin-stdlib-2.0.20.jar" kr.kivilab.appbot.ui.AsyncCaptureSeamTest
done
