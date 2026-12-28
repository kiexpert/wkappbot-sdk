# audio-tokens-v2 — speaker fingerprint, syllable rhythm and noise/interference tokens

Research-only, synthetic-TTS prototype and stress bench for three lightweight on-device
dictation signals and their fit to the **existing** AppBot real-time sort/merge path.

- **No LLM** anywhere on the measured path; everything is local, scalar/frame features and a
  small speaker vector. No raw audio is retained or uploaded.
- **No product code changed**, no canonical asset touched (`rank15-public-syllables-v2.bin`,
  `rank15-observations-v1.bin`, `WK15OBS2` are read nowhere and stay byte-identical).
- **No new real-time engine**: the stress bench calls Python ports of the functions that
  already exist in `android-appbot/.../ui/` (each cited by file:line) and adds nothing.
- **Synthetic-only evidence**: eSpeak-NG WASM 1.52-dev `ko` / `ko+whisper`, FFmpeg `atempo`
  1..3x, synthetic noise. These are **not** human-speech accuracy numbers and **not** phone
  latency (host CPython, shared 4-core container; no JVM/ART available here).

Files:

| File | What |
| --- | --- |
| `audio_tokens_v2.py` | 3 detectors + synthetic panel (`--run` needs numpy/node/ffmpeg; no-arg = pure-Python self-test) |
| `rt_stress.py` | line-faithful ports of the existing sort/merge/queue functions + 7 stress scenarios (pure Python) |
| `results-synthetic.json` | measured synthetic results (this run) |
| `results-rt-stress.json` | measured stress results (this run) |
| `PAPERS.md` | cited literature (author, year, title, venue, URL) and how each was used |
| `REPORT.md` | Korean report of status, design, numbers, bottlenecks, limits |

Reproduce:

```
NODE=/path/to/node ESPEAK_HELPER=../rank15-expansion/espeak_wasm.mjs \
  python3 audio_tokens_v2.py --run --out results-synthetic.json \
  [--campplus-model /path/to/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx --sherpa-path /path/to/sherpa-onnx-wheel]
python3 rt_stress.py --run --out results-rt-stress.json
python3 audio_tokens_v2.py && python3 rt_stress.py        # pure-Python self-tests (CI)
```

`--campplus-model` is optional; when supplied (sha256 `53cab20b...574b`, the app's
`DictationCanaryModels.speaker` CAM++ file) the same panel also runs through the app's own
`sherpa_onnx.SpeakerEmbeddingExtractor` path (same C API as `dictation-stream/speaker.cpp`).

---

## 1. What already exists in AppBot (source-verified 2026-12-28, main `b688a06`)

