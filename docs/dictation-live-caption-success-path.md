# Live dictation captions: reusable success path

This note separates an honest live display from a finalized transcript. The goal is a compact, continuously updated line while speaking, then a confirmed sentence when recognition finishes. Multiple lines are useful once a real provider supplies distinct, session-local streams; a speaker label is not inferred from the layout. This is not a new model activation.

## Historical endpoint-only product path (#1116)

[PR #1116](https://github.com/kiexpert/wkappbot-sdk/pull/1116), merged at SDK main `78cbc1eac0cd99d6e2f83aef62f074e7eb2476e1`, preserves the automatic offline capture and endpoint decoder. The recognizer consumes 20 ms frames, reports **actual retained speech-buffer duration** while collecting, then reports **decoding** during the one existing endpoint decode/probe. This is a progress indicator, not a text hypothesis or wall-clock timer. The current Whisper JNI path obtains complete text after the native call returns; do not label it token streaming.

`DictationLiveRows.Snapshot` is an immutable, UI-only provider seam. On the latest/history-home page, display genuine provisional rows if present, otherwise actual progress. Replace a row by its existing session-local stream key, preserve insertion order, keep rows independent and compact, and follow the newest text unless the user explicitly scrolls away. The current capture is one unclassified source. A real separated/streaming provider may later supply anonymous distinct streams without changing transcript storage. Capture consent, model setup, recent-nine confirmed projection and final edit behavior remain independent.

**Only a finalized recognition event may enter the existing evidence/review pipeline.** A provisional update is display-only: no archive row, no learning, clipboard, IME insertion or send. Final owner-selected IME insertion retains its current editor/connection and sensitive-field checks. Clear stale previews on session, route, endpoint, reset or stop; do not leave old text on a new source.

Reproduce the actual current path using [the live progress QA note](../android-appbot/DICTATION-LIVE-PROGRESS-QA.md) and the existing framework test script. Its host API34/Kotlin check reported 94/94 JVM tests and 20/20 SQLite regression tests. The dedicated tests cover speech/silence, one decode, quantized progress, short candidate discard, reset, callback exceptions and independent synthetic row replacement. Source/unit evidence is distinct from signed APK and physical Fold5 behavior.

## Current r1546 scope (2026-12-27)

The source at `39af0c138c15fdd79ab954791a0ca27d39cafc79` now includes cadence-/queue-gated Whisper fallback prefix previews and an optional downloaded streaming model when the native engine is loaded. Both feed the same actual VAD ordinal, same worker, and remain display-only; optional channel-balance lanes do not prove independent sources. See `OwnerOfflineDictation.kt:159–166`, `BoundedOfflineUtterance.kt:109–141`, `DictationStreamEngine.kt:21–42`, `LiveWordStream.kt:64–76`.

[Actual signed Guide run 52062448536](https://github.com/kiexpert/wkappbot-sdk/actions/runs/52062448536) used the default fallback; optional download button remained visible, no observed live lexical preview/lane words, both Korean final rows CER17/46, first VAD ordinal about4.53s from stream start, final latency66.016s/51.044s after stream end. Numeric telemetry blocked, no measured queue/stage root cause, no Fold5 result. Optional model files-ready is not native-loaded proof; test separately with actual words.

## Real provisional-text providers: measured experiments

The following results were obtained from public speech on a two-thread Linux host, not the phone. No user microphone recording was used or saved.

| Candidate | Observed success | Quality and cost boundary |
|---|---|---|
| Genuine online Korean Zipformer | Official model sample (3.53 s): first nonempty result after 0.8 s of **input audio**, six evolving updates, final 0/16 mixed-token edits. Independent Korean row216: first 1.1/1.2 s with 100/200 ms pushes, eleven changing prefixes. | Public four-clip set: 86/107 mixed-token edits (80.4% error); wider beam 89/107. RTF .139–.184, p95 host push 50–74 ms, process RSS about 233 MiB. Input-consumed latency does not include inference wall time. Demonstrates the genuine online API, not a default model choice. |
| Exact current multilingual Tiny, repeated available-prefix decode | At first tick 2 s, actual model output appeared before the endpoint of each of the five completed KO/mixed conditions; final independent full-utterance decode was **exactly equal to baseline** in all five. | First text 2.99–3.26 s including measured host inference; common-prefix agreement 4.06–5.89 s when available. Faster updates trade computation for earlier display, not correctness. |

Tiny details (1 s / 2 s requested cadence; wall inference RTF includes all executed partials and final):

| Public clip | Duration | First raw preview | First agreed preview | RTF | Final mixed-token edits |
|---|---:|---:|---:|---:|---:|
| Zeroth Korean row81 | 10.65 s | 3.06 / 2.99 s | 4.06 / 5.89 s | 1.03 / .71 | 9/36 both |
| Zeroth Korean row216 | 5.76 s | 3.14 / 3.08 s | 4.30 / 5.40 s | .96 / .68 | 3/28 both |
| HiKE row110 | 4.98 s | 3.26 s (1 s cadence) | not before endpoint | .98 | 8/20 |

The online canary is not an independent accuracy sample. Strict mixed tokens are Hangul characters, English words and digit runs, not an official PIER score. Agreement between two hypotheses is a useful visual cue but **does not mean correct text**: even unchanged text may disagree with the reference. Raw partials may be revised; the agreed region must still be provisional. Do not lock agreement into archive or final text.

A practical candidate scheduler is single-flight per bounded inference executor: decode only PCM already captured, replace an obsolete pending update with the latest available prefix, skip when overloaded, discard a preview completed after endpoint, and prioritize a separate full-utterance final decode. Do not invent words while waiting. At 1 s cadence, the measured host RTF approached/exceeded 1; 2 s cadence reduced work but often left little useful preview time in short speech. Endpoint wait increased as an in-flight preview finished. Neither setup establishes concurrent-stream or Fold5 real-time performance. Keep the verified current final pipeline until genuine previews demonstrate both quality and headroom.

## Sources and model boundaries

- [Sherpa Korean Zipformer model card](https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16), revision `ba6078bca4daf3f0dd37f79d0ab505af71df14a6`, model and runtime Apache-2.0; host sherpa-onnx 2.0.4. [Upstream transducer guide](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html) documents Korean support. Verify exact component hashes and training corpus rights before any packaging. Incremental accept/decode/get-result is the genuine source of provisional text.
- [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and multilingual Tiny weights (MIT; [pinned converted file](https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-tiny.bin)), SHA256 `be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21`. Host pywhispercpp 1.5.1, Korean/no-context. Repeated-prefix replay is not incremental Whisper network state.
- Public comparison material: [Zeroth Korean](https://huggingface.co/datasets/Bingsu/zeroth-korean) test rows81/216 (CC BY 4.0, Lucas Jo/Wonkyum Lee) and [HiKE](https://huggingface.co/datasets/thetaone-ai/HiKE) rows110/116 (Apache-2.0, natural code-switching, Paik et al.). Only completed measured conditions are listed above; no claim of general Korean/English or whisper accuracy. No samples, weights, transcripts or identity vectors are distributed here.

## Separate source work and promotion checklist

[PR #1115](https://github.com/kiexpert/wkappbot-sdk/pull/1115) establishes [isolated Nemotron diarization research](../android-appbot/experiments/nemotron-diarization/README.md), not product activation. Its host, music and Android build smoke experiments provide anonymous activity candidates and reproducible source/rights pins. Diarization is not waveform separation or personal identity. A music or singing candidate remains distinct from a target speech candidate; if source or style is uncertain, retain the original and leave it unclassified rather than deleting or auto-inserting it.

Before further default activation or extra independent source rows:

1. Verify actual model output at each event; compare append/revision stability **and** strict reference accuracy for held-out Korean, natural code-switching, normal voice, whisper, overlap, real noise/music and exact silence. No generated text or inference from UI phase.
2. Verify per-source anonymous stream continuity across movement, overlap and reset; measure assignment quality independently from ASR and abstain when the source is unknown. Stereo is a possible cue, not an identity proof; retain mono fallback when independent microphone routes are not established.
3. Compare against the current final decoder: identical input, untouched final behavior, no queue growth, measured inference-inclusive first preview and endpoint latency. Track CPU/GPU memory, battery and thermal performance with concurrent sources on the actual phone; protect capture and foreground behavior.
4. Pin model/runtime/license notices, verify installation and one-time consent, protect sensitive inputs and explicit stop, retain no raw PCM files or persistent voiceprints. Do not activate experiments by installing a different model or introducing hidden automatic transmission.
5. Verify UI/IME/archive invariants and actual signed-upgrade/device paths independently of host tests. Keep source experiments isolated and reviewed before any change to the official capture pipeline.
