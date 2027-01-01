# Frozen t0 hard stress: independent note recordings, overlap and noisy re-excitation

Follow-up to PHASE-NOVELTY-ONSET.md. No detector thresholds fitted on these results. No production/DB/runtime changes. Source: Google Magenta NSynth single isolated notes, CC BY 4.0; https://magenta.withgoogle.com/datasets/nsynth . Mirror jg583/NSynth revision 5ba57c8114d9d4d7cf076c4cb3c8f508f105fca8, data/validation/validation.parquet SHA256 a8f5b5b6db152c25c7f5bb6a72737470d1ae7744cd4d8e933bd5637decf3ac44, 1,247,167,762 bytes. No song/hook/real person identity or raw media exported.

**Important provenance correction:** Although the official dataset describes disjoint instrument splits, this mirror's validation/test patch names overlap. The selected 24 patches have 22 prior phase-test patch IDs; all 144 selected note IDs are disjoint from the prior phase/dense tests and recorded fingerprint query IDs. Two of the 24 are novel patch IDs; an explicit supplemental test uses all four previously unused qualifying acoustic patches (also absent from recorded prior fingerprint patch IDs). Do not claim 24 independent instruments. Patch type labels are instrument/sample identifiers, not physical identity. The main run and replay are identical except the corrected scope metadata.

576 cases: 24 patches × 2 distinct note triples × 12 conditions (48 per condition). Each source is an actual recorded isolated note. Digital insertions at scheduled times, including 25/50ms overlap, 1.5/3x pitch-preserving tempo alteration before insertion, -24dB, stationary synthetic pink noise and fixed multipath echo, a polarity-inverted retrigger, pink-only control. 1584 known direct-entry events. No human-annotated onset or lexical accuracy; all thresholds taken from earlier research. Causal [t0,t0+60ms] match and secondary 30ms match. Continuous noise warmup first250ms not scored.

| Condition | rise F1 | flux F1 | residual F1 | adaptive F1 | band-local F1 |
|---|---:|---:|---:|---:|---:|
| all |39.71|61.27|53.85|58.79|57.57|
| clean |61.49|72.46|71.30|66.16|64.38|
| 1.5x |64.56|71.04|61.34|59.23|57.79|
| 3x |67.14|72.73|59.09|60.41|58.65|
| −24dB |62.42|72.73|71.93|66.92|65.05|
| 50ms close |54.09|62.02|65.75|59.52|58.87|
| 25ms close |51.88|62.45|64.86|59.68|54.36|
| echo |63.06|72.93|66.05|62.30|62.17|
| pink 0dB |28.72|38.66|0.00|48.42|48.42|
| pink −6dB |18.67|18.01|0.00|23.31|23.31|
| tempo3 + echo + pink0dB |22.34|44.80|0.00|55.45|55.17|
| inverted retrigger |66.27|72.92|73.28|68.70|66.67|

Overall flux TP866/FP377/FN718; adaptive761/244/823. Severe 3x+echo+0dB: same TP56, FP50→2 (flux vs adaptive), FN88 unchanged. Pink-only FP rise560, others0; no F1 interpretation for true onset-free controls. Novel-only 4 patches,24 notes,96 cases,264 direct entries: rise F1 25.42 (106/464/158), flux36.26 (64/25/200), residual38.44 (64/5/200), adaptive38.32 (64/6/200), band-local40.35 (70/13/194). Increasing evaluation tolerance from60 to200ms gives band-local40.92, so not merely late reporting. Every method misses many low-energy overlapping onsets. Do not adopt blanket replacement.

## Analytic controls

Fresh seeds 81000–81011, 336 conditions: 4 resonator modes ×7 gain/noise/echo conditions ×12. Destructive second-entry count out of12:

| condition | rise | flux | residual | adaptive | band-local |
|---|---:|---:|---:|---:|---:|
| clean |0|0|12|12|12|
| −24dB |0|0|12|12|12|
| echo |0|1|8|8|12|
| pink10dB |0|0|0|0|12|
| pink0dB |1|0|0|0|0|
| pink−6dB |1|0|0|0|0|
| echo+pink0dB |0|0|0|0|1|

Echo case band-local has4 false candidates; pink10dB band-local0 false in those 12 destructive trials. New evidence useful for deterministic phase deviation under clean/soft/limited-noise conditions; at 0dB the signal is not reliably separable. Add conditional noise/source evidence, not forced confidence.

## Actual C++ numerical verification

Existing C++ phase residual core unchanged. 48 actual held-out instrument-note mixtures (clean and worst compound condition per selected patch), 14,448 frames, compared to Python; all assert absolute error <1e-8. Record parity log; no phone/real-time claim.

## Reproduce

    OPENBLAS_NUM_THREADS=1 python phase_onset_hard_stress.py --data /private/validation.parquet --out /tmp/heldout.json
    OPENBLAS_NUM_THREADS=1 python phase_onset_hard_stress.py --data /private/validation.parquet --out /tmp/novel.json --novel-only
    OPENBLAS_NUM_THREADS=1 python phase_analytic_hard_stress.py --out /tmp/analytic.json
    g++ -std=c++20 -O3 -Wall -Wextra -Werror test_phase_residual_core.cpp -o /tmp/core
    OPENBLAS_NUM_THREADS=1 python phase_hard_cpp_parity.py --data /private/validation.parquet --exe /tmp/core

Corrected replay SHA256 99c8162e5cba37cd2bfed96fa160ea3b89e593f70e8863a6ce055d55915975f8; novel bf98dff25aa53a1079d5e1c302837290111e89e9625fdcd3c9cb25f980b720cf; analytic 48f4d0d444ffe481cc0dcfb0c12545b2ec500cb0ac1dea434559bb3e496a57dd.
