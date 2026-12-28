# Rank15 round-2 experiments — report (2026-12-28 KST)

Synthetic-only, experimental. All numbers are eSpeak-NG machine-TTS retrieval
diagnostics over the pinned `WK15CAN2` bank plus the experimental `WK15OBS2` DB;
they are **not** human whisper recognition accuracy. Latencies are host
numpy/python measurements (single process, 4-core container), not Android
device timing.

Inputs: `rank15-observations-exp-v2.bin` (WK15OBS2, SHA256 `a7a5984a…f37`),
`android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin`
(WK15CAN2, SHA256 `ab14ad06…a1ff`, read-only, SHA-checked every run).
Combined: 3,256 labels (619 bank + 2,637 exp), 31,140 observations (4,770 bank
+ 26,370 exp). Output: `round2-metrics.json` (parts A, B1–B3, C1–C2), script
`rank15_round2.py`. Seed 20261228 everywhere.

> **What "held-out" means here**: the queries are other speeds of the same synthetic voice and the same
> syllables as the gallery. It is a speed split, not new speakers or new recordings.

## 0. Baseline (round 1, `metrics.json`)

- H1 speed holdout, mixed-mode gallery (rate 1 both modes, 6,512 obs), queries
  rates 1.5/2/3/4 both modes (24,628): shortlist (8-point sampled Hamming,
  top-24, cap 40) recall 59.323%, **top-1 36.584% / top-5 55.888%**.
- H4 WK15OBS2-only speed holdout (21,096 queries): recall 61.874%,
  **40.164% / 58.921%**.
- H2 normal→whisper 1.779% / 7.335% (15,570); H2r 2.062% / 6.095%; H3 dual
  13.987% / 28.482% (27,884).
- Exhaustive nearest label (no shortlist, sample 200): H1 45.0% / 84.0%,
  H4 51.5% / 83.5%.
- Reproduction check in part A: the round-1 rule on the mixed gallery gives
  exactly queries 24,628, recall 14,610, top-1 9,010, top-5 13,764,
  overflow 240 (`reproduction_check_h1_mixed_round1_rule.matches_round1 = true`).

"strict" top-1/top-5 reject ties (a query counts only when no other label is at
or closer than the truth distance). All percentages use all queries of the
stated denominator; overflow and shortlist misses count as failures.

## 1. Lever 1 — mode-separated galleries

Gallery = rate 1 observations of the query's own mode only (3,256 labels x 1
obs, i.e. half the round-1 mixed gallery); queries unchanged (same 24,628 H1 /
21,096 H4 queries, baseline shortlist h8 top-24 cap 40).

| split | round-1 mixed gallery | mode-separated gallery | delta top-1 / top-5 |
|---|---:|---:|---:|
| H1 speed (24,628) | 36.584% / 55.888% (recall 59.323, ov 240) | **37.250% / 56.899%** (recall 60.415, ov 155) | +0.67 / +1.01 pp |
| H4 exp-only speed (21,096) | 40.164% / 58.921% (recall 61.874, ov 175) | **40.809% / 59.845%** (recall 62.822, ov 132) | +0.65 / +0.92 pp |

H1 by mode (mode-separated): normal 30.283% / 58.283% (12,314, recall 64.195);
whisper_variant 44.218% / 55.514% (12,314, recall 56.635). Normal equals the
round-1 normal numbers because cross-mode matches never entered the mixed
shortlist; whisper gains +1.28 pp top-1 over mixed.

H1 by rate (mode-separated, baseline shortlist): 1.5x 50.829% / 71.791%
(6,512); 2x 45.364% / 67.977% (5,802); 3x 27.150% / 42.598% (6,512); 4x
25.233% / 45.157% (5,802).
H4 by rate: 1.5x 54.096% / 73.227%; 2x 50.228% / 72.089%; 3x 29.181% / 44.217%;
4x 29.731% / 49.848% (5,274 each).

Exhaustive nearest label, mode-separated gallery (sample 200 per mode, fine
dtw24 over all 3,256 gallery labels):

