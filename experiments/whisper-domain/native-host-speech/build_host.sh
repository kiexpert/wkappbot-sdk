#!/usr/bin/env bash
# Rebuild only from already materialized pinned official source/dependencies; no device.
set -euo pipefail
cd "$(dirname "$0")"
[[ "$(git -C src rev-parse HEAD)" == faeed6a467eb1053ba832203d338df4c3afd59a4 ]]
[[ -z "$(git -C src status --porcelain)" ]]
echo '7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445  whisper.tar.gz' | sha256sum -c
for hash in ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb 2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987; do echo "$hash  models/$hash.model"; done | sha256sum -c
echo '99e64ebbe749e6df284f852f11b3c73f6ea97baf15120428f40f887fe0616e61  jni-headers/jni.h' | sha256sum -c
echo '88cb5c33e306900dd35a78d5a439087123b8e91b0986bb5acb42cc9bd2fcc42e  jni-headers/jni_md.h' | sha256sum -c
mkdir -p whisper-source classes
tar xzf whisper.tar.gz --strip-components=1 -C whisper-source
cmp whisper-source/LICENSE src/android-appbot/app/src/offlineDictation/assets/dictation-notices/whisper.cpp-LICENSE
cmake-env/bin/cmake -S src/android-appbot/app/src/main/cpp/dictation -B build -DCMAKE_BUILD_TYPE=Release -DWK_WHISPER_SOURCE="$(pwd)/whisper-source" -DWK_HOST_JNI_HEADERS="$(pwd)/jni-headers"
cmake-env/bin/cmake --build build --parallel 4 --target wk_dictation_whisper
src=src/android-appbot/app/src/main/java/kr/kivilab/appbot/ui
cache=/tmp/wk-r5-host-cache
api="$cache/android-all-14-robolectric-10818077.jar"; stdlib="$cache/kotlin-stdlib-2.0.20.jar"; junit="$cache/junit-4.13.2.jar:$cache/hamcrest-core-1.3.jar"
kotlin="$cache/kotlin-compiler-embeddable-2.0.20.jar:$stdlib"
for jar in kotlin-script-runtime-2.0.20 kotlin-reflect-1.6.10 trove4j-1.0.20200330 kotlinx-coroutines-core-jvm-1.6.4 annotations-13.0; do kotlin+=":$cache/$jar.jar"; done
java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 -Xlint:-options -cp "$api" -d classes "$src"/{DictationArchiveSql,PrivateDictationArchive,WhisperPcmBridge}.java
java -cp "$kotlin" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -Werror -jvm-target 17 -no-stdlib -no-reflect -d classes -classpath "$api:classes:$stdlib:$junit:$cache/kotlinx-coroutines-core-jvm-1.6.4.jar" "$src"/{AnonymousReviewRanking,LocalCaptionPreview,DictationLiveRows,DictationAcousticEvidence,DictationOrientationSample,DictationFeedOrder,OfflineDictationResults,PrivateOfflineDictationResults,DictationCaptureLifecycle,LocalPcmCapture,AsyncDictationPump,AndroidDictationPcmSource,StereoCaptureContract,DictationStereoTrial,DictationBacklogMonitor,DictationStatusTimeline,DictationForegroundGate,DictationRecordBuffer,OfflineDictationPipeline,BoundedOfflineUtterance,DictationNativeLibrary,OfflineWhisperSession,DeferredRecognitionQueue,DeferredReviewCanary,WhisperReviewStore,ExplicitWhisperWindow,WhisperSoundCode,OfflineSileroDetector,DictationCanaryModels,DictationModelDownload}.kt HostSpeechBenchmark.kt
