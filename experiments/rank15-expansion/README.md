# Rank15 whisper-token experimental expansion (WK15OBS2)

Synthetic-only, separate experimental observation DB for the elementary grade-1
basic Hangul table gap in the pinned public `WK15CAN2` bank.

- Pinned original bank is **read-only and byte-unchanged**:
  `android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin`
  SHA256 `ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff` (299,504 bytes).
- The new file is a separate experimental asset, not wired into the app:
  `rank15-observations-exp-v2.bin` (magic `WK15OBS2`, 3,061,566 bytes,
  SHA256 `a7a5984ad3ef7c7374fb7a5e147b9a79d8381925071ee81816598f991d463f37`),
  with `rank15-observations-exp-v2.sqlite` and `rank15-observations-exp-v2.json`.
- No raw audio, human speech, private data, or external/unverified data is stored.
  Only generated 16-bit rank15 code sequences, SHA256 digests and rate metadata.
- `auto_accept = 0`; candidates are review-only; not recognition accuracy.

## What is in the gap

Coverage audit of `WK15CAN2` (619 labels / 4,770 observations) against the
11,172 modern Hangul syllables and the elementary grade-1 basic table
(19 initials x 21 vowels x {no coda + 7 representative codas ㄱ ㄴ ㄷ ㄹ ㅁ ㅂ ㅇ} = 3,192):

| universe | before | after (WK15CAN2 + WK15OBS2) |
|---|---|---|
| all 11,172 modern syllables | 619 (5.541%) | 3,256 (29.144%) |
| elementary basic table 3,192 | 555 (17.387%) | 3,192 (100.000%) |
| 7 representative coda forms 2,793 | 156 (5.585%) | 2,793 (100.000%) |
| basic CV (no coda) 399 | 399 (100.000%) | 399 (100.000%) |

The 2,637 missing basic-table syllables are the only labels generated here.
All 27 codas are additionally present in a separate existing asset
(`android-appbot/app/src/main/assets/dictation-finals-experimental/finals-public-experimental-compact-v1.zip`,
10,773 final-bearing labels x 2 modes x 3 rates = 64,638 links); see
`finals-crosscheck.json`. `WK15OBS2` is the WK15-schema, 5-rate x 2-mode
experimental companion for the 2,637 basic-table gaps.

## Files

| file | purpose |
|---|---|
| `rank15_expand.py` | main CLI: `audit`, `synth`, `build`, `evaluate` (no args -> usage) |
| `rank15_core.py` | exact rank15 sketch port (NumPy), WK15CAN2 / WK15OBS1 / WK15OBS2 parsers, Kotlin `Rank15CandidateSearch` port |
| `espeak_wasm.mjs` | single-utterance eSpeak-NG WASM synthesizer (npm espeak-ng@1.0.2, GPL-3.0-or-later); WAV to stdout, no files |
| `probe_parity.py` | regenerates 24 already-covered labels; NumPy vs pure-Python port; our sequence vs bank sequence -> `parity-probe.json` |
| `finals_crosscheck.py` | cross-check vs the shipped separate finals bundle + combined coverage -> `finals-crosscheck.json` |
| `coverage-audit.json` | gap audit output (missing list included) |
| `rank15-observations-exp-v2.bin` | experimental DB, WK15OBS2 (2,637 labels, 26,370 observations, 25,070 code objects) |
| `rank15-observations-exp-v2.sqlite` | same rows with full provenance (base PCM SHA, derived PCM SHA, samples, rank15 blob/SHA, rate) |
| `rank15-observations-exp-v2.json` | manifest (SHA256, size, counts, generator, scope, policies) |
| `metrics.json` | integrity/parity, coverage, collision buckets, replay, holdout splits, comparisons |
| `parity-probe.json`, `finals-crosscheck.json` | outputs of the two probes |
| `REPORT.md` | English experiment report: design, tables (denominators included), limits |

