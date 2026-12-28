# WK15OBS2 experimental observation DB — report (2026-12-28 KST)

Scope: **synthetic, experimental, not production**. Every number below comes
from eSpeak-NG machine TTS (`ko` and `ko+whisper`) resampled with FFmpeg
`atempo`. It is a retrieval/replay diagnostic, not human whisper recognition
accuracy. No human speech, raw audio, private data, or external unverified data
was used or stored.

Artifacts: `rank15-observations-exp-v2.bin` (magic `WK15OBS2`, 3,061,566 bytes,
SHA256 `a7a5984ad3ef7c7374fb7a5e147b9a79d8381925071ee81816598f991d463f37`),
its manifest `rank15-observations-exp-v2.json`, and the outputs of
`rank15_expand.py evaluate`, `probe_parity.py`, `finals_crosscheck.py`
(`metrics.json`, `parity-probe.json`, `finals-crosscheck.json`).

## 1. Experiment

- Pinned original bank `WK15CAN2` (`rank15-public-syllables-v2.bin`, 619 labels
  / 4,770 observations, SHA256 `ab14ad06…a1ff`) and `WK15OBS1`
  (`rank15-observations-v1.bin`, SHA256 `a9c7ceaa…803f`) are **unchanged**;
  every run verifies their SHA256 and size and only reads them.
- Target gap: elementary grade-1 basic Hangul table = 19 initials x 21 vowels x
  {no coda + 7 representative codas ㄱ ㄴ ㄷ ㄹ ㅁ ㅂ ㅇ} = 3,192 syllables.
  `WK15CAN2` covers 555 of them (17.387%); the 2,637 missing syllables are the
  only labels generated here.
- Generator: npm `espeak-ng@1.0.2` WASM (package GPL-3.0-or-later, tarball
  SHA256 `01ba93df…bc05`; reports eSpeak NG 1.52-dev), voices `ko` (normal) and
  `ko+whisper` (whisper_variant), speed 160, pitch 50; FFmpeg
  `n9.0.2-17-g2a571b6068-20260930`; 16 kHz mono s16le; 200 ms zero padding each
  side once; pitch-preserving `atempo` 1, 1.5, 2, 3 (`2` then `1.5`), 4
  (`2` then `2`); exact rank15 sketch (same arithmetic as
  `experiments/pronunciation-rank15-subset/rank15_subset.py`).
- Result: 2,637 labels x 2 modes x 5 rates = **26,370 observations**, 25,070
  unique exact code objects, 10 observations per label. Synthesis: 5,274 tasks
  (2,637 x 2 voices), 4 workers, ~255 s wall, 0 errors.
- `WK15OBS2` is a separate experimental schema; new labels carry `canonical_id`
  0 (canonical IDs 1..897 untouched). The DB is not wired into any app path
  (`auto_accept = 0`); the app's Kotlin `MAX_LABELS = 897` is unchanged.

## 2. Integrity and parity

| check | result |
|---|---|
| original `WK15CAN2` SHA256 / size | `ab14ad06…a1ff`, 299,504 B, unchanged |
| original `WK15OBS1` SHA256 / size | `a9c7ceaa…803f`, 117,034 B, unchanged |
| rows / labels / objects | 26,370 / 2,637 / 25,070, 10 per label, 0 duplicate keys, all codes valid |
| NumPy sketch vs repository pure-Python port | 240/240 sequences identical |
| our normal vs packaged `WK15CAN2` normal rows (24 probe labels) | 94/94 exact |
| our whisper_variant vs packaged `WK15CAN2` whisper rows | 0/94 exact (mean per-position agreement 0.3172) |
| our normal vs shipped finals bundle normal rows (shared keys) | 7,911/7,911 exact |
| our whisper_variant vs shipped finals bundle whisper rows | 0/7,911 exact (same length 4,889/7,911) |
| `WK15OBS1` recomputed from its bytes (labels/observations/objects) | 399 / 962 / 894 — matches the manifest |

