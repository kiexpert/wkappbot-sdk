# Instrument t0: complex phase-prediction novelty (research, 2026-12-29)

Follow-up to owner's t0 phase-novelty hypothesis in INSTRUMENT-FINGERPRINT-RHYTHM.md and the previous first-rise candidate. Related work: Bello, Duxbury, Davies & Sandler (2004), https://doi.org/10.1109/LSP.2004.827951 and Dixon (2006), https://www.dafx.de/paper-archive/details/_kscRgr98aSFW4l-j1YJuA. No novelty claim for standard complex onset detection. Specific question: can a new, potentially destructive-phase excitation of a decaying resonance be detected when observed energy decreases? Owner describes this as detective work on the moment new energy twists the old resonance.

## Causal candidate

512-point FFT (32ms), 160 samples/hop (10ms), 16kHz. Compare present complex spectral vector with continuation predicted from previous two frames. Weighted circular deviation only in magnitude-supported bins. A 120ms trailing median/MAD of normalized complex residual gives a local outlier score; this supports a new excitation candidate despite negative amplitude change. No hard rejection, production changes or source attribution.

## Data

Google Magenta NSynth isolated monophonic instrument notes, CC BY 4.0, https://magenta.withgoogle.com/datasets/nsynth. Exact mirror jg583/NSynth revision 5ba57c8114d9d4d7cf076c4cb3c8f508f105fca8 test parquet SHA-256 68ad599a7f64541843e55d6f304ab03c0ac1cfa70107718e28d44eda4b0650e5. No song sequences or waveform uploads. Six different notes per acoustic patch, 11 fit/10 heldout patches, velocities75/100; digital entry, overlap, quiet overlap, polarity-inverted retrigger, delayed reflection, tremolo-like envelope modulation, independent noise. Analytic damped resonator controls with constructive/destructive new excitation, smooth modulation and vibrato. Digital insertion timestamp, not human-perceived onset annotation. Trim only leading near-silence for fixture, taper ending. Match once in [t0,t0+60ms], causal detector reports at frame end. Thresholds selected on fit only and frozen.

| Detector | fit F1 | heldout F1 | TP / FP / FN | detected secondary |
|---|---:|---:|---:|---:|
| first rise |46.18%|42.38%|327/814/75|69|
| spectral flux |81.37%|68.37%|307/189/95|56|
| raw complex |45.39%|34.16%|318/1142/84|90|
| weighted phase only |41.56%|36.65%|256/739/146|63|
| normalized residual |76.60%|72.34%|272/78/130|44|
| naive combined |80.89%|66.32%|322/247/80|71|

279 fit & 258 test cases, 402 test onsets. Residual reduces false candidates but loses noise onsets (0/60) and secondary recall. Destructive analytic re-excitations caused median −18.42 dB observed power change; first rise and flux 0/12 vs residual12/12. Constructive control: rise12/12, residual0/12. Residual echo FP1 vs flux26, sustain FP2 vs flux29. This supports complementary evidence only.

## Adaptive supplement

Frozen threshold from original fit only: residual≥5, flux≥.4 when trailing flatness≥.08 OR prior complex≥.6. Gain-rise adjunct disabled by fit. Prior acoustic heldout recheck exploratory; electronic17 and synthetic9 unseen patches not tuned upon. 96 fresh analytic seed cases.

| Group | Flux F1 | Residual F1 | Adaptive F1 |
|---|---:|---:|---:|
| fit acoustic + analytic279 |81.37%|76.60%|84.16%|
| acoustic recheck210 |66.58%|68.39%|73.43%|
| fresh electronic357 |82.27%|77.80%|84.24%|
| fresh synthetic patch189 |57.86%|70.38%|57.14%|
| fresh analytic96 |80.00%|90.91%|90.91%|

Acoustic recheck noise TP adaptive36/60 vs residual0/60, flux37/60; echo FP10 vs flux26. Fresh destructive secondary24/24, constructive0/24. Electronic p95 detection delay50ms, synthetic31.37ms. No universal adoption due synthetic-patch regression and missed constructive restarts. Baseline/adaptive outputs exact on rerun.

## C++ checkpoint

Fixed-storage C++20 PhaseResidualCore computes flux, complex error, wrapped phase evidence, trailing normalized novelty and phase novelty from supplied FFT bins. No FFT/track manager integration. GCC14 -O3 -Wall -Wextra -Werror: 4020 frames (20 deterministic synthetic cases) parity to Python max abs1.954e-14. No heap allocation in core. 100,000 frames1203.53ms (~12.04µs/frame) on VM synthetic arithmetic fixture, not full application or phone latency. 400 baseline +300 adaptive prefix assertions passed. Source files <400 lines, no-arg python -S help works. No runtime, DB or renderer changes.

## Reproduce

Use Python, NumPy, PyArrow, pinned input and C++20.

    OPENBLAS_NUM_THREADS=1 python phase_onset_benchmark.py --data /private/nsynth-test.parquet --out /tmp/phase1.json
    OPENBLAS_NUM_THREADS=1 python phase_onset_adaptive_benchmark.py --data /private/nsynth-test.parquet --out /tmp/phase2.json
    g++ -std=c++20 -O3 -Wall -Wextra -Werror test_phase_residual_core.cpp -o /tmp/phase-core
    OPENBLAS_NUM_THREADS=1 python test_phase_residual_parity.py /tmp/phase-core
    /tmp/phase-core </dev/null

Exact baseline result SHA-256 a31e24acb6362d2838d81bd786574585aabddeeed0d7624febbb14c13aa71285; adaptive result SHA-256 19e3d6c4d0ff5014af5ab21ac12b6e92cf848327319d617b3f7f48971990063c. Raw audio remains scratch; publish source and numeric metrics only.

## Dense overlapping isolated-note probe

New velocity25/127 recordings (previous experiments velocity75/100), patch IDs overlap prior work; separate acoustic patch fit/test within this experiment. Three digitally inserted notes (or a two-note + delayed-repeat false-candidate case). Final two starts separated by 35/50/65/90ms, echo 110ms. 30ms causal match tolerance, not the 60ms earlier benchmark. Band-local residuals with separate cooldown and cross-band coincidence are a rescue hypothesis, not source demixing. Existing adaptive branch remains, deduplicate coincident candidates within 10ms. 12 acoustic fit patches/11 acoustic test,16 electronic,9 synthetic patch instances. Fit threshold=3, band cooldown40ms; test set not used in selection.

| group | global70 F1 | global30 F1 | band-local F1 |
|---|---:|---:|---:|
| acoustic fit120 |69.78%|69.45%|72.85%|
| acoustic test110 |61.25%|60.91%|58.96%|
| electronic160 |65.01%|66.13%|71.27%|
| synthetic90 |46.07%|42.17%|45.84%|

35ms final event electronics 5/32→13/32, acoustic0/22→4/22; false candidates also increase (electronic35ms FP5→13). Not a general improvement, only a candidate rescue. Do not equate six bands with six sources or 512 simultaneously verified tracks. Production not adopted.
400 additional band-local prefix checks (1100 total across all detectors).

    OPENBLAS_NUM_THREADS=1 python phase_dense_benchmark.py --data /private/nsynth-test.parquet --out /tmp/dense.json
    OPENBLAS_NUM_THREADS=1 python test_phase_causality.py --run