Not committed (large, or regenerable from the scripts above):
`rank15-observations-exp-v2.sqlite` (14,024,704 bytes, SHA256
`8048e450414c67d9d4e7510f08e0ebd7eedac6ff385e202426b3c7ffa445509b`; the same
rows plus provenance, rebuilt by `build`), `work/synth-work.sqlite` (resumable
synthesis table), and `node_modules/` (`npm install` from `package-lock.json`).
The `.bin` is committed because it is the 3.0 MB asset the metrics are computed
from; the `.sqlite` is a 14 MB duplicate of the same rows and stays out of git.

## Generator recipe (same as the repository research port)

- npm `espeak-ng@1.0.2` (WASM; reports eSpeak NG 1.52-dev), tarball SHA256
  `01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05`
  (= the `generator_archive_sha256` in `rank15-observations-v1.json`)
- voices: `normal` = `ko`, `whisper_variant` = `ko+whisper`; speed 160, pitch 50
- FFmpeg `n9.0.2-17-g2a571b6068-20260930`: WAV -> 16 kHz mono s16le PCM
- pad 200 ms zeros each side once; pitch-preserving `atempo` rates
  1, 1.5, 2, 3, 4 (`1.5=atempo=1.5`, `2=atempo=2`, `3=atempo=2,atempo=1.5`, `4=atempo=2,atempo=2`)
- rank15 sketch: 512-sample Hann frame (`0.5-0.5*cos(2*pi*i/511)`), hop 160,
  at most 128 decimated frames, power floor `512*1e-6`, 8 bands with edges
  `(70,1021,1397,1699,2647,3557,4919,7507,11197)` Hz, top-5 band indices packed
  as five 3-bit digits into a little-endian u16 (bits 14..0, strongest first).

## WK15OBS2 format (little endian)

```
magic 8s  "WK15OBS2"
u16       object count (unique exact rank15 sequences, first-use order)
u16       row count
objects:  u8 code count (1..128), code count * u16 rank15 codes
rows:     u32 ordinal (1-based)
          u16 codepoint (Hangul syllable)
          u16 canonical_id (0 for every new label; IDs 1..897 untouched)
          u16 object_index
          u8  mode (0 normal, 1 whisper_variant)
          u8  rate_index (0..4 -> 1, 1.5, 2, 3, 4)
          u8  outcome (0 = reference_candidate)
          u8  reserved (0)
          f64 requested_rate (nominal multiplier 1, 1.5, 2, 3, 4)
          f64 observed_rate (base_samples / derived_samples)
          32-byte SHA256 of the derived 16 kHz PCM (PCM itself is not stored)
```

Rows are sorted by (codepoint, mode, rate). Every row has 10 observations per
label (2 modes x 5 rates). Each code has five distinct 3-bit digits (0..7).

## Reproduction

Run from the repository root (the `--sdk` argument points at a checkout of this
repository; `NODE`/`FFMPEG` env vars override the `node`/`ffmpeg` on PATH):

```sh
cd experiments/rank15-expansion
npm ci                                   # npm espeak-ng@1.0.2 (package-lock.json)
python3 rank15_expand.py                 # usage
python3 rank15_expand.py audit    --sdk ../..
python3 rank15_expand.py synth    --sdk ../.. --workers 4 --time-budget 240
python3 rank15_expand.py build    --sdk ../..
python3 rank15_expand.py evaluate --sdk ../..
python3 probe_parity.py ../.. 24
python3 finals_crosscheck.py ../..
```

`synth` is resumable: rerun the same command until it prints `SYNTH_COMPLETE`.
The measured synthesis used 4 workers: 5,274 tasks (2,637 x 2 modes) completed
in ~255 s wall time with 0 errors.

## Integrity checks (all measured, see metrics.json)

- original WK15CAN2 SHA256 unchanged; original WK15OBS1 SHA256 unchanged;
  `verify_apk.py` self-test passes on the committed assets.