Interpretation: the `normal` mode reproduces the native eSpeak-NG 1.51 banks
byte-for-byte (same code sequences), so the recipe, sketch and `atempo` chain
are exact. The npm package reports 1.52-dev, and its `ko+whisper` sequences do
not match the packaged whisper rows at all; the whisper rows here are a **new
machine-whisper variant** from the WASM build, not a reproduction of the 1.51
whisper bank.

## 3. Coverage before -> after (WK15CAN2 + WK15OBS2)

| universe | before | after |
|---|---:|---:|
| all 11,172 modern Hangul syllables | 619 (5.541%) | 3,256 (29.144%) |
| elementary grade-1 basic table 3,192 | 555 (17.387%) | **3,192 (100.000%)** |
| 7 representative coda forms 2,793 | 156 (5.585%) | 2,793 (100.000%) |
| basic CV (no coda) 399 | 399 (100%) | 399 (100%) |

A separate shipped asset already covers all 10,773 final-bearing syllables
(2 modes x rates 1/1.5/3 = 64,638 links):
`android-appbot/app/src/main/assets/dictation-finals-experimental/finals-public-experimental-compact-v1.zip`
(SHA256 `4a2dea6a…ea5f`, 2,455,303 bytes). With WK15CAN2 + finals, synthetic
coverage of all 11,172 syllables is already complete; WK15OBS2 is the
WK15-schema, 5-rate, 2-mode companion for the 2,637 basic-table gaps.

## 4. Prefix collision buckets (distinct labels per first-k-code key)

| bank | prefix 1 | prefix 2 | prefix 3 | max labels/bucket |
|---|---:|---:|---:|---:|
| before, WK15CAN2 (619 labels / 4,770 obs) | 142 | 228 | 357 | 82 |
| WK15OBS2 only (2,637 labels / 26,370 obs) | 192 | 539 | 988 | 425 |
| combined (3,256 labels / 31,140 obs) | 230 | 618 | 1,136 | 545 |

The before row reproduces the values recorded in
`experiments/whisper-domain/RESEARCH-RECOVERY-2026-12-27.md` (142/228/357,
max 82). Combined exact duplicate observation keys: 1,672.

## 5. Same-bank replay (exact port of Kotlin `Rank15CandidateSearch`: top-24 label
shortlist by 8-point Hamming, then 24-point ±4-band weighted Hamming DTW)

| query set | queries | exact key | shortlist contains truth | top-1 strict | top-5 strict | overflow |
|---|---:|---:|---:|---:|---:|---:|
| original WK15CAN2 observations | 4,770 | 4,770 (100%) | 4,769 (99.979%) | 4,225 (88.574%) | 4,769 (99.979%) | 1 |
| combined gallery observations | 31,140 | 31,140 (100%) | 31,038 (99.672%) | 27,763 (89.155%) | 31,038 (99.672%) | 102 |
| WK15OBS2 queries in combined gallery | 26,370 | — | 26,281 (99.662%) | 23,657 (89.712%) | 26,281 (99.662%) | 89 |

"strict" rejects ties: a query counts as top-1 only when no other label has a
distance <= the truth distance (aliases/collisions make strict < 100%).
The original-bank replay ratio (88.57%) matches the 227/256 = 88.67% recorded
for a 256-query sample in the recovery note.

## 6. Holdout splits (shortlist, denominator = all queries of the split)

| split | queries | truth in shortlist | top-1 strict | top-5 strict | overflow |
|---|---:|---:|---:|---:|---:|
| H1 speed: gallery rate 1 (both modes) -> query rates 1.5/2/3/4 | 24,628 | 14,610 (59.323%) | 9,010 (**36.584%**) | 13,764 (**55.888%**) | 240 |
| H2 mode: gallery normal all rates -> query whisper all rates | 15,570 | 3,312 (21.272%) | 277 (1.779%) | 1,142 (7.335%) | 799 |
| H2r mode reverse: gallery whisper -> query normal | 15,570 | 2,552 (16.390%) | 321 (2.062%) | 949 (6.095%) | 159 |
| H3 dual: gallery normal rate 1 -> query other 9 conditions | 27,884 | 10,108 (36.250%) | 3,900 (13.987%) | 7,942 (28.482%) | 779 |
| H4 WK15OBS2-only speed: gallery rate 1 (both modes) | 21,096 | 13,053 (61.874%) | 8,473 (**40.164%**) | 12,430 (**58.921%**) | 175 |