| # | Signal | Existing implementation (file:line) | State | Limits found |
| --- | --- | --- | --- | --- |
| 1 | Speaker fingerprint | `speaker.cpp:52,88` (sherpa-onnx CAM++ 192-d, ≤60 s, mono 16 kHz); `SpeakerEmbeddingEngine.kt:8-30`; `DictationCanaryModels.kt:29-31` (28,281,165 B, sha256 `53cab20b…574b`); `LiveSpeakerRows.kt:13-61` `LiveSpeakerTurns` (unit-sum cosine, `JOIN=.45`, `PREVIEW=.40`, max 6 speakers); `LiveSpeakerRows.kt:60-116` `LiveUtteranceSpeakers` (FIRST_FRAMES 75, SECOND_FRAMES 150); `LiveSpeakerRows.kt:122-140` labels; `SavedSentenceSpeakers.kt:7-34` (memory-only link/label, bound 512) | **implemented, real model**, anonymous, memory-only | only runs after the user downloads the 28 MB model; no persistent `speaker_id`; `named` map re-sorts all keys on every voice (`LiveSpeakerRows.kt:83-84`); no lightweight fallback when the model is absent (rows show "화자 확인 중") |
| 2 | Syllable rhythm | `WordBeatBoundaryDetector.kt:11-95` (`estimatedSyllableFrames` 5..23 × 20 ms, integer energy-valley/pulse, `MIN_PERIOD 5`, `MAX_PERIOD 23`, `DEFAULT_PERIOD 10`); wired in `BoundedOfflineUtterance.kt:52,141,150,168`; shown only as `DictationLiveRows.kt:260-261` "추정 박자 Nms" and one boundary cue | **partial**: advisory display only | caps at 10 syl/s (`MIN_PERIOD 5` ⇒ 100 ms); integer frame granularity; no syllables/sec field; no tempo-change (non-uniform rate) detection; not connected to Rank15 rate gallery |
| 3 | Noise / interference token | `WhisperSoundCode.kt:12,28` `Hint {NONE, LOW_TONE, HIGH_TONE, DIFFUSE, TRANSIENT, SILENT}` (512-pt FFT, flatness, peak share); used only as a review hint (`WhisperReviewStore.kt:30,97-98,129,160-210`); `LiveWindowAsr.kt:86,180-181` RMS gate (`STANDS_OUT 2.0`, `HEARD 15` of 20 frames); `window.cpp:54-56` reads `r->lang` only for `<\|nospeech\|>` and **never reads `r->event`**, drops `<\|…\|>` tokens; `bridge.cpp:91-95` fixed `language="ko"`, no prompt | **partial (hint only)**: no frame mask, no event tokens, no token stream | pure-noise false trigger on wind (RMS gate fired 2/2 wind clips in this run); existing hint returns NONE on wind/hum/impulse/pink (only DIFFUSE on white, SILENT on digital silence); `r->event` discarded |

## 2. Token / field shapes the EXISTING sort/merge already consumes

Nothing below asks the existing pipeline to change; each sensor writes into an existing
field or call site.

| Sensor | Shape emitted | Existing consumer |
| --- | --- | --- |
| Speaker fingerprint | `utteranceOrdinal: Long -> Int?` (anonymous 1..6) | `LiveSpeakerTurns.assign(embedding)`, `LiveUtteranceSpeakers.named`, `SavedSentenceSpeakers.link(key){number}()` and `.label(key)` (`PrivateDictationTimeline.kt:276`) |
| Syllable rhythm | `estimatedSyllableFrames: Int` (5..23, 20 ms units), `candidateBreaks: List<Int>` | `DictationLiveProgress(stage, tenths, shorthand, candidateBreaks, estimatedSyllableFrames)` (`DictationLiveRows.kt:286-291`); optional `rateBucket ∈ {1,1.5,2,3}` for Rank15 gallery routing (proposal only) |
| Noise token | per-20 ms-frame token `speech | silence | noise_white | noise_pink | wind | clip | impulse | hum` (display `<speech>`, `<noise:white>`, `<wind>`, `<clip>`, …); aggregate rows as `DictationStatusEvents.Event(id, at, text, error, kind)` | frame mask in front of `LiveWordPreviewCadence.observe` / `LiveWindowAsr.start` (`BoundedOfflineUtterance.kt:153-158`); review hint keeps `WhisperSoundCode.Hint`; `<crosstalk>` is **UNMEASURED** (needs the stereo separation lane) |
| Row keys | existing `DictationFeedRowKey(id, at, session, sequence)`; ko/en keep separate `session` lanes (`"ko"`, `"en"`) | `DictationFeedOrder.rows` comparator — `at` desc, `session` asc, `sequence` desc, `id` asc (`DictationFeedOrder.kt:56-57`) — never merges across lanes |

## 3. Measured results (synthetic only; host)

### 3.1 Speaker fingerprint — 36 clips, 6 eSpeak voice variants × 2 sentences × 3 conditions

Pairwise verification (6 same-voice pairs / 60 different-voice pairs per condition):