| split | top-1 | top-5 | mean rank | median |
|---|---:|---:|---:|---:|
| H1 normal | 37.5% (75/200) | 71.0% (142/200) | 6.42 | 2 |
| H1 whisper_variant | 60.0% (120/200) | 90.5% (181/200) | 3.46 | 1 |
| H4 normal | 43.5% (87/200) | 81.5% (163/200) | 4.97 | 1 |
| H4 whisper_variant | 67.5% (135/200) | 91.5% (183/200) | 2.15 | 1 |

Combined H1 mode-separated exhaustive sample (400): 48.75% / 80.75% (round-1
mixed sample 200: 45.0% / 84.0% — different draw, n=200, within noise).
Mode separation is cheap and never hurts; by itself it is a small gain (+0.7 pp
top-1). The bigger win is in lever 2.

## 2. Lever 2 — shortlist redesign (H1 mode-separated, 24,628 queries)

Coarse score per label = min over its rate-1 observation. Selected labels =
k smallest coarse scores (ties included); `cap` = overflow limit (a query over
cap is an overflow miss). Fine = 24-point ±4 band weighted Hamming DTW over
the selected labels' observations. `h8` = round-1 8-point sampled Hamming sum;
`mk3` = min over three phase-shifted 8-point samples; `hamm32` = 32-point
sampled Hamming sum; `dtw12` = 12-point ±3 band DTW.

| config | recall | top-1 | top-5 | overflow | avg cand | coarse ms | fine ms | total ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| h8 k24 cap40 (round-1 rule) | 60.415% | 37.250% | 56.899% | 155 | 28.4 | 0.124 | 1.518 | 1.64 |
| h8 k48 cap96 | 71.175% | 40.694% | 64.841% | 0 | 55.7 | 0.124 | 1.518 | 1.64 |
| h8 k96 cap192 | 80.620% | 43.442% | 71.114% | 0 | 109.6 | 0.124 | 1.518 | 1.64 |
| h8 k192 cap384 | 88.444% | 45.635% | 75.735% | 0 | 215.4 | 0.124 | 1.518 | 1.64 |
| mk3 k24 cap48 | 68.597% | 40.933% | 64.134% | 15 | 28.6 | 0.354 | 1.294 | 1.65 |
| mk3 k48 cap96 | 78.821% | 43.828% | 70.826% | 0 | 56.0 | 0.354 | 1.294 | 1.65 |
| hamm32 k24 cap48 | 81.627% | 46.053% | 74.631% | 0 | 25.2 | 0.240 | 1.504 | 1.75 |
| hamm32 k48 cap96 | 88.822% | 47.068% | 78.013% | 0 | 50.2 | 0.240 | 1.504 | 1.75 |
| **hamm32 k96 cap192** | **93.991%** | **47.596%** | **79.860%** | 0 | 99.9 | 0.240 | 1.504 | 1.75 |
| hamm32 k192 cap384 | 97.166% | 47.767% | 80.632% | 0 | 198.8 | 0.240 | 1.504 | 1.75 |
| dtw12 k24 cap48 | 79.856% | 44.831% | 72.787% | 0 | 25.9 | 1.611 | 1.498 | 3.11 |
| dtw12 k48 cap96 | 88.257% | 46.382% | 76.953% | 0 | 51.4 | 1.611 | 1.498 | 3.11 |
| dtw12 k96 cap192 | 94.291% | 47.422% | 79.739% | 0 | 101.8 | 1.611 | 1.498 | 3.11 |
| dtw12 k192 cap384 | 97.726% | 47.909% | 80.810% | 0 | 201.8 | 1.611 | 1.498 | 3.11 |
| two-stage: hamm32 256 → dtw12 48 → fine | 90.080% | 46.865% | 78.151% | 0 | — | 0.267+0.595 | 1.226 | 2.09 |

- The round-1 shortlist lost 40.7% of truths; **hamm32 k96** (sampling 32 points
  instead of 8) recovers recall to 93.991% and lifts strict top-1 by **+10.35 pp**
  (37.250% → 47.596%) and top-5 by **+22.96 pp** (56.899% → 79.860%) at about the
  same host cost as the baseline (1.75 vs 1.64 ms/query; the fine 24-point DTW
  dominates both). k192 reaches 97.166% recall and 47.767% / 80.632%, close to
  the exhaustive ceiling (48.75% / 80.75% on the 400-query sample).
