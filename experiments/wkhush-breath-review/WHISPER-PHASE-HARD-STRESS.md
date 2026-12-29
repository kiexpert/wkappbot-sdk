# Whisper-first t0 hard stress: actual unvoiced-style speech vs tonal phase evidence

Owner priority: WkHush is a whisper shorthand engine. Whisper/voiceless articulation and syllable rhythm are primary; vocal-cord periodicity and instrumental phase are auxiliary evidence. A stable harmonic phase is NOT required for a valid speech candidate. Distinguish style-recorded whisper from physiological proof that no vocal fold vibration occurs anywhere.

## Source and scope

Expresso read/dev set, CC BY-NC 4.0 research only. https://speechbot.github.io/expresso/ ; mirror shangeth/expresso revision 4e771845a19bf9a97f585fa07fef791ccfd535f7, read/dev-00000-of-00001.parquet 191536393 bytes SHA256 5887c0ec016800797faffc45776e73fe14f7bd0a6ab75973e859e1d2bf5e9087. 76 real whisper-style utterances from four corpus speaker groups, 61 matching normal-style same-text controls, no input ID overlaps prior read/test. Same speaker groups, so not independent unseen-speaker claim. Nine previous licensed nonlexical breath/airflow gesture recordings as control, eight eligible for mixing. No transcripts, voice identities, raw PCM, production training or DB promotion.

Eight conditions *137 = 1096. Digital clip entry at 250ms after removing near-silence and taking first ≤3s; clean, -12dB, 1.5x/3x pitch-preserving tempo, real breath 10/0dB (whole-file RMS), synthetic short echo and 3x+breath0+echo. The exact background-alone waveform is measured separately. Entry hit by +120ms; unique hit = a candidate not within ±30ms of a control event. This is a time-local change probe, not a human annotated syllable, word, or phonemic recall. Self-reference timing F1 uses each arm's own clean event times ±75ms; large score with only one anchored event does NOT imply syllable quality.

## Frozen candidate paths

| whisper condition | rise hit120 / unique | flux hit120 / unique | residual hit120 / unique | band-local hit120 / unique |
|---|---:|---:|---:|---:|
| clean |76/76|76/76|76/76|76/76|
| -12dB |76/76|76/76|76/76|76/76|
| 1.5x |76/76|76/76|76/76|76/76|
| 3x |76/76|76/76|76/76|76/76|
| breath10 |59/45|39/28|0/0|41/29|
| breath0 |46/21|34/19|0/0|35/19|
| echo |76/76|76/76|76/76|76/76|
| 3x+breath0+echo |59/40|56/47|0/0|59/50|

All denominator76. Clean raw rises1117, flux1006, residual76, band-local1201. Residual captures exactly one initially inserted clip event per whisper; it does not track intra-utterance candidates. Its own-reference F1=100% at speed because it has only one reference per clip. Do not interpret this as speech recognition. Clean raw candidate delay p95 10ms; in hard breath the adaptive gate cuts pre-entry events 84→21 relative to flux, unique start unchanged47/76, band-local unique50/76. Prior shape-confirmed decision (uses actual decision time, not retroactively backdated onset) unique24/76 clean,31/76 hardest; shape-confirmed breath-only candidates13 vs rise159, flux73, residual0, adaptive63, band-local73. Strong shape evidence trades early confirmation for nonlexical rejection.

## Actual existing WkHush C++ path

Built exact main source 51723f49868110961285dd63b6290c43c4d142f1, relevant source blobs unchanged from earlier pinned host binary. GCC -O3 -std=c++20 -pthread -ffp-contract=off -Wall -Wextra -Wno-unused-parameter; binary SHA256 a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b. CLI version0.3.1, --shorthand --jsonl --phase0 --stdin --fast and baseline_echo_off/lattice5_echo_on/lattice+tempo-adapt. Audio timeline event timestamp, not live display latency. A no-event stream may produce no ended row; check contiguous sequence and monotonicity, at most one terminal ended event, without forcing nonempty output. Every run completed. No lexical data output.

