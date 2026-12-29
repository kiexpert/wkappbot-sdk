# Constant-energy resonance transitions and all-rhythm t0 tracks

Owner hypothesis (2026-12-30): lip/articulator movement can change resonant state while total acoustic energy barely changes. Treat this, energy-rise, and rhythm t0 as competing provisional acoustic events. Every candidate may get a track; a candidate is not a verified linguistic syllable. Whisper is primary; no vocal-cord periodicity requirement. Existing runtime and DB remain unchanged.

## Method

Causal 512-point Hann power spectra at 10ms hop; 24 log-spaced bands 200–7800 Hz. Compare normalized band-energy distributions from trailing 30ms and preceding 60ms using Hellinger distance. Both windows must be above a trailing local power floor. Fixed thresholds 0.24 for two consecutive frames (liberal) and 0.32 for three (strict), 70ms refractory. The strict detector is not necessarily a subset of the liberal event list because threshold-crossing and refractory states differ. No future frames; 480 prefix comparisons passed. No phase or pitch requirement.

Synthetic fixture: same random noise excitation through distinct approximate three-formant bandpass filters, RMS-matched 20ms fixture, transitions 15/45/100ms, 32 seeds and 5 perturbations; stationary and gain-only controls. Real fixture: 76 previously tested Expresso dev whisper-style utterances, fixed first/last 400ms source regions, 20ms splice and fixture-only offline RMS alignment; 5 perturbations, 380 cases. Known change is the digital splice, not natural syllable. Actual natural-speech 76 and nine breath-only recordings are separate load controls. Same NC data and PCM hashes as prior whisper report, no raw audio or lexical data exported. This is a stress diagnostic, not a blind held-out corpus.

| Fixture | N | Energy-rise hit120 | Liberal shape | Strict shape |
|---|---:|---:|---:|---:|
| Synthetic constant-power clean |96|0|92|96|
| Synthetic quiet -12dB |96|0|92|96|
| Synthetic echo |96|1|91|96|
| Synthetic +10dB SNR |96|0|93|94|
| Synthetic 0dB SNR |96|0|95|19|
| Actual whisper splice clean |76|10|39|61|
| Actual whisper splice 0dB SNR |76|1|53|15|

Clean synthetic off-target candidates after startup: liberal 307 vs strict 0. Stationary clean 32 x 2s off-target 124 vs 1, echo 155 vs 0. Actual breath control total candidates 159 rise, 181 liberal, 22 strict. Liberal under noise is useful for candidate recall but costly in false/off-target proposals. Natural speech candidate counts are not false-positive counts (no annotated intra-speech boundaries). No lexical accuracy claim.

## Actual existing lattice, scratch-only injection

Pinned WkHush main 51723f49868110961285dd63b6290c43c4d142f1 source, lattice_runner.hpp SHA256 822bf10d85128d561cbfc3534889edbfbbcd0a7e37ee19e7af88272dd2d202dd, theta_pll_bezier.hpp f89356e984dbe6ec6dbd9e185f6505d3a3d83cdb65b1ca166fd76cf21cc53621. The experiment copies these sources, adds a candidate input to the existing 20ms boundary condition, and exercises its actual spawn_track/vote/echo logic. No production header edits. Host 1024 lattice/1024 echo cap, 2s TTL, lattice5 and echo enabled, tempo adaptive. This tests the aggregate existing runner, not 1024 simultaneous physical threads. At most one input candidate per 20ms frame after OR-ing two 10ms hops. Existing raw t0 is frame-start time; scoring adds 20ms to reflect actual frame decision.

Arms: original theta rhythm; strict shape added; all energy rise/flux/shape candidates added; all with external-only acceptance blocked (retains ordinary competition/voting). Candidate-only tracks may still change shared timing and voting. Counts:

| Group | Raw baseline / all / provisional | Accepted baseline / all / provisional |
|---|---:|---:|
| Real breath (9) |254 / 599 / 599|26 / 217 / 28|
| Natural whisper (76) |1019 / 4004 / 4004|474 / 882 / 376|
| Stationary synthesized (32) |0 / 165 / 165|0 / 165 / 0|
| Synthetic transitions (96, fresh seeds, clean/echo/0dB) |0 / 566 / 566|0 / 566 / 0|

Synthetic 120ms raw target hit: baseline0/96, strict74/96, all94/96, provisional94/96; provisional does not confirm any off-theta target. Naive all accepts even stationary sound because the existing bootstrap state can reset outside the theta gate. Provisional prevents this specific failure but changes natural whisper accepted counts 474→376; without annotation this cannot be deemed improvement. Need separately quarantined candidate state and independent evidence sufficient for whisper confirmation. Do NOT ship either experimental arm yet.

Natural whisper maximum concurrent tracks 22 baseline,57 all,58 provisional; cap hits 0. Externally forced candidate every 10ms over 60s (6000 hops, OR at 20ms): 3000 raw candidates, peak101 tracks, cap hits0; naive accepted3000, provisional accepted0. Host processing about 0.06–0.16s for 60s audio on this run, excludes Python candidate generation; host not Fold, maximum 1024 cap does not demonstrate simultaneous 1024 occupancy. Report per-run wall time as diagnostic, not end-to-end latency. The three shared arms were replayed with exact event counts/timestamps, excluding timing.

Owner follow-up: adapt tracker lifetime to echo evidence. Separate direct event lifetime from echo residual lifetime. Update an independent echo shadow using measured residual support without blocking new candidates; bounded TTL and cap with explicit expiry, never interpret all persistent residual as direct syllables. A long echo cannot reserve the foreground. This is a follow-up hypothesis, not validated by the current fixed 2s TTL experiment. Adding more candidates must not inflate ordinary lexical output.

## Reproduction

    OPENBLAS_NUM_THREADS=1 python resonance_transition_stress.py --data /private/dev.parquet --breath /private/breath --manifest respiration-inputs.json --out /tmp/resonance.json
    OPENBLAS_NUM_THREADS=1 python resonance_lattice_experiment.py --src /private/pinned-wkhush-src --build /tmp/scratch-resonance --data /private/dev.parquet --breath /private/breath --manifest respiration-inputs.json --out /tmp/lattice.json
    OPENBLAS_NUM_THREADS=1 python resonance_track_regression.py --runner /tmp/scratch-resonance/runner --out /tmp/regression.json

Aggregate results and exact private numeric evidence hashes: resonance-transition-summary.json. See WHISPER-PHASE-HARD-STRESS.md for sources and source restrictions. The test harness and scripts are isolated from production source. No DB mutation, no output labels, no physical device proof.