- 12-point DTW coarse reaches the same accuracy (47.909% / 80.810% at k192) but
  costs 3.11 ms/query (1.611 ms coarse alone vs 0.240 ms for hamm32) — no gain
  over hamm32 for 7–8× the coarse cost.
- The middle dtw12 rerank stage does not beat simply taking hamm32 k48 directly
  (46.865% vs 47.068% top-1 at 2.09 vs 1.75 ms) — dropped.
- Ranking by the coarse score alone (dtw12 only) is 20.952% / 48.534%: the fine
  dtw24 stage is essential (+27 pp).
- Per-mode, hamm32 k96: normal 34.944% / 74.915% (recall 95.054); whisper
  60.248% / 84.806% (recall 92.927). hamm32 k192: normal 34.822% / 75.028%;
  whisper 60.711% / 86.235%.
- Per-rate, hamm32 k96: 1.5x 60.473% / 90.126%; 2x 53.999% / 87.332%; 3x
  42.245% / 73.910%; 4x 32.747% / 67.546%.

### 2.1 Prefix / Hamming-band bucket candidates (rejected)

Candidate sets from exact bucket maps (first-k-code prefix, last code, first
code within Hamming distance ≤ h over the 6,720 valid 15-bit codes). Recall and
candidate counts over all 24,628 queries; top-1/top-5 over a deterministic
2,000-query sample (1,000 per mode) with the same fine dtw24 over candidates.

| method | recall | avg candidates | p95 cand | sample top-1 | sample top-5 |
|---|---:|---:|---:|---:|---:|
| prefix1 exact | 32.954% | 101.8 | 535 | 19.85% | 30.90% |
| prefix2 exact | 26.052% | 70.1 | 507 | 17.10% | 25.00% |
| prefix3 exact | 12.790% | 13.9 | 162 | 9.85% | 12.95% |
| last code exact | 18.243% | 71.9 | 280 | 14.00% | 17.65% |
| first code Hamming ≤ 1 | 34.453% | 112.0 | 535 | 20.65% | 32.05% |
| first code Hamming ≤ 2 | 47.612% | 187.8 | 630 | 28.10% | 44.45% |
| first code Hamming ≤ 4 | 64.532% | 439.7 | 1079 | 35.75% | 57.00% |

All bucket/prefix-relaxation variants are far below hamm32 k96 (93.99% recall,
47.60% / 79.86%) at comparable or larger candidate counts → rejected.

## 3. Lever 3 — multi-rate gallery templates

Mode-separated galleries (each mode its own), shortlist fixed at hamm32 k96
cap192 for every template; queries = held-out rates only. Gallery size is
observations across both modes; the baseline G{1} is 6,512 obs (×1.0).
Because templates hold out different rate subsets, the apples-to-apples
comparison is **per held-out speed** (same query denominator per rate:
1.5x and 3x = 6,512 queries, 2x and 4x = 5,802 queries, both modes).

Baseline G{1} (gallery 1.0x only, 24,628 held-out queries): recall 93.991%,
**47.596% / 79.860%** overall; by held-out speed: 1.5x 60.473% / 90.126%,
2x 53.999% / 87.332%, 3x 42.245% / 73.910%, 4x 32.747% / 67.546%.

Per held-out speed (top-1 / top-5; gain vs G{1} on the same queries):

