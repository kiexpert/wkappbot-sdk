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

### Decode time (token limit, final decode beside the frame reader)

Each decode is limited to 48 tokens plus 16 per started second of audio, so a
repeating decode on a short or unclear clip ends early. `dictation status`
reports `capture_queue.decode_passes` (final decodes, temperature passes, most
passes in one decode). Only the whisper call for a finished sentence runs on its
own thread; live words keep reading, sentences are archived in order, and at most
three wait. `decode_speed.py` with `DecodeSpeedProof.java` compares the real
bridge before and after on public fixtures (workflow
`android-dictation-decode-speed`); it says nothing about phone speed.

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

### Fixed VAD scratch allocation proof

`g++ -O3 -std=c++17 -Wall -Wextra -Werror android-appbot/scripts/dictation-native/HostVadScratchProof.cpp -o /tmp/wk-vad-scratch-proof && /tmp/wk-vad-scratch-proof` from repository root. Synthetic numeric inputs only, no JNI, model, capture or network.

The exact 512-sample JNI VAD probability path uses 3 KiB of fixed per-call
stack scratch instead of two heap vectors. Both buffers are zero-initialized
and wiped with volatile stores on every exit, including C++ unwinding; no
persistent or extra audio buffer is added. PCM conversion, native VAD state,
JNI signature and result remain unchanged. The host proof checks two old
vector allocator requests and strictly zero observed global allocations for
the fixed path, with positive interceptor controls before and after. Global
allocation counts for the old vector path are diagnostic only: the compiler
may elide replaceable allocations. Both destructor byte wipes and bit-exact
conversion on 64 x 512 values including extrema and silence remain required. Host timing includes only synthetic
buffer copy/conversion/read/wipe, not JNI or inference. Example on this host:
un-instrumented old/fixed p50 711.0/658.7 ns, p95 921.9/895.9 ns;
allocation-count proof build p50 654.9/618.2 ns, p95 919.2/936.1 ns.
The tiny latency effect is mixed and not a claimed phone speed increase;
the deterministic benefit is removing two vector allocator requests per VAD update;
observed global allocation counts are compiler-dependent.
Actual native Android compilation and Fold5 inference/thermal measurement
remain separate.
