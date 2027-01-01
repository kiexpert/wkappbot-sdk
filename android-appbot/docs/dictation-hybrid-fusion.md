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
| `DOUBT_CONFIDENCE` | 0.55 | Same line as the review canary `retryThreshold` (`.55`) on the token geometric mean; strict `<` |
| `VERY_LOW_CONFIDENCE` | 0.35 | Below this a final may give way to SenseVoice; also requires a weak-token majority |
| weak-token majority | ≥ 50% stored tokens | tokens in the two low bins `belowQuarter` (< .25) + `quarterToHalf` (< .50) satisfy `sum * 2 >= tokenCount`: one outlier token cannot trigger a switch |
| `MIN_HANGUL_SHARE` | 0.25 | Hangul syllables / letter-or-digit characters in the live text |
| `MIN_LENGTH_RATIO` / `MAX_LENGTH_RATIO` | 0.4 / 2.0 | Live vs Whisper letter-count (letters/digits, not spaces/punctuation) ratio bounds |
| `MAX_SIMILARITY` | 0.7 | Letter edit similarity at or above this keeps Whisper's spacing/grammar |
| `MAX_ALT_CHARS` | 4,000 | Longest accepted live alternative |
| `MAX_WINDOW_AUDIO_MS` | 8,000 | Only utterances inside one whole-clip read (`LiveWindowAsr.WINDOW = 8 s`); longer stitched windows are never used |

A live reading is a **sound alternative** only when: audio length in `1..MAX_WINDOW_AUDIO_MS` ms,
≤ `MAX_ALT_CHARS`, no NUL, not a bracket-only remark, not a filler-only word, no repeat loop
(`hasRepeatLoop(live, audioMs)`), at least one Hangul syllable and Hangul share ≥
`MIN_HANGUL_SHARE`, the Whisper text itself carries a Hangul syllable (English/numeric dictation
keeps Whisper), letter-length ratio within bounds, and letter similarity below `MAX_SIMILARITY`.
The live stream must also have finished its last read (`LiveWordStream.tailComplete`): when
`LiveWindowAsr.finish` times out after 250 ms and its late words are still pending, the row text
may be a cut prefix and is not used for fusion (`PendingFinal.liveWindowWords = false`). Only
words emitted by the live stream itself for this utterance count (`streaming && streamShown`);
Whisper prefix fallback text and Zipformer words never do.

### Decision ladder

1. Same letters as Whisper → `WHISPER_KEPT` (Whisper spacing/punctuation stays).
2. `geometricMean < 0.35`, weak-token majority, sound alternative → `SENSE_VOICE_USED`:
   **archive the SenseVoice live text** (`Evidence.CONFIRMED_REVIEW`, `fromLive = false` so it
   counts under `finals`, never under the decode-failure fallback `finals_from_live_words`; same
   clip ring hook). No Whisper review row is created for the switched sentence.
3. `geometricMean < 0.55`, sound alternative → `WHISPER_WITH_ALT`: **archive the Whisper text
   unchanged** and keep the live text as `altText` beside it in the RAM-only review overlay
   (`WhisperReviewStore.View.altText`, at most 9 rows, shown as `라이브 원문 (미확정): …` in
   `WhisperReviewPresentation.details`). Validated: ≤ 4,000 chars, no ISO control character; lives
   `WhisperReviewStore.ALT_TTL_MS` = 30 s from `snapshot()` like a retry candidate and is cleared
   on route change/capture close. Counted as `alt_preserved` only when the review store is
   current; otherwise no alternative was kept and the row counts as `whisper_won`.
4. Anything else → `WHISPER_KEPT`: `whisper_won`.

Fusion sits in `applyFinal` on the frame worker (the production deferred final-queue path, the
same path `TrackFinalQueue` calls); the non-deferred synchronous path (`deferFinals = false`, no
production caller) is unchanged and never counts a fusion outcome.

The Whisper final itself is never edited by fusion; confidence never lowers a threshold elsewhere.
No decode parameter in `dictation/bridge.cpp` changes (no `initial_prompt`, beam, threshold or
temperature change: no real-audio benchmark justified one).

## `dictation_status` counters (additive, numbers only)

`counters` gains three keys after `collapsed_repeat_last` (top level only; **not** under
`counters.reason_threads`, which keeps its drop/fallback reason contract):

| Key | Meaning |
|---|---|
| `whisper_won` | A comparison happened and the Whisper final was kept (confident, agreeing, live not sound, or no review store to hold an alt) |
| `sensevoice_won` | A very low confidence Whisper final was replaced by the whole-clip SenseVoice text |
| `alt_preserved` | Whisper was kept in the doubt band and the live text was actually kept as `altText` |

The three outcomes are mutually exclusive for every comparison; rows with no comparison (no lexical
evidence, live text not from the whole-clip window engine, empty/cut live text) move none of them.
They count the fusion decision at `applyFinal`, not archive success: the existing `finals`,
`finals_from_live_words` and `dropped_clips` totals keep their archive-outcome meaning (a
`sensevoice_won` sentence that archives adds to `finals`; one that is refused adds to
`dropped_clips` as before). A switch to SenseVoice adds to `finals` and leaves
`finals_from_live_words` as the decode-failure fallback metric it has always been. No recognized
text, alternative text or PCM is added to status JSON, logs, files or any MCP tool; alt text lives
only in the in-memory review overlay for at most 30 s.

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
