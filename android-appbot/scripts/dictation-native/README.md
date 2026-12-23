# Offline dictation in the existing direct AppBot app

The package stays `kr.kivilab.appbot`. Capture controls, recent finalized
sentences, and the existing app notice are in AppBot's Home and records
screens. The existing IME shows the latest nine eligible sentences only;
an owner must explicitly confirm or correct an exact revision before it
becomes eligible. No auto-send, PCM files, or bundled speech model.

## Build and QA (no second APK package)

Build the pinned native engine with the project script and provide its
stage directory and digest to **the normal** `:app:assembleRelease`.
The native build needs Android NDK 30.0.16248370, CMake 3.31.6, Ninja
1.11.1 and GNU tooling. Local build without a signing key is QA only.
Use the existing AppBot signing key and monotonic version in the
approved direct release pipeline; never substitute a debug key.

```sh
# The script builds two libraries (baseline and armv8.2 dot-product) and prints both digests.
read -r sha dotprod <<< "$(bash scripts/dictation-native/build-direct-arm64.sh "$ANDROID_NDK_HOME" "$stage")"
gradle :app:assembleRelease :app:processPlayMainManifest \
  "-PwkOfflineDictationJniDir=$stage" "-PwkOfflineDictationJniSha256=$sha" \
  "-PwkOfflineDictationDotprodJniSha256=$dotprod"
bash scripts/dictation-native/check-direct-apk.sh app/build/outputs/apk/release/app-release-unsigned.apk \
  "$ANDROID_HOME/build-tools/34.0.0" "$sha,$dotprod"
```

Add `--signed` to the audit for a signed release. The direct feature
adds the microphone permissions and engine only to `release` when
its exact stage is supplied. Standard debug fixtures and Play keep
capture disabled. The Android ABI gate limits capture to devices
supporting the supplied ARM64 library. The browser, portal, app updater,
and existing package stay unchanged.

Before publication, use the official signing pipeline and verify on
Fold5 that the approved upgrade keeps old AppBot data, owner-selected
capture survives a switch to Notes, old IME buttons can't insert into
a different input field, and the visible microphone Stop works.
In the direct AppBot package, select **자동 받아쓰기 켜기** once and grant
Android’s microphone permission. AppBot then downloads the two data-only
models (multilingual Whisper small Q5_1 and Silero VAD v6.2.0, around 191 MB)
from the immutable upstream revisions, with no model picker or manual import, validates
their exact length and SHA-256, and stages them in app-private storage.
No audio or transcripts are sent during this download. Future openings
start automatically only for that opted-in user, subject to ordinary
Android foreground and microphone rules. Stop clears the opt-in and
cancels setup as well as active capture; a restart or update does not
override Stop. Keep the OS permission, microphone indicator and existing
visible Stop. Weights are not bundled.

Sources: [Whisper weights (MIT)](https://huggingface.co/ggerganov/whisper.cpp/blob/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin)
and [Silero VAD v6.2.0 (MIT)](https://huggingface.co/ggml-org/whisper-vad/commit/9ffd54a1e1ee413ddf265af9913beaf518d1639b).

The existing signed release job enables this stage only when the owner-approved
repository setting `WK_ANDROID_OFFLINE_DICTATION` is true. Leave it off until
the integrated build passes device QA and review.

### Streaming VAD fresh-state proof (host JNI)

Build the same pinned whisper.cpp v1.9.6 and `bridge.cpp` as a host JNI
shared library (JDK headers, no Android mic), then compile `HostVadInitProof.java`
with the app's `WhisperPcmBridge.java` using JDK 21. Run:

```sh
java -cp CLASSES kr.kivilab.appbot.ui.HostVadInitProof HOST_JNI_LIBRARY PINNED_VAD_MODEL [PUBLIC_PCM16LE]
```

The optional fixture is bounded public mono 16 kHz PCM16LE; otherwise use a
deterministic synthetic signal. The test verifies the exact VAD model length and
hash, churns prior native contexts, and compares 24 fresh initializations with
explicit recurrent-state resets. Leading silence must never trigger. It uses no
device audio and makes no claim about physical handset latency or recognition.
The streaming no-reset API preserves LSTM state by design; reset once on
successful open, and continue to reset only at existing route discontinuities.
