# Instrument timbre: pitch-invariant clues and rhythm events

Research only. The owner proposed pitch-independent instrumental timbre and rhythm as shared t0 event-related clues. A syllable is a linguistic unit, not literally a subset of rhythm; its onset/duration/offset can share event representation with note/percussion events. Track-relative energy valley followed by positive multiband onset flux is a candidate, not enough alone: sustained vibrato/tremolo and reverberation must not create a new note/syllable without independent evidence.

## 1. Soft instrumental candidate score (not adopted)

Existing WkHush pinned host binary a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b. Preserve all original detections; score only for research. 15 scalar backward-context features from last 160ms: log-band residual contrast/change, spectral flatness, normalized flux, centroid, each median/p90/std. Regularized logistic score with class balancing. Threshold frozen on fit data to retain at least 95% of accepted positive candidates within each weak file label. NC-licensed Expresso is research only, no derived model weights or data distributed.

| independent test | v1 retained/total | v2 retained/total |
|---|---:|---:|
| prior unseen instruments (trio, Reitz) | 535/637 | subsequently fit |
| prior unseen vocal duo/soprano | 940/948 | subsequently fit |
| band+tango instrumental (same fresh files for v1/v2) | 1667/1890 | 1701/1890 |
| tango vocal | 868/957 | 895/957 |
| Expresso heldout normal (re-evaluation v2) | 396/401 | 398/401 |
| Expresso heldout whisper (re-evaluation v2) | 477/477 | 477/477 |
| Hey Lemon dictation whisper (re-evaluation v2) | 1946/1949 | 1949/1949 |

v1 fit piano 181/992 retained; test instruments retained 83.99%, shows poor generalization. v2 retained 90.0% instrumental candidates and lost 6.48% vocal candidates on fresh recordings. Reject both as production gates. Candidate retention is not phonetic recall, not source waveform recovery. 200 causal prefix checks including 0–30ms startup; both fit/result JSONs reproduce exactly after short-prefix array fix. No DB writes.

## 2. Pitch-shift robustness of five archived instrumental recordings

The five instrumental files include single-piano and mixed instrumental ensembles, so this is recording-source retrieval, not instrument-family classification. Five 4s template windows per recording (10/20/30/40/50s); disjoint query windows (65/75/85/95/105s). 0 and pitch shift ±4/±7 semitones; resample + tempo restore. No raw audio or templates exported.

| fingerprint | natural 25 queries | pitch-shifted 100 queries |
|---|---:|---:|
| absolute log spectrum | 23 | 49 |
| log-frequency shift aligned | 19 | 69 |
| interval autocorrelation | 20 | 37 |
| hybrid + temporal motion/shape | 23 | 85 |

This validates a useful pitch-repeatability clue on these particular recordings only, not physical instrument ID, speaker identification, or blind music separation.

## 3. Truly different notes from instrument patches: NSynth

