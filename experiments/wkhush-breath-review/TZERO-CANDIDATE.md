# Causal pre-acceptance first-rise candidate experiment

Research only, not integrated into WkHush. The existing phase0 estimate is computed after accepting a syllable. This isolated experiment prototypes an earlier candidate and independent bounded evidence update, without forcing the original detector, touching the DB, changing audio or claiming a measured physical t₀. Input source files and exact hashes are the existing Mandarin paired and HFA breathing manifests (CC BY-NC research only); synthetic isolated single-frequency harmonic, damped and resonant diagnostic signals are not music recordings. No raw audio, protected music, owner data, or new identity data is committed.

Candidate trigger: 512-sample past-only Hann FFT at 10 ms hops; 20 ms positive spectral change ≥3 dB in ≥3 subbands, frame power rises ≥2 dB and passes a causal local floor. Refractory 70 ms. Every candidate is UNKNOWN until enough local shape-change evidence arrives. Earlier optimistic arm: two successive evidence observations at least 20 ms apart, residual Δ≥3.5 dB over 40 ms, up to 120 ms after candidate. Stabilized arm clamps weak bands relative to frame peak (-40 dB power), ignores the initial incomplete-context observations (shape observations start 80 ms after candidate, evidence confirmation ≥100 ms) and allows up to 180 ms of track-local follow-up. No lookahead to set candidate time, no waiting in the production callback. Neither output is a validated speech classification; UNKNOWN is a non-rejecting state, not a false negative counted as success.

| same exploratory clips | Existing accepted events | raw first-rise candidates | early shape evidence | stabilized shape evidence | remaining UNKNOWN |
|---|---:|---:|---:|---:|---:|
| Mandarin normal, 4 / 22.31 s | 50 | 89 | 81 | 75 | 14 |
| Mandarin actual whisper, 4 / 23.06 s | 19 | 102 | 83 | 78 | 24 |
| actual breath, 9 / 47.59 s | 26 | 159 | 18 | 13 | 146 |
| steady harmonic, 20 / 40s | 0 | 20 | 20 | 0 | 20 |
| amplitude-modulated harmonic, 20 / 40s | 64 | 120 | 101 | 0 | 120 |
| same-pitch pulses, 20 / 40s | 16 | 60 | 49 | 0 | 60 |
| modulated air resonator, 20 / 40s | 74 | 138 | 0 | 0 | 138 |

Stabilization removes all strong shape-evidence flags in 80 synthetic nonlinguistic probes (170→0 flags) but actual breathing still has 13 flags across 8 of 9 clips. Raw candidate count is deliberately overinclusive and is not segmentation recall; 18/19 existing whisper accepted timestamps have some raw candidate within ±100 ms (42/50 normal), not independent t₀ alignment. 78/102 whisper candidates gain evidence, not the number of true syllables or an accuracy percentage. Both experimental arms run on the same known sources: not an independent held-out validation. The strongest result is removal of startup/weak-band and sustained-harmonic false confidence without throwing away events. Do NOT promote the threshold or replace production t₀. Need real Korean onset annotation, actual breath direction, frication/transitions, independent speaker/environment, and licensed nonspeech recordings. Track state remains unknown if ambiguous. No long-term speaker storage or identity classification.

`test_tzero_candidate.py`: 290 checks PASS in Python normal and -O, verifying candidate spacing, bounded evidence deadlines, prefix-causality and silence. Replays byte-identical for both variants. Result hashes: early `3c96b571885975541ea5fc9645f3d8868419d3076b9f52fb2792288e0021b2ac`, stabilized `0b9ba04df29fdb6fcd5e6bfcf13e7421423ee7199b060e0ce2f910b12e1b2749`. The prototype uses NumPy batch frame arrays, not a live implementation or a mobile throughput test. `articulatory_bezier.hpp` remains independent of this experiment, not used as a classifier because no measured articulatory coordinates are present.

```
python test_tzero_candidate.py
python -O test_tzero_candidate.py
python tzero_candidate_probe.py --cli /exact/wkhush --breath-dir /local/breath-pcm --speech-dir /local/mandarin-wavs --output /tmp/early.json
python tzero_candidate_probe.py --cli /exact/wkhush --breath-dir /local/breath-pcm --speech-dir /local/mandarin-wavs --output /tmp/stable.json --stabilized
```