| whisper condition | baseline hit350 / unique | lattice hit350 / unique | adaptive hit350 / unique |
|---|---:|---:|---:|
| clean |71/71|71/71|71/71|
| quiet12 |70/70|70/70|70/70|
| tempo1.5 |74/74|74/74|74/74|
| tempo3 |75/75|75/75|75/75|
| breath10 |58/57|57/52|57/52|
| breath0 |45/39|44/35|44/35|
| echo |70/70|70/70|70/70|
| tempo3+breath0+echo |55/51|53/44|53/44|

All denominator76. Clean emitted active events811/460/499 baseline/lattice/adaptive; 120ms hit12/76 in all arms, 350ms71/76, p95 330ms. Worst adaptive 120ms12, unique35044, own clean timing F1 13.23%; baseline F1 26.38 (different reference count, not comparable as accuracy). Clean voiced normal-style control hit35060/61. 3,288 source-arm runs + corresponding background control runs, lexical rows0. Existing confirmed path is later than candidate timing by design; no Fold/renderer proof. Early UNKNOWN candidate with independent confirmation is a future design; don't replace existing runtime on these results alone.

## Reproducibility

The original six candidate arms reproduced exact across all 1096 conditions in second run with two additional shape arms. No production DB data. Source code and aggregate only; raw source, transcripts, and restricted derivative weights not published. Use verified Expresso dev parquet and prior respiration-inputs.json PCM source procedure.

    OPENBLAS_NUM_THREADS=1 python whisper_phase_stress.py --data /private/dev.parquet --breath /private/breath-pcm --manifest respiration-inputs.json --prior-manifest heldout-expresso-inputs.json --out /tmp/whisper.json
    OPENBLAS_NUM_THREADS=1 python whisper_live_cli_stress.py --cli /path/to/wkhush --data /private/dev.parquet --breath /private/breath-pcm --manifest respiration-inputs.json --prior-manifest heldout-expresso-inputs.json --out /tmp/cli.json

Next: real Korean whisper and independent annotated phoneme/syllable onset, then stress clean and masked whisper vs breath-only; distinguish early raw display from verified lexical output and phase confirmation.

Full private numeric evidence hashes: original candidate run f2c840958ecf99211e6e71abc1d382ec8bfbd967019317b3170b9268a6958b53; additional shape arm run 1a1ce52455b4028b7be6131169232ed0afd0e1aab1ed483a946732d0b5471706; actual CLI run 0bb4d04ab5b1927807a10be84cc34f6b6ffb56f1bdbd958f03182d14a2d4591a.

## Owner follow-up: articulatory t0 and breath-event boundary

For nonperiodic whisper/breath airflow, propose a provisional acoustic event where the predicted flow/resonance trajectory changes, not where vocal-fold periodic phase changes. Keep a nonlexical airflow label separate from a confirmed linguistic syllable. A t0 candidate alone is insufficient for dictionary or hit-count promotion.

Distinguish articulatory t0 (onset of lip/tongue/jaw movement), acoustic t0 (first observable resonance/airflow perturbation), and confirmed linguistic boundary. The first may precede audible speech and can be unobservable from microphone-only input. [Chandrasekaran et al., 2009](https://pmc.ncbi.nlm.nih.gov/articles/PMC2700967/) measured mouth opening/resonance relationships and context-dependent visual leads in selected speech contexts (roughly 100–300ms; not a fixed universal offset). Audio-only path should estimate reliable band-envelope/shape departures and retain UNKNOWN; visual timing is a separately consented validation channel, not a required runtime input. The prior phase-residual core is auxiliary for voiced or stable resonant components; no hard phase criterion for whisper. Measure both articulatory and acoustic reference boundaries if independently available, false breath→syllable promotions and candidate-to-confirm latency. No automatic new lexical DB labels.