- 26,370 rows, 2,637 labels, 10 observations per label, no duplicate keys,
  all codes valid, objects == distinct row sequences (25,070).
- NumPy sketch == repository pure-Python port: 240/240 sequences.
- Our `normal` sequences == packaged WK15CAN2 normal rows: 94/94 exact
  (all 24 probe labels x available normal rates); `whisper_variant`: 0/94 exact
  (mean per-position code agreement 0.3172) because the packaged bank's whisper
  rows came from native eSpeak-NG 1.51 while npm 1.0.2 WASM reports 1.52-dev.
- Our `normal` sequences == separate finals bundle normal rows: 7,911/7,911
  exact (2,637 labels x rates 1/1.5/3); `whisper_variant`: 0/7,911 exact
  (same length 4,889/7,911).

## Scope limits

Synthetic machine TTS only (eSpeak machine whisper is not a human whisper).
Metrics are retrieval/replay diagnostics, not recognition rates. The 15-bit
band-rank sketch does not transfer across normal vs machine-whisper modes
(condition holdout top-1 strict ~1.8-2.1%). The existing Kotlin
`Rank15CandidateSearch` is capped at `MAX_LABELS = 897`, so a 3,256-label
gallery cannot be loaded by that class without a separate code change; the
experimental DB is not wired to any app path.

## Round-2 experiments (2026-12-28)

`rank15_round2.py` + `round2-metrics.json` + `ROUND2-REPORT.md` measure three
levers over the same combined gallery (WK15CAN2 + WK15OBS2, 3,256 labels /
31,140 observations, seed 20261228; round-1 mixed-gallery rule reproduced
exactly as a check):

1. **Mode-separated galleries** (rate-1 gallery of the query's own mode):
   H1 36.584%/55.888% -> 37.250%/56.899% (24,628 queries); H4 40.164%/58.921%
   -> 40.809%/59.845% (21,096). Exhaustive sample (400): 48.75%/80.75%.
2. **Shortlist redesign**: 32-point sampled Hamming (`hamm32`) with top-96
   labels lifts H1 to **47.596%/79.860%** (recall 93.991%) at 1.75 ms/query
   host time vs 37.250%/56.899% for the round-1 top-24 rule; k192 47.767%/
   80.632%. 12-point DTW coarse is equal but 3.11 ms/query; middle DTW rerank
   does not help; prefix / Hamming-band bucket candidates are far worse.
3. **Multi-rate gallery templates**: gallery {1.0, 2.0} (1.89x observations)
   gives 63.821%/71.437%/58.187% top-1 on held-out 1.5x/3x/4x vs
   60.473%/42.245%/32.747% from {1.0} alone; leave-one-speed-out (other 4
   rates, 3.78-3.89x) adds little over {1.0, 2.0} for those speeds
   (64.819%/70.516%/59.393%).

Synthetic-only; latencies are a host numpy/python port, not device timing.
Native eSpeak-NG 1.51 parity (for whisper byte parity) is not possible in the
build container (no compiler, no apt sources, no Linux 1.51 binary); it needs
an ubuntu-24.04 runner with `espeak-ng=1.51+dfsg-*` + `ffmpeg=7:6.1.1*` as in
`.github/workflows/pronunciation-rank15-subset.yml`.

Reproduction (run from `experiments/rank15-expansion`, requires numpy):

```sh
python3 rank15_round2.py part-a  --sdk ../..
python3 rank15_round2.py part-b1 --sdk ../..
python3 rank15_round2.py part-b2 --sdk ../..
python3 rank15_round2.py part-b3 --sdk ../..
python3 rank15_round2.py part-c1 --sdk ../..
python3 rank15_round2.py part-c2 --sdk ../..
python3 rank15_round2.py merge --parts round2-partA.json round2-partB1.json round2-partB2.json \
  round2-partB3.json round2-partC1.json round2-partC2.json --out round2-metrics.json
```