| held-out speed | G{1} baseline | G{1,2} (×1.89) | G{1,1.5,3} (×3.00) | G{1,2,4} (×2.78) | G{1,3} (×2.00) | LOSO: other 4 speeds (×3.78–3.89) |
|---|---|---|---|---|---|---|
| 1.5x (6,512) | 60.473 / 90.126 | **63.821 / 93.228** (+3.35/+3.10) | in gallery | 63.483 / 92.736 (+3.01/+2.61) | 62.930 / 93.013 (+2.46/+2.89) | **64.819 / 94.211** (+4.35/+4.08) |
| 2x (5,802) | 53.999 / 87.332 | in gallery | 75.215 / 97.311 (+21.22/+9.98) | in gallery | 75.560 / 97.036 (+21.56/+9.70) | **76.094 / 97.587** (+22.09/+10.26) |
| 3x (6,512) | 42.245 / 73.910 | 71.437 / 94.579 (+29.19/+20.67) | in gallery | 70.193 / 94.472 (+27.95/+20.56) | in gallery | 70.516 / 95.931 (+28.27/+22.02) |
| 4x (5,802) | 32.747 / 67.546 | **58.187 / 89.969** (+25.44/+22.42) | 50.845 / 85.539 (+18.10/+17.99) | in gallery | 50.500 / 85.350 (+17.75/+17.80) | **59.393 / 90.710** (+26.65/+23.16) |

Template totals (different held-out query sets — not compared to each other):

| template | gallery rates | gallery obs (×G1) | queries | recall | top-1 | top-5 | total ms/q |
|---|---|---:|---:|---:|---:|---:|---:|
| G{1} baseline | 1 | 6,512 (1.00) | 24,628 | 93.991% | 47.596% | 79.860% | 1.57 |
| G{1,2} | 1,2 | 12,314 (1.89) | 18,826 | 98.911% | 64.719% | 92.691% | 1.87 |
| G{1,1.5,3} | 1,1.5,3 | 19,536 (3.00) | 11,604 | 99.621% | 63.030% | 91.425% | 2.35 |
| G{1,2,4} | 1,2,4 | 18,116 (2.78) | 13,024 | 99.040% | 66.838% | 93.604% | 2.26 |
| G{1,3} | 1,3 | 13,024 (2.00) | 18,116 | 99.409% | 62.994% | 91.847% | 1.91 |
| LOSO hold 1.5 | 1,2,3,4 | 24,628 (3.78) | 6,512 | 99.939% | 64.819% | 94.211% | 2.64 |
| LOSO hold 2 | 1,1.5,3,4 | 25,338 (3.89) | 5,802 | 100.000% | 76.094% | 97.587% | 2.68 |
| LOSO hold 3 | 1,1.5,2,4 | 24,628 (3.78) | 6,512 | 99.524% | 70.516% | 95.931% | 2.65 |
| LOSO hold 4 | 1,1.5,2,3 | 25,338 (3.89) | 5,802 | 99.707% | 59.393% | 90.710% | 2.69 |

Same-query comparison against G{1} restricted to the template's held-out rates:
G{1,2} 64.719% vs 45.623% top-1 (+19.10 pp) on 18,826 queries; G{1,1.5,3}
63.030% vs 43.373% (+19.66); G{1,2,4} 66.838% vs 51.359% (+15.48); G{1,3}
62.994% vs 49.520% (+13.47).

Observations:
- Adding rate 2.0x to the gallery is the dominant, cheapest fix: **G{1,2}**
  (1.89× gallery) captures nearly the full gain of the 4-speed LOSO gallery
  (×3.78–3.89) on held-out 1.5x / 3x / 4x (63.8 vs 64.8; 71.4 vs 70.5; 58.2 vs
  59.4 top-1). Adding 4.0x on top of {1,2} (G{1,2,4}) does not help held-out
  1.5x/3x (63.5 vs 63.8; 70.2 vs 71.4) while costing +48% obs.
- Rate 4.0x queries need a gallery rate near 2x: G{1,1.5,3} gives only 50.8%
  top-1 on 4x vs 58.2% for G{1,2} and 59.4% for LOSO.
- Held-out 2x is the easiest when other speeds surround it: 75–76% top-1
  (G{1,1.5,3}, G{1,3}, LOSO) vs 54.0% from G{1}.
- Held-out 1.5x gains the least (2.5–4.4 pp) — a 1.5x query is already close
  to the 1.0x template.
- Mode split under G{1,2}: normal 49.612% / 89.111%; whisper 79.826% / 96.271%.

## 4. Native eSpeak-NG 1.51 parity — feasibility check