| method (dim) | clean AUC / EER | 1.5x AUC / EER | 10 dB noise AUC / EER | TAR@.45 / FAR@.45 (clean) | host ms/clip |
| --- | --- | --- | --- | --- | --- |
| `mfcc_meanstd` (24) | 0.858 / 0.175 | 0.856 / 0.175 | 0.469 / 0.492 | 1.00 / 1.00 | 12.0 |
| `mfcc_cmvn` (24) | 0.647 / 0.375 | 0.550 / 0.492 | 0.506 / 0.500 | 1.00 / 1.00 | 8.0 |
| `mfcc_tilt` (28) | 0.867 / 0.167 | 0.858 / 0.167 | 0.672 / 0.333 | 1.00 / 1.00 | 12.3 |
| `mfcc_tilt_session` (28, session-centered) | 0.847 / 0.167 | 0.842 / 0.167 | 0.728 / 0.208 | 0.67 / 0.133 | 8.2 |
| **app's `campplus_192`** (sherpa-onnx) | **0.981 / 0.025** | **1.000 / 0.000** | **0.956 / 0.033** | 1.00 / 0.633 | 44.2 |

- Online numbering with the app's own `LiveSpeakerTurns` (`JOIN .45`, max 6) on the clean clips:
  lightweight vectors assign **1** number (all 6 voices merged); `campplus_192` assigns **2**
  (two timbre groups of 3 voices each). eSpeak `+m/+f` variants are the same synthesised vocal
  tract with a different pitch, so they are not distinct "speakers" — a human panel is required
  for any speaker-accuracy claim.
- Result: the lightweight MFCC vector is **not** a substitute for CAM++ for identity; at most a
  cheap local join key / pre-gate. The app's current CAM++ path is measurably the right one.
- eSpeak limitation: only one `+modifier` applies (`ko+m2+whisper` and `ko+f3+whisper` are
  byte-identical), so a synthetic "whisper-condition speaker" panel is impossible here.

### 3.2 Syllable rhythm — 32 clips (4 sentences × 2 voices × atempo 1/1.5/2/3), 1.0 s silence-free

Ground truth = Hangul syllable count / energy-VAD active duration. Baseline = Python port of
`WordBeatBoundaryDetector` run exactly as `BoundedOfflineUtterance` runs it. Improved = envelope
nuclei (de Jong & Wempe style) + autocorrelation/modulation-spectrum diagnostics, emitting the
same `estimatedSyllableFrames` field.

| condition | WordBeat MAPE | improved MAPE | WordBeat valid | improved valid | WordBeat bucket acc | improved bucket acc |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| ko 1x | 0.271 | **0.072** | 4/4 | 4/4 | 1.00 | 1.00 |
| ko+whisper 1x | 0.232 | 0.261 | 4/4 | 4/4 | 1.00 | 0.50 |
| ko 1.5x | 0.398 | **0.051** | 4/4 | 4/4 | 0.00 | 1.00 |
| ko+whisper 1.5x | 0.500 | **0.135** | 4/4 | 4/4 | 0.00 | 1.00 |
| ko 2x | 0.663 | **0.054** | 2/4 | 4/4 | 0.00 | 0.50 |
| ko+whisper 2x | 0.614 | **0.051** | 1/4 | 4/4 | 0.00 | 0.50 |
| ko 3x | 0.783 | **0.143** | 1/4 | 4/4 | 0.00 | 0.50 |
| ko+whisper 3x | n/a | **0.219** | 0/4 | 3/4 | 0.00 | 0.25 |

(see `results-synthetic.json` → `rhythm.summary` for the exact run values)
- Noise-only abstain (6 kinds): improved estimator valid **0/6** (wind computed 11.5 syl/s but
  rejected by the spectral gate); WordBeat produced a rate on wind and on impulse (2/6 false).
- Tempo-change detection (3×1x + 3×2x or 4×3x, 2.0 s window, 0.25 s hop, ratio ≥ 1.35):
  **4/4 splices found**, latency 0.0–0.9 s; **0/4** false alarms on constant-rate controls.
- Host cost: improved 1.09 ms/clip median (32 clips) vs WordBeat port 2.07 ms/clip; incremental
  feature cost per 20 ms frame ≈ 0.02–0.05 ms (numpy), not a phone number.
- Bucket routing: improved estimate maps to the correct atempo bucket in 1.0 / 0.5 / 1.0 / 1.0 /
  0.5 / 0.5 / 0.5 / 0.25 across the 8 cells — good enough to be a **soft prior** for the Rank15
  multi-rate gallery, not yet a hard route.

