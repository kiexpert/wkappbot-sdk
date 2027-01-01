# Dictation default: pure wkhush acoustic path (no external ASR/LM intervention)

Owner direction (2027-01-01): **"오로지 속삭토큰으로 정확도 승부. 오타는 발음을 발로했을때만"** — accuracy is
decided by the wkhush whisper-token (acoustic) engine alone; a wrong letter happens only when the
pronunciation itself was wrong. No external sentence / ASR / language model may override, arbitrate or
post-process a wkhush result on the default path.

Boundary (also restated for review): speaker prints, instrument prints and score/pitch prints are
**separate analyses and explicitly allowed** beside this path; this change does not touch them.

## What the default path is now

`DictationAsrPolicy.mode(externalAsrOptIn = false)` is `WKHUSH_ONLY` — the shipped default. In that mode
`OwnerOfflineDictation` opens **no whisper.cpp session and no live sentence engine**:

- no `OfflineWhisperSession` (`WhisperPcmBridge.open/decode/decodeWithLexicalProbabilities/decodeLivePrefix/cancel/close`),
  so the final decode, the lexical probe (`lexical_asr`), the Whisper prefix preview and the review canary never exist;
- no `OfflineWhisperSession.Model` for whisper.cpp is downloaded or opened (startup needs only the Silero VAD
  detector, 885,098 bytes; the pinned 190,085,487-byte whisper model is opt-in only);
- no `DictationWindowEngine` (whole-clip SenseVoice) and no `DictationStreamEngine` (streaming Zipformer) load,
  so there are no live sentence words from them either;
- no `#1781 DictationFusion` arbitration (it only runs on an archived Whisper final);
- no `WhisperReviewStore` capture / review overlay rows (`whisper_won`/`sensevoice_won`/`alt_preserved` stay 0);
- `asyncFinals = false` and `deferFinals = false`: there is no final decode queue at all.

What still runs in the default path (all non-ASR):

- Silero VAD (`OfflineSileroDetector`) for utterance boundaries and the live glyph blocks — a voice activity
  detector, not a recognizer;
- `LiveAcousticShorthand` / `CaptureIngressAcoustic` / `DictationAcousticEvidence` — mean-amplitude and
  zero-crossing glyphs, display only;
- the wkhush capture tracker: `AsyncDictationPump` feeds every authorized PCM frame to
  `WkHushCaptureTracker` (native `wk_shorthand_jni`) independently of VAD, which feeds
  `WkHushRank15Capture` (span PCM → `RetrySoundCode.sketch`, 8-band 15-bit ranked codes) →
  `Rank15LocalCaptureOutput` → `Rank15LocalCandidateWriter` → `local_rank15_observation` in the app-private
  SQLite store. Only numeric codes / gain / span length cross this boundary; no text, labels or ASR.

`DictationRecognizerComposition.wkhushOnly(detector, …)` is the one pure seam that builds the default
recognizer. It has no decode, probe, preview or live-text parameter to pass: an utterance that ends returns
`Observation.Discard` (no archive, no clip ring, no counters).

The wkhush → Hangul sentence decoder is **not wired yet** (Phase 2). So the default path archives no sentence
text and does not pretend another model's text is a wkhush result. `dictation_status` says so:
`asr_mode: "wkhush_only"` and, while active, `live_stream.idle_reason: "external_asr_off"`.

## Explicit external-ASR opt-in (default OFF)

The earlier external sentence-model stack stays available only behind an explicit owner opt-in:
`dictation_preferences` key `external_asr_opt_in` (default `false`; Home > Advanced > offline dictation
switch "외부 ASR 실험 모드", `DictationAutoStartup.setExternalAsrEnabled`). It takes effect at the next
capture start. When on:

- `DictationAsrPolicy.mode(true)` = `EXTERNAL_ASR_OPT_IN`; `OwnerOfflineDictation` restores the previous
  composition: whisper.cpp model open + final decode + lexical probe + prefix preview, SenseVoice/Zipformer
  live words, `#1781` fusion and the Whisper review overlay, `asyncFinals = true`;
- model preparation (`DictationModelDownload.prepareExternalAsr`) also ensures the pinned whisper model;
- `dictation_status` reports `asr_mode: "external_asr_opt_in"` and its `live_stream`/`live_model` fields keep
  their previous meaning.

This opt-in is a separate text mode; its whisper/SenseVoice text is never fused into or reported as wkhush
token output. The wkhush capture tracker runs in both modes and is untouched by either text path.

## Audit: every point that could intervene in the wkhush token path

