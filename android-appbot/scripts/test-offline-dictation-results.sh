#!/usr/bin/env bash
# Synthetic source proof. No device, microphone, network recognizer or deploy action.
# Populate WK_FRAMEWORK_CACHE with the pinned API34 Robolectric memo proof dependencies.
set -euo pipefail
cd "$(dirname "$0")/.."
# The repository's generic Windows self-test invokes changed scripts with no
# arguments and no Android cache. Run portable SQLite proof, clearly separate
# from the full Kotlin/API34 proof; an explicitly requested full test fails
# closed if the pinned cache is absent.
if [[ -z "${WK_FRAMEWORK_CACHE:-}" ]]; then
  if [[ "$#" -ne 0 ]]; then
    echo "WK_FRAMEWORK_CACHE is required for the full API34/JVM proof" >&2
    exit 2
  fi
  echo "SKIP full API34/JVM proof: set WK_FRAMEWORK_CACHE; running portable SQLite regression only"
  if command -v python3 >/dev/null 2>&1; then
    exec python3 scripts/test-dictation-archive-sqlite.py
  fi
  exec python scripts/test-dictation-archive-sqlite.py
fi
cache="$(cd "$WK_FRAMEWORK_CACHE" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
classes="$work/classes"
mkdir -p "$classes"
api="$cache/android-all-14-robolectric-10818077.jar"
stdlib="$cache/kotlin-stdlib-2.0.20.jar"
coroutines="$cache/kotlinx-coroutines-core-jvm-1.6.4.jar"
junit="$cache/junit-4.13.2.jar:$cache/hamcrest-core-1.3.jar"
src=app/src/main/java/kr/kivilab/appbot/ui
test=app/src/test/java/kr/kivilab/appbot/ui
kotlin="$cache/kotlin-compiler-embeddable-2.0.20.jar:$stdlib"
for jar in kotlin-script-runtime-2.0.20 kotlin-reflect-1.6.10 trove4j-1.0.20200330 kotlinx-coroutines-core-jvm-1.6.4 annotations-13.0; do kotlin+=":$cache/$jar.jar"; done
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:-options -cp "$api" -d "$classes" \
    "$src"/{DictationArchiveSql,PrivateDictationArchive,WhisperPcmBridge}.java
java -cp "$kotlin" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 17 -no-stdlib -no-reflect \
    -d "$classes" -classpath "$api:$classes:$stdlib:$coroutines:$junit" \
    "$src"/{DictationArchiveRefresh,AnonymousReviewRanking,LocalCaptionPreview,DictationLiveRows,LiveAcousticShorthand,CaptureIngressAcoustic,DictationAcousticEvidence,DictationOrientationSample,DictationFeedOrder,OfflineDictationResults,PrivateOfflineDictationResults,DictationCaptureLifecycle,LocalPcmCapture,AsyncDictationPump,WkHushCaptureTracker,WkHushRank15Capture,AndroidDictationPcmSource,StereoCaptureContract,DictationStereoTrial,DictationBacklogMonitor,DictationStatusTimeline,DictationForegroundGate,DictationRecordBuffer,OfflineDictationPipeline,BoundedOfflineUtterance,DictationNativeLibrary,OfflineWhisperSession,DeferredRecognitionQueue,DeferredReviewCanary,WhisperReviewStore,ExplicitWhisperWindow,WhisperSoundCode}.kt \
    "$test"/{DictationArchiveRefreshTest,AnonymousReviewRankingTest,LocalCaptionPreviewTest,DictationLiveRowsTest,CaptureIngressWeakInputTest,DictationAcousticEvidenceTest,DictationOrientationSampleTest,DictationLiveProgressTest,BoundedOfflineUtteranceTest,DictationFeedOrderTest,DictationStatusEventsTest,OfflineDictationResultsTest,DictationCaptureLifecycleTest,LocalPcmCaptureTest,StereoCaptureContractTest,OfflineDictationPipelineTest,AsyncDictationPipelineTest,DeferredRecognitionQueueTest,DeferredReviewCanaryTest,ExplicitWhisperWindowTest,WhisperSoundCodeTest,WhisperNoiseHintIntegrationTest,DefaultAcousticAnalysisTest}.kt
java -cp "$classes:$stdlib:$coroutines:$junit" org.junit.runner.JUnitCore \
    kr.kivilab.appbot.ui.DictationArchiveRefreshTest kr.kivilab.appbot.ui.AnonymousReviewRankingTest kr.kivilab.appbot.ui.DictationLiveRowsTest kr.kivilab.appbot.ui.CaptureIngressWeakInputTest kr.kivilab.appbot.ui.DictationAcousticEvidenceTest kr.kivilab.appbot.ui.DictationOrientationSampleTest kr.kivilab.appbot.ui.DictationLiveProgressTest kr.kivilab.appbot.ui.BoundedOfflineUtteranceTest kr.kivilab.appbot.ui.DictationFollowPolicyTest kr.kivilab.appbot.ui.DictationFeedOrderTest kr.kivilab.appbot.ui.DictationStatusEventsTest \
    kr.kivilab.appbot.ui.LocalCaptionPreviewTest kr.kivilab.appbot.ui.OfflineDictationResultsTest \
    kr.kivilab.appbot.ui.DictationCaptureLifecycleTest kr.kivilab.appbot.ui.LocalPcmCaptureTest kr.kivilab.appbot.ui.StereoCaptureContractTest \
    kr.kivilab.appbot.ui.OfflineDictationPipelineTest kr.kivilab.appbot.ui.AsyncDictationPipelineTest \
    kr.kivilab.appbot.ui.DeferredRecognitionQueueTest kr.kivilab.appbot.ui.DeferredReviewCanaryTest \
    kr.kivilab.appbot.ui.ExplicitWhisperWindowTest kr.kivilab.appbot.ui.WhisperSoundCodeTest kr.kivilab.appbot.ui.WhisperNoiseHintIntegrationTest kr.kivilab.appbot.ui.DefaultAcousticAnalysisTest
PYTHONDONTWRITEBYTECODE=1 python3 scripts/test-dictation-archive-sqlite.py
framework="$api:$classes:$stdlib"
for jar in "$cache"/*.jar; do
  case "${jar##*/}" in
    android-all-*|kotlin-*|trove4j*|annotations-13.0*) ;;
    *) framework+=":$jar" ;;
  esac
done
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:-options -cp "$framework" -d "$classes" \
    scripts/dictation-offline-framework/OfflineResultSqliteFrameworkTest.java
java -Drobolectric.dependency.dir="$cache" -Drobolectric.offline=true -cp "$framework" \
    org.junit.runner.JUnitCore kr.kivilab.appbot.ui.OfflineResultSqliteFrameworkTest