### 3.3 Noise / interference token — calibration 2,687 frames; test 7 clips × 8 spans

| condition (test) | frames | token accuracy | phrase keep (speech kept) | noise block |
| --- | ---: | ---: | ---: | ---: |
| clean speech | 958 | 0.859 | **0.977** | — |
| white 10 dB | 958 | 0.827 | 0.829 | **0.994** |
| pink 10 dB | 958 | 0.880 | 0.949 | 0.786 |
| white 0 dB | 958 | 0.609 | 0.273 | 1.000 |
| pink 0 dB | 958 | 0.724 | 0.948 | 0.649 |
| clipped speech | 958 | 0.897 | 0.809 | 1.000 |
| pure white / pink / wind / hum / impulse / silence | 300 each | 0.973 / 0.960 / 0.747 / 0.993 / 1.000 / 1.000 | — | 1.00 / 0.96 / 0.84 / 0.99 / 1.00 / — |

- 18 µs per 20 ms frame (numpy, host); 2.89 ms per 3 s clip median.
- Clip-level gate comparison (existing RMS gate `LiveWindowAsr` vs token gate "≥15 of last 20
  frames are speech"): pure wind clips — RMS gate fired **2/2** (false), token gate **0/2**;
  all other pure-noise clips 0/2 for both. Mixed speech clips: both gates 0/6 at clip end
  (the token gate's 20-frame window rule is a clip-end proxy only; per-frame keep rates above
  are the meaningful metric).
- Existing `WhisperSoundCode.hint` on pure noise: white → DIFFUSE (2/2), silence → SILENT (2/2),
  wind/hum/impulse/pink → NONE (2/2 each). The hint cannot distinguish the noises that matter.
- `<crosstalk>`: needs the stereo source-separation lane — **UNMEASURED** here.

### 3.4 Existing real-time sort/merge under stress (`rt_stress.py`, host CPython)

All numbers come from the line-faithful ports (source file:line in the module docstring). No
replacement engine was written or benchmarked; only the existing functions were fed more load.

| stress | what happens in the EXISTING code | measured (host) | bottleneck / minimal hook (proposal only) |
| --- | --- | --- | --- |
| burst spike 40,000 events, 10 Hz flush | `DictationFeedOrder.rows` sorts the whole list on every call; `LiveUtteranceSpeakers.voice` re-sorts `named` (256) per update | flush p50 **5.8 ms**, p95 21.0 ms, max 35.3 ms at up to 15,985 items; speaker update p50 33 µs | `DictationFeedOrder.kt:58` full sort is the cost: keep the list passed to `rows()` bounded (the screen page is already 100 entries + ≤64 status — never append noise tokens/rhythm rows to it) |
| out-of-order jitter 300 ms, 20,000 rows | `rows()` restores order exactly (0 inversions) but 75% of late rows are inserted above rows already shown; `DeferredRecognitionQueue.offer` rejects `sequence <= lastAdmitted` | 15,075 late rows inserted above shown (75.4%); deferred offers rejected **92.7%** (1 ms sequence spacing stress); PCM ring gapBefore 27 | `DeferredRecognitionQueue.kt:177,181`: `key.sequence <= lastAdmitted` drops late retry offers by design — keep retry sequences spaced (utterance ordinals) or leave as-is; `rows()` re-sort cost same as above |
| duplicates / partial overlap 10,000 deliveries | `LiveRows.project` dedupes (0 duplicate keys) ; `LiveWordDeltaReducer.update` trusts token list length and marks the stable prefix again | 2,000 duplicate deliveries; reducer returned "no change" 6.7% of updates; **2,666 stable-word demotions** | `LiveWordStream.kt:86-92`: a shorter duplicate list re-computes `same` and demotes words previously `stable=true` — minimal hook: skip an update whose token count < previous count for the same utterance |
| multi-source 6 lanes, 50,200 events, feed bound 300 | ko/en separate lanes, Rank15 late revision last-wins, speaker join, rhythm field, 1 Hz noise status through `DictationStatusEvents` | flush p50 **0.17 ms**, p95 0.21 ms; project p50 0.16 ms; speaker update 33 µs; **0 order inversions** | none — bounded lanes are cheap; keep noise tokens at 1 Hz status level, not per-frame feed rows |
| noise storm 100,000 20 ms tokens | `DictationPcmRing` (4,500 cap) tail-drops and flags `gapBefore`; `DictationStatusEvents` bounded at 64 | ring dropped 93.5% (consumer slowed 50×); status evicted 1,936 of 2,000; if noise were appended to the feed list, `rows()` cost 0.32 / 1.12 / 9.0 / 9.9 / 33.7 ms at 1k / 5k / 10k / 20k / 50k | `AsyncDictationPump.kt:44-52` bound works as designed; **never put noise tokens in the `DictationFeedOrder.rows` list** (`DictationFeedOrder.kt:58`), use `DictationStatusEvents` and the frame mask |
| speaker `named` churn 3,000 updates | `named + (utterance to number)` then `.entries.sortedBy { it.key }.takeLast(256)` per voice update | 24.6 µs/update at cap 256 (diagnostic plain map insert 0.32 µs) | `LiveSpeakerRows.kt:83-84` re-sorts 256 entries on every voice update; harmless at 256, only matters if MAX_NAMED grows |
| final queue bound | `DictationFinalQueue` single decode thread; 120 s owned-audio bound; slow stretch 1.5 s/utterance for 180 utterances | max waiting 47, max owned 117.5 s; 56 archived from live words, 5 waited at bound, frame worker blocked **80 s** total | `DictationFinalQueue.kt:65-91,165`: `waitedAtBound` blocks the frame worker when the head has no live words — live preview coverage (`liveText`) is what avoids the block |

## 4. Limits (read before citing any number)

1. **Synthetic TTS only** (eSpeak-NG WASM 1.52-dev, `ko` / `ko+whisper`, FFmpeg atempo, synthetic
   noise). Zero human recordings; no real-whisper or real-noise claim. eSpeak voice variants are
   not people (see §3.1).
2. **Host CPython ports**, no JVM/ART: absolute timings are diagnostic, not phone latency.
3. Rank15 gallery routing is only a bucket-classification accuracy; end-to-end
   recognition gain from routing was not measured here (see `ROUND3-REPORT.md` for the gallery).
4. `<crosstalk>` token and a real-whisper speaker panel are UNMEASURED.
5. No production code, model, asset, or canonical Rank15 bank was changed.

## 5. Source anchors

- Speaker: `android-appbot/app/src/main/cpp/dictation-stream/speaker.cpp`, `…/ui/SpeakerEmbeddingEngine.kt`,
  `…/ui/SpeakerEmbeddingNative.java`, `…/ui/LiveSpeakerRows.kt`, `…/ui/SavedSentenceSpeakers.kt`,
  `…/ui/DictationCanaryModels.kt`; `experiments/anonymous-speaker-study/README.md`.
- Rhythm: `…/ui/WordBeatBoundaryDetector.kt`, `…/ui/BoundedOfflineUtterance.kt`,
  `…/ui/DictationLiveRows.kt`; `experiments/whisper-domain/DURATION-PRIOR.md`,
  `android-appbot/experiments/dictation-next/rank15-onset/README.md`.
- Noise: `…/ui/WhisperSoundCode.kt`, `…/ui/LiveWindowAsr.kt`, `…/cpp/dictation-stream/window.cpp`,
  `…/cpp/dictation/bridge.cpp`; `experiments/noise-robust-pattern/README.md`.
- Sort/merge: `…/ui/DictationFeedOrder.kt`, `…/ui/DictationLiveRows.kt`, `…/ui/LiveWordStream.kt`,
  `…/ui/AsyncDictationPump.kt`, `…/ui/DictationFinalQueue.kt`, `…/ui/DeferredRecognitionQueue.kt`,
  `…/ui/DictationStatusTimeline.kt`, `…/ui/PrivateDictationTimeline.kt`.
