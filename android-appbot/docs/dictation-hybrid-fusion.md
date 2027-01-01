# Dictation hybrid fusion (Whisper final vs whole-clip SenseVoice live text)

Owner direction: **"방법가리지 말고 인식률 높이라고."** — in particular a non-word / proper-noun phrase
such as `"가나다라마바사"` was saved as the Whisper Korean-LM sentence `"간호다랑어 봐서"` even
when the live whole-clip SenseVoice row showed the right syllables. This document is the contract
for the final-text arbitration between the two engines that already run together on the phone.

## What runs today (unchanged by this contract)

- **Final text**: `OfflineWhisperSession.probeLexicalReview` (`lexical_asr`, or
  `decodeReviewOnly` without a lexical probe) decodes the ended sentence's PCM on the final queue.
  The lexical probe also returns the completed-state decoder token probabilities
  (`RetryDecoderEvidence`: geometric mean, token count, four probability bins).
- **Live words**: `BoundedOfflineUtterance` shows words while the sentence is spoken. The source
  is `DictationWindowEngine` (whole-clip SenseVoice, `LiveWindowAsr`, `wholeClipWindow = true`)
  when its two pinned files exist, else `DictationStreamEngine` (streaming Zipformer), else the
  Whisper prefix preview. These words update the on-screen row only.
- Before this contract the Whisper final overwrote the live row whenever it returned any text; the
  live words were archived only when the final was null, blank or a bracket remark, or had repeated
  a phrase faster than speech (`foldRepeatedFinal` / `hasRepeatLoop`).

## What the fusion adds

`DictationFusion.decide(whisper, evidence, live, liveFromWindow, audioMs)` is a pure function
(no I/O, no Android types, no PCM, no second decode). It is consulted on the frame worker in
`OfflineDictationPipeline.applyFinal` **after** the existing repeat-fold and empty/remark fallbacks.

Comparison happens only when **all** of these hold; otherwise `decide` returns null and the pipeline
behaves exactly as before (no counter moves):

- the final came from the lexical probe and carries `RetryDecoderEvidence`;
- the sentence's live row words came from the whole-clip SenseVoice window engine
  (`PendingFinal.liveWindowWords`: `streaming && streamShown && liveStream.wholeClipWindow`);
  streaming Zipformer and Whisper-preview live words are never used for fusion;
- the live text is not blank.

### Predeclared thresholds (heuristics; not calibrated on phone audio)

| Constant | Value | Meaning |
|---|---:|---|
| `DOUBT_CONFIDENCE` | 0.55 | Same line as the review canary `retryThreshold` (`.55`) on the token geometric mean |
| `VERY_LOW_CONFIDENCE` | 0.35 | Below this a final may give way to SenseVoice; also requires a weak-token majority |
| weak-token majority | ≥ ½ tokens | `belowQuarter + quarterToHalf ≥ tokenCount / 2`: one outlier token cannot trigger a switch |
| `MIN_HANGUL_SHARE` | 0.25 | Hangul syllables / letter-or-digit characters in the live text |
| `MIN_LENGTH_RATIO` / `MAX_LENGTH_RATIO` | 0.4 / 2.5 | Live vs Whisper letter-count ratio bounds |
| `MAX_SIMILARITY` | 0.7 | Letter edit similarity at or above this keeps Whisper's spacing/grammar |
| `MAX_ALT_CHARS` | 4,000 | Longest accepted live alternative |

A live reading is a **sound alternative** only when: ≤ `MAX_ALT_CHARS`, no NUL, not a bracket-only
remark, not a filler-only word, no repeat loop (`hasRepeatLoop(live, audioMs)`), at least one
Hangul syllable and Hangul share ≥ `MIN_HANGUL_SHARE`, the Whisper text itself carries a Hangul
syllable (English/numeric dictation keeps Whisper), letter-length ratio within bounds, and letter
similarity below `MAX_SIMILARITY`. Letters/digits only, Latin lower-cased: spacing and punctuation
never decide.

### Decision ladder

1. Same letters as Whisper → `WHISPER_KEPT` (Whisper spacing/punctuation stays).
2. `geometricMean < 0.35`, weak-token majority, sound alternative → `SENSE_VOICE_USED`:
   **archive the SenseVoice live text** (`Evidence.CONFIRMED_REVIEW`, `fromLive = true`, same clip
   ring hook). No Whisper review row is created for the switched sentence.
3. `geometricMean < 0.55`, sound alternative → `WHISPER_WITH_ALT`: **archive the Whisper text
   unchanged** and keep the live text as `altText` beside it in the RAM-only review overlay
   (`WhisperReviewStore.View.altText`, at most 9 rows, shown as `라이브 원문 (미확정): …` in
   `WhisperReviewPresentation.details`). Counted as `alt_preserved` only when the review store is
   current; otherwise the same row counts as `whisper_won`.
4. Anything else → `WHISPER_KEPT`: `whisper_won`.

The Whisper final itself is never edited by fusion; confidence never lowers a threshold elsewhere.
No decode parameter in `dictation/bridge.cpp` changes (no `initial_prompt`, beam, threshold or
temperature change: no real-audio benchmark justified one).

## `dictation_status` counters (additive, numbers only)

`counters` gains three keys after `collapsed_repeat_last` (also under
`counters.reason_threads.final_queue`):

| Key | Meaning |
|---|---|
| `whisper_won` | A comparison happened and the Whisper final was kept (confident, agreeing, or live not sound) |
| `sensevoice_won` | A very low confidence Whisper final was replaced by the whole-clip SenseVoice text |
| `alt_preserved` | Whisper was kept in the doubt band and the live text was actually kept as `altText` |

They count fusion decisions at `applyFinal`; the existing `finals` / `finals_from_live_words`
totals keep their archive-success meaning (`sensevoice_won` archives count under
`finals_from_live_words`). No recognized text, alternative text or PCM is added to status JSON,
logs, files or any MCP tool; alt text lives only in the in-memory review overlay.

## Evidence and limits

- Threshold placement: in the repository's real Korean FLEURS subset
  (`experiments/whisper-domain/korean-ordinary-confidence/fast-report.json`, 8 test clips at
  1.5×/2.0×, greedy + beam5 = 32 decodes, faster-whisper-base int8, not whisper.cpp small q5_1),
  the lowest segment `avg_logprob` was −1.0065 (`exp` = 0.3655) and the lowest mean word
  probability 0.4668. `VERY_LOW_CONFIDENCE = 0.35` sits below that minimum, so no clean ordinary
  sentence in that subset would be switched. This is an approximation across models, not a phone
  calibration.
- Policy simulation (`DictationFusionBenchmarkTest`, curated synthetic string/probability fixtures,
  **not recorded audio**): 21 cases, 186 reference letters — Whisper-only 51 edits (CER 27.42%) vs
  fusion 6 edits (CER 3.23%); 9 non-word cases 45 → 0 edits; 8 clean confident + 2 doubt cases
  0 → 0 (no regression); 4 guards 6 → 6 (unchanged, incl. one no-comparison case).
- Real-device CER and the counter rates are still unmeasured. Watch `sensevoice_won` and
  `alt_preserved` in a real session before drawing conclusions, and keep the existing review
  overlay check for regressions on clean speech.
