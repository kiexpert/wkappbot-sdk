# Offline dictation integration canary (not a release)

This source was reconstructed against SDK PR #1071 55d8cf0 after the
previous temporary workspace disappeared. It is not the same Git tree as
the earlier local commits. Only the opt-in experimental variant wires
owner-started microphone capture and the reviewed transcript-to-keyboard
flow; ordinary AppBot remains unchanged. Do not publish it as an official release.

* Native build: whisper.cpp v1.9.6 commit
  `96ec4d9823e9d0211944172da35f9f29134af990`, release archive SHA-256
  `7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445`.
  CMake source: `app/src/main/cpp/dictation`; build target
  `wk_dictation_whisper`. Android NDK r30, platform 26, arm64-v8a,
  c++_static, without OpenMP/GPU. Host executable uses downloaded OpenJDK
  headers via `WK_HOST_JNI_HEADERS`.
* Experimental AppBot packaging: put exactly the verified library into
  `arm64-v8a/libwk_dictation_whisper.so` under a staging directory. Pass
  `-PwkDictationCanaryJniDir=...` and
  `-PwkDictationCanaryJniSha256=...` to `:app:assembleDictationCanary`. Package ID ends in
  `.dictationcanary`; no stable install is overwritten. No
  automatic or official release packaging; no model bundled.
* Real host proof: feed 16 kHz PCM from the public HiKE test row 233
  (input SHA-256 `7c6aed88c44f2f3363fac242876eab860a2225e8380b28b277c26ae08b953c05`)
  into `HostWorkerProofKt` with a private scratch model directory, no WAV.
  It uses official Whisper Tiny multilingual GGML and Silero 6.2 GGML,
  verified by exact content digest, 512 sample VAD windows and bounded
  18 second utterances. The normal-speed fixture produced one review-only
  Korean endpoint; the silence control produced none. No phrase accuracy is
  claimed. Decode output is never eligible for IME merely because it exists.
* Canary path: open AppBot's existing connection/status notice, open the
  records screen, select the two pinned files, allow standard microphone
  permission, then specifically press Start. Stop is in records even if
  text is hidden. No model download runs automatically. The standard
  microphone indicator and existing AppBot notice remain perceptible.
  Draft output is review-only; an owner must confirm the exact stored
  sentence or save an edit before it appears in Smart IME. No Send action.
* Release blockers: verify the exact built APK, real Fold5 permission loss,
  audio competition, no retained audio, and explicit Smart IME insertion,
  then obtain spokesperson review and use normal official signing.