H1 by rate (top-1 / top-5): 1.5x 50.123% / 70.823% (6,512 queries); 2x 44.760%
/ 67.011% (5,802); 3x 26.551% / 41.677% (6,512); 4x 24.474% / 43.950% (5,802).
H1 by mode: normal 30.234% / 58.096% (12,314); whisper_variant 42.935% /
53.679% (12,314). H4 by mode: normal 34.310% / 61.945%; whisper_variant
46.018% / 55.897% (10,548 each).

Exhaustive nearest label (no shortlist; deterministic sample of 200, seed
20261228):

| split | top-1 | top-5 | mean rank | median |
|---|---:|---:|---:|---:|
| H1 speed | 45.0% (90/200) | 84.0% (168/200) | 12.125 | 1 |
| H2 normal -> whisper | 1.5% (3/200) | 7.5% (15/200) | 381.775 | 128 |
| H2r whisper -> normal | 3.0% (6/200) | 7.5% (15/200) | 610.675 | 323 |
| H3 dual | 18.5% (37/200) | 35.5% (71/200) | 310.165 | 15 |
| H4 WK15OBS2-only speed | 51.5% (103/200) | 83.5% (167/200) | 3.430 | 1 |

Shortlist vs exhaustive truth-distance agreement on a 120-query sample: 120/120.

## 7. Limits and counterexamples

1. **Synthetic only.** eSpeak machine whisper is not a human whisper; the
   journal's existing human-voice check was Top-1/Top-5 0/4. These are
   retrieval diagnostics, not recognition rates.
2. **Whisper generation mismatch.** npm `espeak-ng@1.0.2` WASM reports 1.52-dev
   and its `ko+whisper` codes match the packaged 1.51 whisper rows 0/94 and
   0/7,911. Byte parity for whisper needs the native eSpeak-NG 1.51 + FFmpeg
   6.1.1 runner (`pronunciation-rank15-subset.yml` ubuntu-24.04 recipe).
3. **Mode non-transfer.** Searching normal<->whisper in a mixed gallery is close
   to random (top-1 ~1.8-2.1%; exhaustive sample 1.5%/3.0%, mean rank 382/611).
   A single mixed-mode gallery is rejected by this measurement.
4. **Speed holdout is weak.** Gallery at 1x only, queries at 1.5-4x: shortlist
   top-1 36.6% (exhaustive 45.0%), 4x top-1 24.5%. Relative-speed degradation is
   a real counterexample.
5. **Shortlist loss.** The top-24 label shortlist drops the truth for 40.7%
   (H1), 78.7% (H2) and 63.8% (H3) of queries. The existing Kotlin class also
   caps at `MAX_LABELS = 897`, so a 3,256-label gallery cannot be loaded by it
   without a separate code change.
6. **Ties/aliases** (1,672 duplicate keys combined) are why strict replay top-1
   is below 100%.
7. **WK15OBS1 generation parity unverified**: its manifest names the same npm
   tarball, but the recipe here did not reproduce its `가` rows; its internals
   were re-verified from the bytes only.
8. **FFmpeg version**: runner uses 6.1.1, this run used n9.0.2; normal output
   matched the packaged banks 100%, so no effect was observed in this range.

## 8. Next steps

1. Native 1.51 runner to regenerate whisper rows for byte parity.
2. Mode-conditioned / mode-separated galleries (reject a single mixed gallery).
3. Shortlist redesign for 3,256+ labels (top-k, multi-key / band / prefix
   relaxation, reranking) and re-checking `MAX_LABELS` and overflow limits.
4. A licensed, transcription-verified Korean human whisper panel before any
   recognition-rate claim.
5. Only if the retrieval measurements justify it, a separate experimental app
   read path with its own asset/SHA (currently unwired).
