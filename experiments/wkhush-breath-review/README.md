# WkHush: breath-only segmentation and resonant-shape change probe

**Research only; not adopted.** No source, Android, database, or speaker-clustering implementation is changed. No audio, transcripts, biometric templates or owner data included. User observed near-complete voiced syllable tracking but poorer boundaries in breathy/voiceless speech. The research question is whether low-level amplification can be restricted to changing articulatory resonances instead of indiscriminately boosting air noise. Same frame windows can also motivate anonymous, session-local speaker continuity hints, but no speaker identification or fingerprint accuracy is claimed.

## Evidence

Exact main source for the CLI: `4d10fadc36c4aaed044d443f49afd257c7b929c2`, 15 downloaded source blobs checked against Git. Linux x86 `g++ -O3 -std=c++20 -pthread -ffp-contract=off -Wall -Wextra -Wno-unused-parameter -I. -o wkhush tools/wkhush_cli.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp`; binary SHA256 `a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b` (same earlier tested host binary, not the published CLI 0.3.1 which lacks the newer flag). Invoke with `--shorthand --jsonl --phase0 --tempo-adapt --fast` and either lattice5_echo_on or baseline_echo_on. Data: four paired true human Mandarin normal/whisper utterances from [AISHELL6-Whisper](https://zutm.github.io/AISHELL6-Whisper/), Li et al., arXiv:2509.23833. This is a noncommercial research evaluation under its CC BY-NC-SA 4.0 license; do not import this data into a commercial dictionary. Exact links and decoded PCM WAV hashes in `inputs.json`. No Korean, independent word truth, aligned syllable boundaries, verified source identity, Fold phone performance, or live-path proof. Chinese character count 18+18+23+20=79 is only an approximate count target, not temporal or lexical accuracy. All candidate count improvements are diagnostic, not recall. No tuning claims about speaker identity.

At native duration (1×) with tempo-adapt ON, summed accepted event counts for the four pairs:

| Opt-in offline preprocessing | Normal lattice | Whisper lattice | Normal raw baseline | Whisper raw baseline |
|---|---:|---:|---:|---:|
| Existing input | 50 | 19 | 82 | 26 |
| Fixed +12 dB | 50 | 41 | 87 | 92 |
| Contrast-weighted gain | 53 | 39 | 129 | 97 |
| Contrast gain + smooth-air attenuation | 53 | 40 | 129 | 103 |
| Contrast AND 100 ms shape-change gain | 54 | 44 | 136 | 87 |
| Contrast AND shape change + attenuation | 53 | 52 | 135 | 90 |

Nonspeech samples with at least one accepted event, lattice mode:

| Synthetic family | Existing | +12 dB | Shape contrast + attenuation | Shape contrast AND change + attenuation |
|---|---:|---:|---:|---:|
| white / stationary wind / stationary band air each, 20 each | 0 | 0 | 0 | 0 |
| pulsed band air, 20 | 11 | 20 | 1 | 0 |
| harmonic buzz, 30 | 0 | 0 | 0 | 0 |
| resonant steady air, 30 | 0 | 0 | 23 | 3 |
| resonant pulsed air, 30 | 22 | 30 | 30 | 9 |
| pulsed low wind, 30 | 7 | 15 | 0 | 0 |

Initial contrast-only method **fails** resonant-air stress, despite improvement on plain air. Adding shape motion helps but introduces 3 new steady-resonance false positives and shifts normal counts (50→53), so **no promotion**. Speech clips low amplitude (-54 to -62 dBFS whole-clip RMS for whisper), normal -36 to -43 dBFS; existing detector absolute min -62 dBFS, so amplitude sensitivity is a plausible contributor, not a proven complete cause. Whisper 312–3375 Hz vs >3375 Hz energy-ratio medians varied 1.14–14.84 dB, normal 20.51–23.71 dB. Do not use a hard universal high-band cutoff; fricatives and whisper excitation carry information. Spectral-shape residual change over 100 ms in whisper had medians 4.06–6.49 dB, synthetic resonant air medians 1.91–2.04 dB in this exploratory sample. No train/test separation (only four pairs). Strict independent real Korean speech, breath-only, fricatives, real room noise, onset/segmentation timestamps plus normal non-regression and device latency required before adoption.

## Reproduce

Use the exact noncommercial research demo file links in `inputs.json`. Extract **audio only** with FFmpeg `-vn -ac 1 -ar 16000 -c:a pcm_s16le` into a dedicated local folder; name as in manifest. Keep media out of Git and out of the production pool. Exact source binary and the eight decoded hashes checked by runner. Python numpy 2.3.5, scipy 1.17.0; deterministic RNG seeds 20261229 and 90601229.

```
python probe.py --cli /exact/wkhush --input-dir /local/demo-wavs --output /tmp/static.json
python probe.py --cli /exact/wkhush --input-dir /local/demo-wavs --output /tmp/dynamic.json --dynamics
python probe.py --cli /exact/wkhush --input-dir /local/demo-wavs --output /tmp/static-stress.json --stress
python probe.py --cli /exact/wkhush --input-dir /local/demo-wavs --output /tmp/dynamic-stress.json --dynamics --stress
```

Causal exploratory preprocessor uses preceding 512-sample Hann FFT every 160 samples, 200 Hz band bins 300–3700 Hz, average up to 5 preceding bands, removes linear log-frequency slope by fixed projection, RMS of residual shape. Gate soft ramp 2→3 dB contrast; optional shape change over 10 hops ramp 2.8→4 dB. Low-level weight ramp -42→-54 dBFS, maximum 12 dB gain; optional floor gain 0.25 when shape gate absent. Prior-window held gain is ramped over the following hop. This Python batch research is not a real-time implementation or device speed test. Event tracking uses original CLI without editing its code. Original/fixed gain and both experimental methods are compared on identical data. Pure noise is synthetic, not a true breath recording. No automatic standard promotion, no DB write.

YouTube playback candidates (not downloaded; redistribution/DB licensing not verified): [Eson Korean word repetition](https://www.youtube.com/watch?v=gtGAk5F2brw), [Eunzel close whisper with tapping](https://www.youtube.com/watch?v=jshBlERYI8k), [PPOMO moving real whisper](https://www.youtube.com/watch?v=ArLHIILEviU). They are useful for user-controlled real-device playback; subtitles are not definitive ground truth.

## Follow-up: true breathing and t₀ selection
[Respiratory and tracker stress](RESPIRATION-AND-TRACKER.md) adds nine real nonlexical breath clips (47.58825 s), instrument-like synthetic single-frequency controls, an onset evidence audit, and a tested normalized cubic feasibility primitive. The earlier shape-change gain candidate fails true breath controls (26→33 false events) and resonant controls; keep it experimental, not deployed. No runtime, database, or identity changes.

[Pre-acceptance first-rise candidate research](TZERO-CANDIDATE.md) adds causal 70 ms-refractory candidate spawning and bounded 100–180 ms shape evidence with UNKNOWN retention, not a runtime integration. The stabilized variant removes synthetic harmonic false confidence in all 80 controls but still flags 13 real breath candidates; neither variant is eligible for production promotion.

[Independent real whisper stress](HELDOUT-WHISPER-STRESS.md) adds 160 English recordings (91 whispers, 69 matching normal recordings), 1,120 clip-condition checks across 7 stress conditions, and a review-only fusion exploration. Common fixed baseline-anchor F1 improves at severe 0 dB breath +3× (18.59→40.58% for shape candidates) but clean candidate overproduction and real breaths remain blockers; no lexical promotion or production change.

## Follow-up: instrument T-zero and phase-novelty evidence (2026-12-29)

- [Karaoke stress](KARAOKE-STRESS.md): instrument-only controls, no lyric accuracy claim.
- [Pitch-independent timbre and rhythm](INSTRUMENT-FINGERPRINT-RHYTHM.md): disjoint pitch/recording tests, owner's phase-novelty hypothesis.
- [Causal complex-residual and dense overlap](PHASE-NOVELTY-ONSET.md): phase-prediction residual, negative-energy re-excitation, adaptive noise complement and band-local rescue; reproducible NSynth isolated-note cases, scalar C++ parity and causal-prefix tests. The existing accepted-track path remains intact. Hold all new candidates for review; do not promote to runtime/DB without fresh independently labelled onset, acoustic-versus-instrument separation, and actual device latency checks.

Responsible track skill: `wkhush-syllable-tzero-3stage-signature-20261229`; related `wkhush-syllable-tzero-3stage-signature-20261229-howto`, `wkhush-syllable-tzero-3stage-signature-20261229-ref` and `appbot-dictation-speaker-rhythm-noise-tokens`.

## Frozen hard stress and whisper-first acceptance

[Instrument hard stress](PHASE-HARD-STRESS.md): new isolated notes with verified corpus split overlap correction, 576+96 trials, 336 fresh analytic controls and 14,448 actual-note C++ parity frames. Conditional noise benefit, no universal gate.

[Whisper-phase hard stress](WHISPER-PHASE-HARD-STRESS.md): 137 new real read-speech utterances (76 whisper-style, 61 paired normal), 1,096 conditions, actual main C++ CLI and research evidence. Owner's priority: unvoiced whisper articulation and rhythm are primary; phase, voicing, timbre and instrumental evidence are auxiliary, not eligibility gates. Keep early candidates provisional and downstream confirmation nonblocking; no runtime or DB promotion without independently labelled human onset/CER and actual device evidence.


### Constant-energy resonance / all-rhythm t0 follow-up

[RESONANCE-TRANSITION-TRACKS.md](RESONANCE-TRANSITION-TRACKS.md): normalized shape candidate, independent bootstrap hazard, actual pinned C++ lattice all-candidate experiment, and echo-dependent tracker-lifetime hypothesis. Research only; no runtime promotion.


### Live candidate-bank hard stress and adaptive echo lifetime

[LIVE-WHISPER-CANDIDATE-STRESS.md](LIVE-WHISPER-CANDIDATE-STRESS.md): 1507 real speech fixtures, 16,106 unchanged legacy events, weak whisper and breath controls. [ECHO-TTL-HARD-STRESS.md](ECHO-TTL-HARD-STRESS.md): real C ABI proposal times, controlled civilian acoustics, adaptive shadow lifetime and long-tail failure. Research only.


[Weak whisper and environmental floor](WEAK-FLOOR-ADAPTIVE-STRESS.md): actual independent human 25-clip comparison, 346-clip training-shard diagnostics, two-second block minima experiment, and confusable-pronunciation synthesis. Research only.


[Official release speech retest and metric analyzer](YOUTUBE-RELEASE-METRIC-RETEST.md): actual release binary and C ABI numeric telemetry, 16 conditions, 600s; separate from Android live caller and lexical accuracy.