Not possible in this environment. Checked: no C/C++ toolchain (`gcc`, `cc`,
`g++`, `make`, `cmake`, `autoconf` absent), non-root uid 1000, apt has no
sources/lists (`/etc/apt/sources.list*` absent, `/var/lib/apt/lists` missing),
`archive.ubuntu.com` returns HTTP 403 through the forward proxy. The GitHub
espeak-ng 1.51 release ships only source `espeak-ng-1.51.tar.gz` (needs a
compiler), two Windows MSI files, and an Android APK — no Linux x86_64 binary.
The npm package (`espeak-ng@1.0.2`, WASM) reports 1.52-dev and is already known
to mismatch the bank's whisper rows (0/94, 0/7,911).
What is needed: an Ubuntu 24.04 machine (or GitHub Actions `ubuntu-24.04`
runner) with `espeak-ng=1.51+dfsg-*` and `ffmpeg=7:6.1.1*` from apt, as in
`.github/workflows/pronunciation-rank15-subset.yml`, to regenerate the 2,637
syllables × 2 modes × 5 rates for byte parity on the whisper rows.

## 5. Limits and counterexamples

1. Synthetic only: eSpeak machine whisper is not human whisper; there is still
   no licensed transcription-verified Korean human-whisper panel. No recognition
   rate is claimed.
2. The whisper rows of WK15OBS2 come from the 1.52-dev WASM build, not native
   1.51; cross-generator parity is 0%.
3. Round-1's cross-mode result stands: H2 normal→whisper 1.779% / 7.335%. Mode
   separation only works if the mode is known or estimated; a wrong mode choice
   fails at that rate.
4. Exhaustive ceiling on the mode-separated H1 gallery is 48.75% top-1 /
   80.75% top-5 (sample 400). Search is no longer the bottleneck for top-1 —
   the fine scoring itself is.
5. Speed 4x is still the weakest (59.4% top-1 even with a 4-speed LOSO gallery;
   normal-mode 4x 44.1%). Normal mode is much weaker than whisper (34.9% vs
   60.2% top-1 under hamm32 k96).
6. Latencies are a host Python/numpy port on a shared 4-core container; no
   Android device timing, no Kotlin implementation of the new shortlist exists.
   The app's `Rank15CandidateSearch` (`MAX_LABELS = 897`, top-24) cannot load a
   3,256-label gallery as-is.
7. Multi-rate galleries multiply storage: G{1,2} is 1.89× the G{1} observations
   (12,314 vs 6,512 obs); 3,256 labels × 2 modes × 2 rates is 12,314 rows in
   the WK15OBS2-style schema.
8. Template totals use different held-out query sets; only the per-speed table
   is apples-to-apples across templates.

## 6. Next bottlenecks

1. Fine scoring: richer DTW (more sampled points than 24, wider band, weighted
   band ranks, onset alignment, per-mode parameters, multiple observations per
   label vote) — the ceiling is the fine score now.
2. Shortlist is cheap to keep at hamm32 top-96/192; the next step is an
   implementation design for the Kotlin search (array-based top-k, configurable
   `MAX_LABELS`) and its device latency.
3. Recommended gallery template if storage is limited: rates {1.0, 2.0}
   (1.89×). If storage allows, LOSO-style multi-rate gives a few more points on
   held-out 4x (59.4% vs 58.2%).
4. Native 1.51 runner for whisper byte parity; licensed Korean human whisper
   panel before any recognition claim.

## 7. Reproduction

```sh
cd experiments/rank15-expansion
python3 rank15_round2.py                      # usage, exit 0
python3 rank15_round2.py part-a  --sdk ../..  # ~110 s
python3 rank15_round2.py part-b1 --sdk ../..  # ~130 s
python3 rank15_round2.py part-b2 --sdk ../..  # ~130 s
python3 rank15_round2.py part-b3 --sdk ../..  # ~15 s
python3 rank15_round2.py part-c1 --sdk ../..  # ~140 s
python3 rank15_round2.py part-c2 --sdk ../..  # ~115 s
python3 rank15_round2.py merge --parts round2-partA.json round2-partB1.json round2-partB2.json \
  round2-partB3.json round2-partC1.json round2-partC2.json --out round2-metrics.json
```
(`--sdk` points at a checkout of this repository; requires numpy. Part files are
written next to the script unless `--out` is given.)