| # | Point | Where | What it did | Default (wkhush-only) | Status / action |
|---|---|---|---|---|---|
| 1 | Whisper final decode (`decodeReviewOnly`) | `OwnerOfflineDictation` → `BoundedOfflineUtterance.decode` → `PendingFinal` → `applyFinal` | overwrote the sentence with whisper.cpp text | not opened, no `PendingFinal`, no final queue | **removed from default** (opt-in only) |
| 2 | Whisper lexical probe (`probeLexicalReview`, `lexical_asr`) | `OwnerOfflineDictation` → `BoundedOfflineUtterance.probe`/`onProbe` → `DeferredReviewCanary.admit` | token confidence + review rows | `probe = null`, `canary = null` | **removed from default** (opt-in only) |
| 3 | Whisper live prefix preview (`decodeLivePrefix`) | `LiveWordPreviewCadence` | whispered text preview while speaking | `livePreview = null` | **removed from default** (opt-in only) |
| 4 | Whole-clip SenseVoice live words | `DictationWindowEngine` → `LiveWindowAsr` | live row text; source for `#1781` | engine not loaded, `liveStream = null` | **removed from default** (opt-in only) |
| 5 | Streaming Zipformer live words | `DictationStreamEngine` | live row text fallback | engine not loaded, `liveStream = null` | **removed from default** (opt-in only) |
| 6 | `#1781` hybrid fusion | `OfflineDictationPipeline.applyFinal` → `DictationFusion` | replaced Whisper final with SenseVoice text / kept alt text | never called (no final, `onFusion` never fires) | **removed from default** (opt-in only) |
| 7 | Whisper review overlay / retry queue | `WhisperReviewStore`, `DeferredRecognitionQueue`, `WhisperReviewPresentation` | RAM-only review rows, alt text, retry | no capture created | **removed from default** (opt-in only) |
| 8 | Rank15 advisory (`Rank15AdvisoryWorker`, `RelativeRank15Review`, `Rank15ObservationAdvisory`) | `DeferredReviewCanary.admit` → `rankAdvisory.offer` | advisory metadata display only; gated by whisper lexical probe | already dead in production (`PRODUCT_QUALIFIED = false`, `productionAlignment() = null`); now its whisper gate is gone from the default path too | **originally no production intervention**; stays unused code (Phase 2 cleanup) |
| 9 | `ExplicitWhisperWindow` (tap-to-review whisper decode) | pipeline `whisperWindow` (never passed by `OwnerOfflineDictation`) | none in production | never wired | **originally no production caller**; separate opt-in code (Phase 2) |
| 10 | `TrackFinalPool` / `TrackFinalQueue` (`probeLexicalReview` lease) | `OwnerOfflineDictation` (`trackProof` param, never passed) | none in production | skipped when `opensWhisperFinal` is false | **originally off in production**; gated on the opt-in |
| 11 | `WhisperSoundCode.hint` (spectral noise hint) | `DeferredReviewCanary.admit` | non-ASR DSP hint for the review overlay; was gated by the whisper probe | not run (no canary) | **removed from default with review**; not an ASR/LM |
| 12 | wkhush capture tracker → Rank15 capture → local store | `AsyncDictationPump` producer → `WkHushCaptureTracker` → `WkHushRank15Capture` → `Rank15LocalCaptureOutput` → `Rank15LocalCandidateWriter` | numeric codes/gain/span to app-private SQLite | unchanged, default ON | **pure acoustic — no intervention found, untouched** |
| 13 | `RetrySoundCode.sketch` (8-band 15-bit ranked code) | `WkHushRank15Capture.extract` | pure DSP of span PCM | unchanged | **pure acoustic — unchanged** |
| 14 | Live acoustic glyphs | `LiveAcousticShorthand`, `CaptureIngressAcoustic`, `DictationAcousticEvidence` | mean-amplitude / zero-crossing glyphs | unchanged | **non-linguistic — unchanged** |
| 15 | Silero VAD | `OfflineSileroDetector` → `BoundedOfflineUtterance.Detector` | speech/silence boundary only | kept in every mode | **non-ASR; kept**. The lib `wk_dictation_whisper` is still loaded for VAD, but no whisper context/model/decode is created (split = Phase 2) |
| 16 | Speaker embedding (CAM++) | `SpeakerEmbeddingEngine` → `LiveSpeakerRows`, `SavedSentenceSpeakers` | speaker print | untouched | **explicitly allowed — not touched** |
| 17 | `VoiceHangulReview` | no production caller | pure review composition (candidate → syllable preview, manual confirm) | untouched, no external text | **no intervention — unchanged** |
| 18 | `Rank15LocalJoin` / `Rank15LocalDb` / `Rank15PolicySearch` / `Rank15CandidateSearch` / `Rank15PublicCandidateBundle` | engine/review research paths, not on the live default path | candidate search over codes + pinned bank | untouched | **no ASR/LM — unchanged** |
| 19 | Dictionary / sentence corrector | — | — | none exists in this repository | **not present** |
| 20 | `DictationClipRing` (#1777) | `OfflineDictationPipeline.onFinalClip` after `ARCHIVED` | last-100 sentence audio ring | fires only when a sentence is archived, so none in wkhush-only | **unchanged** (works in opt-in mode) |
| 21 | `foldRepeatedFinal`, filler merge (`DictationFillerFilter`) | `applyFinal` / `submitToArchive` | text post-processing of an archived sentence | unchanged; applies only to text that reaches archive (opt-in now, wkhush decoder in Phase 2) | **unchanged** |

## Status and counters

- `dictation_status` (top level): new `asr_mode` — `"wkhush_only"` (default) or `"external_asr_opt_in"`.
  `live_stream.idle_reason` is `"external_asr_off"` while active in the default mode; all other reason
  strings are unchanged.
- Existing counters are unchanged and additive: `whisper_won`, `sensevoice_won`, `alt_preserved` stay 0 in
  `wkhush_only`; `finals`, `finals_from_live_words`, `dropped_clips`, `reason_threads`, `clip_ring`,
  `capture_queue.acoustic_tracker` (native tracker counts) keep their meaning.
- `DictationStatus.model_status`: checks only the models the selected mode needs (VAD in default,
  whisper asr + VAD in opt-in).

## Phase 2 (not this PR)

- wkhush → Hangul sentence decoder (so the default path can archive text from acoustic tokens alone).
- Delete the whisper.cpp bridge/native library, `OfflineWhisperSession` and the model download when the
  opt-in path is no longer needed; split Silero VAD out of the `wk_dictation_whisper` native library.
- Remove the dead advisory/review/explicit-window seams if the opt-in is retired.
- The external ASR emulator proof (`android-appbot/scripts/dictation-status/proof.sh`) now sets
  `external_asr_opt_in=true` because it verifies that legacy text path; a wkhush-only status proof is Phase 2.