Google Magenta NSynth, CC BY 4.0 (https://magenta.withgoogle.com/datasets/nsynth). Only isolated monophonic notes, no song/hook/sequence. HF mirror jg583/NSynth revision 5ba57c8114d9d4d7cf076c4cb3c8f508f105fca8 file data/test/test.parquet SHA-256 68ad599a7f64541843e55d6f304ab03c0ac1cfa70107718e28d44eda4b0650e5. Verified exact 406437840 bytes. Select acoustic non-vocal sources, 36–83 MIDI, velocities 75 or 100 (prefer75), one row per instrument/pitch. Require ≥3 distinct enrollment pitches 36–59 and ≥5 query pitches 60–83. 16 patch IDs, 144 enrollment, 152 disjoint query notes. F0 estimated without pitch labels in the non-oracle arms (146/152 within one semitone). Fixed nearest-template scoring, not trained on queries.

| features | top-1 /152 | top-3 /152 |
|---|---:|---:|
| absolute spectrum | 30 | 72 |
| shift alignment | 37 | 71 |
| relative harmonics | 41 | 71 |
| normalized attack/decay envelope | 64 | 107 |
| hybrid | 75 | 107 |
| oracle-pitch hybrid (diagnostic) | 73 | 102 |

Hybrid top1=49.34% vs 19.74% absolute. Envelope alone=42.11%. Instrument family behavior differs: mallet relative harmonics 17/17, hybrid 10/17; reed envelope 23/31 vs hybrid17/31. These group outcomes suggest a future family-aware weighting experiment, not permission to tune against the same test. Sample patch retrieval across notes, not physical serial-number identification; no separated waveform, no lyric or phoneme accuracy. Two runs reproduced exact output. No raw note audio, note synthesis, or production DB mutation.

## Reproduce

From this directory, prepare previous karaoke and heldout source folders using their scripts; acquire only the listed public-domain archives into private scratch:
```sh
python instrument_acquire.py --set a --output /tmp/wk-instrument
python instrument_acquire.py --set b --output /tmp/wk-instrument2
OPENBLAS_NUM_THREADS=1 python instrument_rank.py --cli /path/to/wkhush --base /tmp/wk-karaoke --new /tmp/wk-instrument --whisper /tmp/wk-whisper-stress --expresso-manifest heldout-expresso-inputs.json --out /tmp/rank1.json
OPENBLAS_NUM_THREADS=1 python instrument_rank.py --cli /path/to/wkhush --base /tmp/wk-karaoke --extra-fit /tmp/wk-instrument --new /tmp/wk-instrument2 --whisper /tmp/wk-whisper-stress --expresso-manifest heldout-expresso-inputs.json --out /tmp/rank2.json
OPENBLAS_NUM_THREADS=1 python instrument_rank_compare.py --cli /path/to/wkhush --input /tmp/wk-instrument2 --v1 /tmp/rank1.json --v2 /tmp/rank2.json --out /tmp/compare.json
OPENBLAS_NUM_THREADS=1 python instrument_fingerprint.py --folder /tmp/wk-karaoke --folder /tmp/wk-instrument --folder /tmp/wk-instrument2 --out /tmp/fingerprint.json
OPENBLAS_NUM_THREADS=1 python nsynth_note_fingerprint.py --data /private/nsynth-test.parquet --out /tmp/note-fingerprint.json
```

Full result hashes: rank1 cc56b0d8438237941c00d33f244dfd401ab2a39825ece2a41f94bce778cf90c3; rank2 92d4638c5d245511c45f7306d0b021c4d037138aefb9006d97741abe9b2b5b90; fingerprint 21b7de87e9fb7f50904d662b21e2274c388569548b79cff6818e496f00b47cdc; NSynth fb69c8ff3a1894b94b8ffd22f05451a800662415a72ba9cf98703e60ce04198b.

## 4. Owner's phase-novelty t0 hypothesis (2026-12-29 23:17 KST)

**The key t0 hint is a phase deviation when new excitation is added to the existing decaying resonance.** Existing resonant energy persists as a damped state; a new articulation or note can change the complex band trajectory earlier than an aggregate amplitude threshold. A destructive-phase contribution may even *reduce* observed band energy. Therefore a new excitation must not be defined solely as an energy rise.

For speech and musical-instrument tracks, compare each band's measured analytic coefficient with the same track's short-horizon continuation from prior frames. Treat amplitude, phase, and residual consistency as complementary evidence, not as a new mandatory recognition gate:

- Maintain an existing resonance/decay prediction and confidence per track. The phase difference is circular, and poorly observed bands have unreliable phase.
- A coherent deviation across reliable bands, especially following a track-local energy valley, proposes a t0 candidate. Negative aggregate energy change is not an automatic rejection.
- Separate **rhythm event timing** (new excitation) from **timbre fingerprint** (relative harmonics, resonance shape, normalized attack/decay). Same source can produce multiple new events; vibrato, tremolo, room reflection, and continuous articulation can change phase without a new syllable/note.
- When phase evidence is ambiguous, keep candidate UNKNOWN and retain incumbent tracks. Do not erase prior tokens or force a speaker change.
- Evidence may arrive after the onset; retain the earliest supported t0, with causal bounded decision latency. Compare with existing first-rise/PLL/timing path, not a replacement.
- Next experiment: paired voiced/whisper and isolated instrument notes, known onset reference, sustained modulation negatives, reverberated versus clean signals; measure onset precision/recall, boundary error, false splits, preserved candidates, CPU and latency. Separately test across tempo, pitch and microphone gain. The present note records a hypothesis, not a validated new algorithm or deployed behavior.

Implementation direction: add an opt-in evidence branch in the existing acoustic track/t0 research sector; no changes to production, canonical DB, or renderer until independent evidence passes.
