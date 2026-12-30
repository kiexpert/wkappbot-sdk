# Rank15 shared main pool DB — schema (rank15-pool-v1)

Database file: `main_pool.sqlite` (this directory; published as the GitHub Release asset
`main_pool.sqlite.gz` in tag `rank15-main-pool-v1-20261230`:
<https://github.com/kiexpert/wkappbot-sdk/releases/tag/rank15-main-pool-v1-20261230>).
SQLite, **WAL**:
`PRAGMA journal_mode=WAL; PRAGMA busy_timeout=15000;` — parallel-safe for ko/en tasks.
Transport: `main_pool.sqlite.gz` (28,335,015 B, sha256
`0489e9e94a60249fba4ac0e39f9cd90e6d925fee6fac6013dcc969ab51490c12`) → decompressed
`main_pool.sqlite` (102,875,136 B, sha256
`f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc`).

- One table `tokens` (+ `pool_meta`). Language is a column (`lang`), not a separate file.
- **No pruning / clustering / representative selection / deletion below 1,000,000 rows.**
  The only de-duplication allowed is the `sha256 UNIQUE` idempotent key
  (`INSERT OR IGNORE`).
- Release originals (`rank15-public-syllables-v2.bin`, `WK15OBS2`) are read-only;
  only copies live here.
- Tag rule (user steering):
  - clean  → `noise='clean'` and `tags` JSON includes `"무노이즈"`.
  - unknown → review-only human candidate; neither noise classification tag. See compatibility contract below.
  - noisy  → `noise='noisy'` and `tags` JSON includes `"잡음포함"` (+ noise kind tag
    e.g. `"noise:white"`, `"snr:10dB"`).

## Columns

| column | meaning |
|---|---|
| `id` | INTEGER PK autoincrement |
| `sha256` | **UNIQUE idempotent key** = sha256 of `lang␟label␟mode␟noise␟speed␟stretch_kind␟frames_sha256␟origin␟origin_row` (␟ = `\x1f`) |
| `lang` | `ko` / `en-us` |
| `label` | syllable / word text |
| `codepoint` | Unicode codepoint (ko syllables; NULL for en words) |
| `mode` | `normal` / `whisper` |
| `noise` | `clean` / `noisy` / review-only `unknown` |
| `speed` | `1`, `1.5`, `2`, `3`, `4` ... (text) |
| `stretch_kind` | `atempo` / `none` / `warp:<id>` ... |
| `source` | `espeak-wasm`, `espeak-native`, `fleurs-ko_kr`, `synthetic` |
| `synth_ver` | generator version string |
| `round` | `r6`, `en-r1`, ... |
| `tags` | JSON array string, always contains `무노이즈` or `잡음포함` |
| `frames_blob` | Rank15 raw bytes (u16le, 5×3-bit band ranks per frame) |
| `created_at` | ISO-8601 UTC |
| `origin` | dataset origin: `WK15OBS2`, `WK15OBS1`, `WK15CAN2`, `R6_VARWARP`, ... |
| `origin_row` | row ordinal inside origin (starts at 0 or 1 as in source) |
| `code_count` | number of Rank15 frames |
| `frames_sha256` | sha256 of `frames_blob` |
| `pcm_sha256` | optional (source PCM hash when the source has it) |
| `rate_requested`, `rate_observed` | optional floats |
| `canonical_id` | optional |
| `extra` | free JSON |

## Example: adding a row from another round / language (idempotent)

```python
import sqlite3, json, hashlib, time
conn = sqlite3.connect('experiments/rank15-pool/main_pool.sqlite', timeout=15)  # your local path
conn.execute('PRAGMA journal_mode=WAL'); conn.execute('PRAGMA busy_timeout=15000')
conn.execute("INSERT OR IGNORE INTO tokens(sha256,lang,label,codepoint,mode,noise,speed,"
             "stretch_kind,source,synth_ver,round,tags,frames_blob,created_at,origin,"
             "origin_row,code_count,frames_sha256) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
             (...))
conn.commit()
```

## Current contents (final published snapshot, 2026-12-30 08:32 KST)

**114,575 rows** total — `ko` 110,995 + `en-us` 3,580; `clean` 83,975 + `noisy` 30,600;
`normal` 58,286 + `whisper` 56,289. Sources: `espeak-wasm` 109,521 · `espeak-native`
4,770 · `fleurs-ko_kr` 260 · `synthetic` 24. `pool_meta.schema_version='rank15-pool-v1'`.

- `origin=WK15CAN2` — 4,770 public bank observations (619 labels × 2 modes × rates):
  source `espeak-native`, synth `espeak-ng-native-1.51`, clean, round r6.
- `origin=WK15OBS1` — 962 observations (399 labels, eSpeak-NG WASM 1.52-dev), clean, round r6.
- `origin=WK15OBS2` — 26,370 observations (2,637 labels × 2 modes × 5 speeds), eSpeak-WASM, clean, round r6.
- `origin=R6_VARWARP` — 26,048 generated variable-rate stress queries (round 6,
  piecewise time-warp of WK15OBS2 rate-3 held-out observations), clean, `stretch_kind='warp:<id>'`.
- `origin=R5_PITCH_CLIP` — 108 round-5 Track-A whisper sentence clips (6 factors × 2 sentences
  × 3 conditions × 3 transforms), round r5: clean=72 (conditions clean/speed1.5, tags 무노이즈),
  noisy=36 (condition noise10dB, noise='noisy', tags `["잡음포함","noise:white",…,"snr:10dB"]`).

- `origin=EN_R1_ESPEAK` — 3,580 English observations (`lang='en-us'`, `round='en-r1'`, 358 labels × 2 modes × 5 speeds, eSpeak-WASM `en-us` / `en-us+whisper`, -s160 -p50, atempo 1..4x), clean (`noise='clean'`, tag `무노이즈`). Ingested by `experiments/rank15-english/en_pool_ingest.py` (idempotent).

- `origin=R7_PREONSET` — 1,140 round-7 minimal-pair observations (`round='r7-preonset'`, ko, clean, tags `["무노이즈","r7-preonset","minimal-pair-onset","synthetic","consonant-pair"]`): 114 labels = 19 initial consonants × 6 vowels (ㅏㅓㅗㅜㅡㅣ, no coda) × normal/whisper × atempo 1/1.5/2/3/4, eSpeak-WASM. Ingested by `experiments/rank15-round7/r7_pool_ingest.py` (idempotent). Full PCM is kept in `experiments/rank15-round7/work/r7.sqlite` (the pool `pcm_sha256` column holds the padded rate-x PCM hash).

Ingest script (this dir): `pool_ingest.py` — `python3 pool_ingest.py init | ingest-ko-r6 | stats`.

- `origin=R8_F3SCALE` — 19,536 round-8 observations (`round='r8-f3scale'`, ko, clean, tags `["무노이즈","r8-f3scale","synthetic","f3-spectrum-scale",…]`): 3,256 labels (619 WK15CAN2 + 2,637 WK15OBS2) × 2 modes × {base speed-160 wpm (6,512 rows, speed='1', stretch_kind='none', tags + `base-s160`), gen2 independent realisation speed 120/200 wpm (13,024 rows, speed='wpm120'/'wpm200', stretch_kind='none', tags + `gen2-independent`, `wpm:<n>`)}. Normal-mode base synthesis reproduces the WK15OBS2 rate-1 PCM sha256 bit-for-bit (2,637/2,637); whisper is a fresh non-deterministic eSpeak take. Ingested by `experiments/rank15-round8/r8_pool_ingest.py` (idempotent). Full PCM is kept in `experiments/rank15-round8/work/r8_base.sqlite` and `r8_gen2.sqlite`.

- `origin=R9_SPEECH_SEP` — 19,795 speech-separation benchmark samples (`round='r9-sep-light'`, ko, eSpeak-WASM, synthetic):
  * sentence stress set 555 rows: 15 clean (5 conds `ko_1x/ko_2x/ko_3x/whisper_1x/whisper_2x` × 3 own sentences; `noise='clean'`, `무노이즈`), 135 mixtures (`noisy`, `잡음포함`, `noise:percussive_135bpm|noise:tap_irregular|noise:wind_gust`, `snr:0dB|5dB|10dB`), 405 separated outputs (`noisy` + `sep:A_hpss|B_fluxgate|C_combined`, `derived`).
  * syllable test mixes 19,240 rows: 200 primary labels @1× + 60 fast labels @3× (both modes) × {clean 520, 9 mixtures 4,680, 27 separated 14,040}; clean rows `무노이즈`, mixtures/separated rows `잡음포함` + `noise:<kind>` + `snr:<x>dB` (+ `sep:<method>` for separated). labels are WK15OBS2 syllables (codepoint set), base PCM = r8_base.sqlite (160 wpm), 3× = FFmpeg atempo=2,atempo=1.5. Ingested by `experiments/speech-sep-light/pool_ingest_sep.py` (idempotent).

- `origin=R10_VAD_VOCODER` — 5,744 round-10 rows (`round='r10-vad-vocoder'`, ko, eSpeak-WASM, **all noisy**: `noise='noisy'`, tags include `"잡음포함"` + `"noise:<kind>"` + `snr:<x>dB` where applicable). Generated by `experiments/rank15-round10/pool_ingest_r10.py` (idempotent, deterministic row order; re-run inserts 0):
  * sentence stress set 364 rows: 135 noise-only interference clips (from r9 stress noise_z, tags `noise-only`,`derived`), 135 noise-only clips after the VAD audio gate (`vad-gated`, `vad:energy_spectral_logistic`), 135 VAD-gated mixtures (41 of the 405 possible gated/noise rows had an empty sketch — fully zeroed gated noise — and were skipped).
  * syllable test mixes 4,680 rows: 260 labels (200 @1× + 60 @3× atempo) × 2 modes × 9 mixtures, each = the VAD audio-gated mixture (`vad-gated`, `derived`, `vad:energy_spectral_logistic`, `syllable-mix`).
  * gate noise tokens 700 rows: noise-only clips used by the axis-2 3-class mode gate (3 interference kinds × 40 seeds + white 20 + pink 20 + syllable-length 3 kinds × 3 SNR × 60; tags `gate-noise`, `noise-only`, `noise:<kind>`).
  * No clean rows were produced this round (clean `무노이즈` R10 rows: 0).

- `origin=R11_3SEG_BYPASS` — 4,770 round-11 rows (`round='r11-3seg-bypass'`, ko, eSpeak-WASM, **all noisy**: `noise='noisy'`, tags include `"잡음포함"` + `"noise:<kind>"` + `snr:<x>dB` where applicable). Generated by `experiments/rank15-round11/pool_ingest_r11.py` (idempotent, deterministic row order; re-run inserts 0):
  * syllable mix outputs under the R11 VAD auto-bypass rule 4,680 rows: 260 labels (200 @1× + 60 @3× atempo) × 2 modes × 9 mixtures; `pad_frac > 0.25` (clean detector) → un-gated mixture (`bypass:clean-pad_frac`, `vad-bypass-rule`), else VAD audio-gated mixture (`vad-gated`, `vad:energy_spectral_logistic`); tags `r11-3seg-bypass`, `syllable-mix`, `derived`.
  * fresh calibration noise-only clips 90 rows: 3 interference kinds × 30 seeds (0.6–1.6 s, RMS −30/−24/−18 dBFS), tags `bypass-calib-noise`, `noise-only`, `derived`; bypass detector detected-noise rate percussive 100% · tap 86.7% · wind 100%.
  * No clean rows were produced this round (clean `무노이즈` R11 rows: 0).

- `origin=SONG_CODEC_R1` — 428 song-codec rows (`round='song-codec'`, ko, eSpeak-WASM, synthetic, 2026-12-28): 214 self-composed song vocal notes (`experiments/song-score-codec/work/song_truth.json`, 135 BPM, original lyrics/melody/chords/drums) × {clean solo syllable (`noise='clean'`, tags `["무노이즈","song-codec","synthetic","vocal-solo","pitch:<midi>","section:<name>"(+long/vibrato)]`, `stretch_kind='song:melody'`), same syllable from the full mix (`noise='noisy'`, tags `["잡음포함","noise:accompaniment","snr:<x>dB","accompaniment:drums+bass+chords", …]`, `stretch_kind='song:melody+mix'`)}. Ingested by `experiments/song-score-codec/pool_ingest_song.py` (idempotent).

- `origin=RHYTHM_PLL` — 456 round-`rr1` rows (ko, eSpeak-WASM, synth_ver `espeak-ng-wasm-1.52-dev (npm espeak-ng@1.0.2) + rhythm-bezier-pll rr1 (resample/noise mixes)`): 240 clean + 216 noisy. 400 `rhythm-prefilter` syllable rows (time-resample stress queries, `stretch_kind='rhythm-timeresample'`, and white-noise 10 dB mixes, `stretch_kind='noise:white10dB'`, tags `syllable`, `rhythm-prefilter`, `snr:10dB`) + 56 sentence rows (`const_rate` 32, `varwarp_stream` 8, `impact_mixed` 8, `noisy_speech` 8; tags `sentence`, `rhythm-stress`, `rhythm-varwarp`, `rhythm-impact`, `noise:impulse`, `noise:wind`). Ingested by `experiments/rhythm-bezier-pll/ingest_pool.py --ingest` (idempotent).

- `origin=IMPULSE_PHASE_LOCK` — 868 round-`ipl-1` rows (ko, 508 clean + 360 noisy): 584 eSpeak-WASM rows (480 plosive/non-plosive syllable rows across normal/whisper + 8 synth sentence clean + 96 synth sentence mixes; tags `impulse-phase-lock`, `ipl-bench`, `split:dev|test`, `group:plosive_*`, `group:synth_clean`, `group:synth_mix`) + 24 `source='synthetic'` interference-only clips (`group:interference`, seeds 11–13 dev / 21–23 test; tags `noise:percussive_135bpm|tap_irregular|impulse|wind_gust`) + 260 `source='fleurs-ko_kr'` rows derived from 20 clips of **Google FLEURS `ko_kr`** (CC-BY-4.0 real human speech, sketch frames only — no audio; labels `fleurs:<clip_id>`; 20 clean `group:real_clean` + 240 noise mixes `group:real_mix` = 4 kinds × 3 SNR × 20 clips; `synth_ver='google/fleurs ko_kr dev (CC-BY-4.0)'`; attribution: Google FLEURS, CC-BY-4.0, <https://huggingface.co/datasets/google/fleurs>). Ingested by `experiments/impulse-phase-lock/ingest_pool.py` (idempotent).

### Composition note (synthetic vs human-speech-derived)

114,315 rows (99.77%) are synthetic (eSpeak-NG TTS and synthetic derivations); 260 rows
(0.23%) are Google FLEURS `ko_kr` human-speech-derived Rank15 sketch frames (no audio).
This pool is **not** a real-human ASR/WER benchmark.


## Proposed compatibility contract: human public review candidates

No new table or migration of existing row values. The unknown lane is accepted only with origin HUMAN_PUBLIC_CANDIDATE_V1, an opaque human:<candidate SHA256> label, NULL codepoint/canonical_id, explicit human and candidate-only tags, noise:unmeasured (not either legacy classification), and false confirmed/auto_accept/lexical_join_eligible with zero verified_hit_increment in extra. Preserve source license and provenance. Do not equate unknown with clean or noisy, use in noise calibration, auto-enroll, or put in lexical galleries. Existing published v1 snapshot remains immutable. External consumers must be audited before this lane is distributed.

The candidate lane requires the exact six tags (human, candidate-only, noise:unmeasured, no-lexical-join, no-auto-accept, and license:<approved license>); no extra contradictory classification tags. source_ref, source SHA-256, provenance manifest SHA-256, source HTTPS URL without credentials, attribution, modifications, role and exact approved license URL are validated for structure, not a substitute for verifying the pinned public source manifest.

Technical English review-only extension: origin HUMAN_PUBLIC_TECH_HINT_V1, lang en-us, same opaque identity/noise unknown/null canonical+codepoint and no verified hit/auto/join. The word hint comes from interpreter/caption agreement only and is kept in extra.label_hint_word with explicit source/previous split, source_held, source interval, model/caption/PCM/rank and receipt hashes. All training_eligible=false, including advisory TRAIN_HINT; a former TEST remains historical held regardless of later experimental role. Existing ko lane unchanged. Production matchers and lexical exports must exclude these rows; full consumer integration remains unverified.

Korean read-word review extension: origin HUMAN_PUBLIC_KO_WORD_HINT_V1, lang ko, opaque label and null canonical/codepoint; corpus/interpreter interval agreement is a word hint only. Preserve source row, revision, source/PCM/group/transcript/checkpoint/model/design/receipt hashes and exact sample bounds in extra. TRAIN_HINT names acquisition role, never actual training enrollment; training_eligible=false, lexical_join_eligible=false, auto_accept=false, confirmed=false, verified_hit_increment=0. Noise unmeasured, never clean/noisy. Do not use as canonical lexical evidence. Existing Korean syllable and English candidate lanes remain unchanged. Production consumers must exclude these rows.

English technical dependent 3x review origin HUMAN_PUBLIC_TECH_RATE3_HINT_V1: nominal rate_requested=3, speed='3', exact chained recipe atempo=1.5,atempo=2 with measured actual_duration_ratio in rate_observed. Opaque label, unknown noise, null canonical/codepoint; exact parent 1x row/receipt/PCM/rank SHA and unchanged source/word/timing/held history. All dependent_variant=true, independent_new_speaker=false, training_eligible=false, standard=false, no verified hits, no automatic acceptance or lexical join. Former TEST source descendants remain archive-only. Existing English 1/1.5/2 and Korean lane contract unchanged. Production consumers must exclude these rows.

Korean CC0 isolated word/coda candidate origin HUMAN_PUBLIC_KO_ISOLATED_HINT_V1: opaque Korean label/null codepoint+canonical, unknown noise, source metadata word hint only. Explicit source P9533 transcription and corrected Artist Speaker Q group, distinct Lingua record Q identifier, Commons media ID/revision/SHA1, source/PCM/checkpoint/manifest/correction/model/receipt hashes. Four 1/1.5/2/3x dependent-rate variants; 3x chained atempo. Supplemental interpreter exact match is advisory only. training_eligible=false, lexical_join_eligible=false, confirmed=false, auto_accept=false, verified_hit_increment=0. No independent-new-speaker claim. Existing lanes unchanged, production consumers must exclude these rows.

Human isolated whisper review origin HUMAN_PUBLIC_WHISPER_HINT_V1: lang en-us, mode whisper, noise unknown, opaque label and null canonical/codepoint. Source-owner caption is an unverified word hint; source-described phonation is not independent classification. Source revision, attribution, source/PCM/receipt digests, license CC0, exact 1/1.5/2/3x dependent variants, chained 3x, measured duration ratio. No lexical join, training, standard, auto-accept, hit increments, or independent speaker claim. Production consumers must exclude these rows.

Human unaligned whispered utterance archive origin HUMAN_PUBLIC_WHISPER_UTTERANCE_V1:
lang en-us, mode whisper, noise unknown, nonlexical opaque label, null codepoint,
canonical_id, and null lexical hint. Source-held archival only, with CC BY 4.0
attribution and immutable dataset revision/row/source SHA, parent PCM+rank hashes,
receipt and source-pin manifests, exact rate recipe and observed duration ratio.
No phonetic label, independently confirmed phonation, speaker identity, new
speaker, training, standard, lexical join, auto-accept or verified hit claim.
Existing isolated whisper CC0 and other review-only lanes remain unchanged.
