# Dictation: wkhush acoustic path only (no external ASR/LLM/corrector)

Owner direction (2027-01-01, final — `PR #1791#issuecomment-8283140159`): **"속기만 허용, 지능개입 불허."**
Accuracy is decided by the wkhush whisper-token (acoustic) engine alone; a wrong letter happens only when
the pronunciation itself was wrong. The earlier external-ASR experiment is no longer merely default OFF —
the external-ASR opt-in path itself is removed from the shipped dictation path (follow-up to #1791):

- no whisper.cpp model/context, final decode, lexical probe or live prefix preview;
- no whole-clip SenseVoice or streaming Zipformer live text;
- no hybrid fusion (#1781), LLM, context guessing, dictionary or auto-corrector;
- a leftover legacy setting (`dictation_preferences` key `external_asr_opt_in=true`, old JSON/MCP fields)
  is ignored fail-closed (`DictationAsrPolicy.externalAsrActive(...) == false`) and deleted at startup
  (`DictationAutoStartup.clearLegacyExternalAsr`).

Boundary (also restated for review): speaker prints, instrument prints and score/pitch prints are
**separate analyses and explicitly allowed** beside this path; this change does not touch them.

## What the shipped path is

`OwnerOfflineDictation` opens **no whisper.cpp session and no live sentence engine** — there is no
opt-in parameter at all:

- no `OfflineWhisperSession` (`open/decode/decodeWithLexicalProbabilities/decodeLivePrefix/cancel/close`),
  so the final decode, lexical probe (`lexical_asr`), prefix preview and review canary never exist;
- no whisper.cpp model download or open (the only optional model is the 885,098-byte Silero VAD detector
  used as a probability metric; it is fetched best-effort in the background and its absence never blocks start;
  the pinned 190,085,487-byte whisper model is never fetched or read — a leftover file on disk is never opened);
- no `DictationWindowEngine`/`DictationStreamEngine` load and no streaming word-model download button
  (the only optional download left is the separate 29 MB CAM++ speaker print, behind the owner's button);
- no `#1781 DictationFusion` arbitration, no `WhisperReviewStore` capture/review overlay, no `TrackFinalPool`;
- `asyncFinals = false`, `deferFinals = false`, `decode = Discard`: an ended utterance produces no text,
  no archive row, no clip ring offer.

What still runs (all non-ASR):

- **utterance boundaries from the WkHush frame's own physical amplitude rhythm**
  (`RhythmAcousticDetector` inside `DictationRecognizerComposition.wkhushOnly`: mean |sample| ≥ 128
  starts/continues an utterance with two 20 ms hangover frames; frames 32..127 are idle acoustic glyph only).
  Silero VAD is **optional** and never decides a boundary: when a verified model and native handle are
  available its fresh probability is polled only as a metric (`dictation_status.vad_probability`, null
  otherwise) and its boolean answer is discarded. A missing/corrupt VAD model, a native open failure or a
  runtime metric failure drops the metric (null) without stopping capture; all-negative/all-positive
  Silero output gives the same boundary, glyph and token feed as absent Silero. Startup model preparation
  runs in the background and its failure never blocks dictation start;
- `LiveAcousticShorthand` / `CaptureIngressAcoustic` / `DictationAcousticEvidence` — mean-amplitude and
  zero-crossing glyphs, display only;
- the wkhush capture tracker: `AsyncDictationPump` feeds every authorized PCM frame to
  `WkHushCaptureTracker` (native `wk_shorthand_jni`) independently of VAD, which feeds
  `WkHushRank15Capture` (span PCM → `RetrySoundCode.sketch`, 8-band 15-bit ranked codes) →
  `Rank15LocalCaptureOutput` → `Rank15LocalCandidateWriter` → `local_rank15_observation` in the app-private
  SQLite store. Only numeric codes / gain / span length cross this boundary; no text, labels or ASR;
- separate allowed analyses: `SpeakerEmbeddingEngine` (CAM++ speaker print, session-local RAM),
  instrument/score/pitch print families (untouched).

`DictationRecognizerComposition.wkhushOnly(detector, …)` is the one pure seam that builds the recognizer.
It has no decode, probe, preview or live-text parameter to pass: an utterance that ends returns
`Observation.Discard` (no archive, no clip ring, no counters).

The wkhush → Hangul sentence decoder is wired through the pure-token decoder host
(`docs/dictation-wkhush-decoder-host.md`): when a `.wkdec` package is installed in the
app-private `wkhush-decoder` root, the decoder turns the utterance's wkhush token spans into
Hangul syllables for the live row and the final. With `reject_distance_norm` unset, non-speech
sound that is not an exact tie can decode to its nearest label — see
`docs/dictation-wkhush-decoder-host.md` for the pre-deployment measurement requirement. With no package installed (`decoder_status.state:
"no_package"`) the shipped path still archives no sentence text and does not pretend another
model's text is a wkhush result. `dictation_status` says so: `asr_mode: "wkhush_only"`, and while
active `live_stream.idle_reason: "external_asr_off"`; `decoder_status` reports the decoder state,
package version, gallery counts and span counters.

## Legacy / removed opt-in (fail-closed)

| Old setting / path | Shipped behavior now |
|---|---|
| `dictation_preferences` `external_asr_opt_in=true` | ignored; key deleted by `DictationAutoStartup.clearLegacyExternalAsr` at startup |
| `DictationAsrPolicy.mode/externalAsr` | removed; `externalAsrActive(legacyOptIn = true, legacyMode = "external_asr_opt_in") == false` |
| UI switch `dictation_external_asr_switch` ("외부 ASR 실험 모드") | removed from `DictationCanaryControls` |
| `DictationModelDownload.prepareExternalAsr` / `DictationCanaryModels.externalAsrRequired` | removed; model preparation only ensures the optional VAD metric file |
| `DictationModelDownload.prepareStreaming` / streaming word-model button | removed; speaker print button `prepareSpeaker` only (never loads an ASR engine) |
| `McpServer.dictationExternalAsrNow()` / `dictationExternalAsr` field | removed; no MCP/JSON argument can select an ASR mode |
| `DictationStatus.read(..., externalAsr)` | removed; model status checks VAD only |
| `OwnerOfflineDictation.start(..., model, trackProof)` | removed; whisper session / live engines / review / canary wiring deleted |
| Silero `OfflineSileroDetector.open(...) ?: return@execute` | removed; open is optional (`try ... catch { null }`) and cannot stop capture/token collection |
| `DictationAutoStartup` `prepareInstalled` failure → `Setup.FAILED_MODEL` + return | removed; VAD model prep is background/best-effort, never blocks start |
| `BoundedOfflineUtterance` boundary fed by Silero `detector.speech()` | shipped composition uses `RhythmAcousticDetector(vadMetric)`; Silero boolean discarded |

## Audit: every point that could intervene in the wkhush token path

| # | Point | Where | Status in shipped path |
|---|---|---|---|
| 1 | Whisper final decode (`decodeReviewOnly`) | `OwnerOfflineDictation` → `BoundedOfflineUtterance` → `PendingFinal` | **removed** (no whisper open, no PendingFinal, no final queue) |
| 2 | Whisper lexical probe (`probeLexicalReview`) | `DeferredReviewCanary` | **removed** (no probe, no canary) |
| 3 | Whisper live prefix preview (`decodeLivePrefix`) | `LiveWordPreviewCadence` | **removed** (`livePreview = null`) |
| 4 | Whole-clip SenseVoice live words | `DictationWindowEngine` | **removed** (never loaded; dead code Phase 2 cleanup) |
| 5 | Streaming Zipformer live words | `DictationStreamEngine` | **removed** (never loaded; no download/load caller in the app) |
| 6 | `#1781` hybrid fusion | `OfflineDictationPipeline` → `DictationFusion` | never called in shipped wiring (pure class/tests kept) |
| 7 | Whisper review overlay / retry queue | `WhisperReviewStore`, `DeferredRecognitionQueue` | no capture created (pure classes/tests kept) |
| 8 | Rank15 advisory | `DeferredReviewCanary` → `Rank15AdvisoryWorker` | not wired (no canary) |
| 9 | `ExplicitWhisperWindow` | pipeline `whisperWindow` | no production caller |
| 10 | `TrackFinalPool` | `OwnerOfflineDictation` | **removed** (no trackProof/caller) |
| 11 | `WhisperSoundCode.hint` | `DeferredReviewCanary` | not run (no canary) |
| 12 | wkhush capture tracker → Rank15 capture → local store | `AsyncDictationPump` producer → `WkHushCaptureTracker` → `WkHushRank15Capture` → `Rank15LocalCaptureOutput` → `Rank15LocalCandidateWriter` | **pure acoustic — unchanged, every authorized frame fed regardless of VAD** |
| 13 | `RetrySoundCode.sketch` (8-band 15-bit code) | `WkHushRank15Capture.extract` | **pure acoustic — unchanged** |
| 14 | Live acoustic glyphs | `LiveAcousticShorthand`, `CaptureIngressAcoustic`, `DictationAcousticEvidence` | **non-linguistic — unchanged** |
| 15 | Silero VAD | `OfflineSileroDetector` → optional metric in `RhythmAcousticDetector` | **optional metric only** (`vad_probability`, null when absent/failing). Boundary comes from the frame's physical amplitude rhythm; missing/corrupt/open-failure and all-negative/all-positive Silero leave boundaries and token feed identical. lib `wk_dictation_whisper` still loaded only if the optional VAD handle opens (split = Phase 2) |
| 16 | Speaker embedding (CAM++) | `SpeakerEmbeddingEngine` → `LiveSpeakerRows`, `SavedSentenceSpeakers` | **separate analysis, explicitly allowed — unchanged** (optional button download kept) |
| 17 | `VoiceHangulReview` | no production caller | untouched, no external text |
| 18 | `Rank15LocalJoin` / DB / search / bundle | research paths | untouched, no ASR/LM |
| 19 | Dictionary / sentence corrector / LLM | — | none exists in this repository |
| 20 | `DictationClipRing` (#1777/#1792) | `OfflineDictationPipeline.onFinalClip` after `ARCHIVED` | **unchanged** (no archive in shipped path ⇒ no clip offered) |
| 21 | `foldRepeatedFinal`, filler merge (`DictationFillerFilter`) | `applyFinal` / `submitToArchive` | **unchanged** (applies only to text that reaches archive; none yet) |

## Status and counters

- `dictation_status`: `asr_mode` is always `"wkhush_only"`; `live_stream.idle_reason` is
  `"external_asr_off"` while active (or `null` while streaming, `"dictation_off"` when inactive);
  `live_engine_loaded` is false and `live_model` reports `state: "absent"`, `total_bytes: 0` regardless of
  files on disk.
- `vad_probability`: metric only — last fresh Silero VAD probability (0..1) while dictation is active,
  `null` before the first score, when Silero is absent/failing, and once dictation is off. It never gates
  syllable/token reading or collection.
- Existing counters are unchanged and additive: `whisper_won`, `sensevoice_won`, `alt_preserved`, `finals`,
  `finals_from_live_words`, `dropped_clips`, `dropped_no_live` and `from_live_decode_null` stay 0;
  `reason_threads`, `clip_ring`, `capture_queue.acoustic_tracker` keep their meaning.
- `DictationStatus.model_status`: checks only the optional Silero VAD file (its absence never blocks start).

## Tests / proof

- `DictationWkhushOnlyDefaultTest`: shipped policy never activates external ASR even with legacy
  values; pipeline archives no text and still shows the acoustic glyph without any Silero metric;
  missing/no-fresh-score/failing/all-negative/all-positive Silero give identical boundaries, glyph and
  observations (metric recorded only when fresh; failure drops it to null); source contract has no
  opt-in field/switch/preparer and no Silero-gated start; the native tracker feed is VAD-independent.
- `DictationModelDownloadTest`, `DictationLiveReportTest`, `LiveModelTapOnlyTest`, clip ring/regression
  tests updated and preserved.
- Emulator `proof.sh`: one shipped track that stages the legacy `external_asr_opt_in=true` preference
  and the old streaming/whisper model files on purpose; `wkhush_only.py` asserts `asr_mode=wkhush_only`,
  no live engine/model/text and a fed native acoustic tracker; `poll.py` plays public test speech and
  asserts no live text, no saved sentence, zero whisper counters and the native tracker collecting
  every frame. The old `voices` job in `dictation-status-mcp-proof.yml` (once a two-voice picture of the
  removed external-ASR live rows) now runs this same shipped `proof.sh` track because the proof no longer
  branches on `WK_VOICES`; its stale name/extra fetch steps are a workflow-file follow-up (needs GitHub
  App `workflows` permission). The unused `voices.py` live-row script is kept for Phase 2 cleanup.

## Phase 2 (not this change)

- Delete the now-unwired whisper.cpp bridge/native library, `OfflineWhisperSession`, streaming/SenseVoice
  engines and their pinned model URLs; split Silero VAD out of the `wk_dictation_whisper` native library.
- Remove dead advisory/review/explicit-window seams and the unused `voices.py` live-row script.
