# t₀ candidate dispatch — real breathing, non-linguistic resonance, articulatory feasibility

**Experimental only; no live tracker modifications, lexical promotion or production accuracy claim.** Owner's direction: initial t₀ speech/non-speech candidate selection, continuation on a separate resonance track, physical plausibility for articulatory candidates. Current source `lattice_runner.hpp` calls `apply_phase0` only after accepting a syllable; that is NOT an upstream initial candidate classifier. Preserve existing path and outputs. Proposed first-rise candidate stream dispatches before acceptance, evaluates cheaply from rolling pre-onset history, keeps UNKNOWN when evidence is weak, and later updates the same track instead of blocking audio or other speakers. Existing signed APK/CLI unchanged.

## Real breath controls (CC BY-NC 4.0; independent of earlier synthetic noise)
Nine published studio recordings (47.58825 s total), all nonlexical respiratory gestures, from Harmonic Frontier Audio previews: [airflow](https://huggingface.co/datasets/Harmonic-Frontier-Audio/Breath_and_Noise_Airstreams_Preview), [inhales](https://huggingface.co/datasets/Harmonic-Frontier-Audio/Inhales_and_Reverse_Phonation_Preview) and [cycles](https://huggingface.co/datasets/Harmonic-Frontier-Audio/Breathing_Cycles_and_Physiological_Patterns_Preview). Clip-level source metadata specifies 3 exhale, 2 inhale (one gasp and one nonphonated inward whisper), 3 bidirectional respiratory cycles and 1 ingressive→egressive mixed transition; **not time-aligned respiratory direction labels**. All nine exact source bytes verified against pinned repository lfs SHA256 and decoded mono16k PCM SHA256. No commercialization, sound redistribution, speaker identity or language content; no audio included. Single recording chain, small preview, no participant-disjoint classification accuracy possible.

| nonlexical breath input | t₀ lattice accepted candidates existing | previous shape-change gain+cut |
|---|---:|---:|
| exhale decrescendo | 1 | 1 |
| exhale steady | 1 | 1 |
| exhale bursts | 3 | 3 |
| fast shallow cycles | 8 | 10 |
| hold inhale cycles | 3 | 3 |
| relaxed cycles | 7 | 10 |
| low inhale→exhale transition | 0 | 2 |
| sharp gasp | 1 | 0 |
| inward unvoiced whisper | 2 | 3 |
| total | 26 | 33 |

Both methods falsely report events in 8/9 clips; proposed amplification **fails** real nonlinguistic controls. Fixed +12 dB 26 events/8 clips; shape-change gain without cut 30/9. Inward vs outward medians of spectral centroid overlap (359–1396 vs 680–1244 Hz); 312–3375 / >3375 Hz ratio also overlaps (8.54–23.20 vs 8.77–30.21 dB). No direction-specific hard threshold. All nine have 100 ms spectral residual shape-change medians 1.80–2.44 dB, vs 4.06–6.49 dB in four Mandarin whispered clips, useful but not enough at individual onset. At accepted event, preceding 100 ms shape evidence is missing in 9/19 original whisper candidates and 35/52 amplified candidates, compared to 5/26 and 8/33 breath candidates. Hard threshold median≥3.5 dB would retain 9/19 and 16/52 whisper candidates vs 3/26 and 5/33 nonlexical breath. Thus abstain/soft ranking rather than hard reject. Timing context matters: normal speech is often expelled after a quick inspiration, but inward phonation and mixed cycles exist. [Wang et al., inspiratory loci](https://pmc.ncbi.nlm.nih.gov/articles/PMC3394888/) and [Werner et al., breath acoustics](https://doi.org/10.1044/2023_JSLHR-23-00112) motivate breath group/context and source-filter modeling. Werner et al. 2024 compared 134 people and static 3D-printed tract configurations: the direction mattered for several consonants/vowels, but breath noise often resembled a central vowel without phonation. This explains why raw resonance alone cannot establish phoneme or airflow direction; no physiological monitoring claim. [2026 annotated inhale/exhale study](https://www.mdpi.com/2076-3417/16/12/6187) explicitly finds inhalation detection harder, independent sensor/time labels preferable.

## Isolated synthetic non-speech acoustic proxy tests
No copyrighted music, songs, instruments recordings, melodic sequence or weapon sounds fetched or generated. Single stationary frequency and damped/resonant synthetic diagnostic waveforms only; not real instrument classification. Twenty clips per family with varied frequencies, amplitudes, phases. Existing vs shape-change gain+cut: stationary harmonic 0/20→5/20 false clips; amplitude-modulated harmonic 19/20→20/20; damped same-frequency pulses 10/20→6/20; modulated band resonator 20/20→20/20. It confirms that both voiced-like resonance and low-level dynamic cues can mimic syllables. No unvalidated noise filter adoption. Future tests should use clearly licensed isolated nonspeech sounds, and keep generic physical sound discovery separate from lexical acceptance.

## Research C++ cubic constraint primitive
Birkholz, Jackèl & Kröger (ICASSP 2006), [3D tract model and control](https://speechtrainer.eu/documents/Birkholz_etal_2006_Icassp.pdf): 23 parameters, tongue contour uses rational Bézier segments and circular arcs, gestural controls address incompatible combinations. [Smoothness for acoustic-to-articulatory inversion](https://pmc.ncbi.nlm.nih.gov/articles/PMC2981125/) shows the inverse is many-to-one and trajectory regularization matters. [Phonetic constraints](https://pubmed.ncbi.nlm.nih.gov/18397035/) studies physiologically plausible articulator coupling. [VocalTractLab](https://www.vocaltractlab.de/index.php?page=vocaltractlab-features) is a candidate offline simulator; do not run it in the live audio callback.

`articulatory_bezier.hpp`: original geometric primitive computes cubic coordinate extrema using derivative roots, peak velocity from quadratic derivative extrema, endpoint maximum absolute acceleration, and soft motion cost. Test model relative geometry with upper–lower lip gap≥0 (closure permitted); a control point outside bounds is **not** proof that the curve exceeds bounds. 30,010 tests pass including 10,000 deterministic random curves checked against 1,001 sample grids, max dense-vs-analytic bound gap 2.7e-6. Host simple scalar test 1,024 coordinates ×1,000 rounds 13.759 ms total, ~13.76 µs per 1,024 scalar curves. No calibrated anatomical values or actual tracks, no mobile timing, no 3D simulation, no identity result. All numerical limits in unit tests are fixtures, NOT human limits. Integrate only as a bounded optional candidate cost in existing per-utterance/per-speaker resonance track after real evidence. No hard rejection based on an unobservable latent configuration; impossible verified model geometry can lower candidate rank, uncertainty stays UNKNOWN.

## Reproduce
Exact same pinned CLI and mono PCM conversion as first experiment. `respiration-inputs.json` lists source URLs, license, lfs and PCM hashes, and clip label metadata; no raw sound. Decode with FFmpeg `-vn -ac 1 -ar 16000 -f s16le` with basename `.pcm`. For paired Mandarin WAVs refer to `inputs.json`.

```sh
python respiration_probe.py --cli /exact/wkhush --input-dir /local/breath-pcm --output /tmp/respiration.json
python negative_controls.py --cli /exact/wkhush --input-dir /local/breath-pcm --speech-dir /local/mandarin-wavs --output /tmp/shape.json
python negative_controls.py --cli /exact/wkhush --input-dir /local/breath-pcm --output /tmp/instrument.json --instrument-proxy
g++ -std=c++20 -O3 -Wall -Wextra -Werror -ffp-contract=off test_articulatory_bezier.cpp -o /tmp/art && /tmp/art
```

All three numeric JSON replays byte-identical. Test exact data: respiratory clip classification not inferred; report candidate counts, unknown evidence, then later actual onset precision/recall, CER, anonymous track merge/split, and latency. No upload of owner recordings or rendered audio.

Result SHA256: respiration `14d3d7ec441ccfe9a0395e5341ede8f935da990e9e6e5e0b434d554fd7c753fb`; shape `7bcf1f67fdf94d3f7768f9a8ddd69334a39a8adb7766fa5f442e2843d68c0414`; synthetic acoustic proxy `47c66d5c67267fad2dc8af1be3b415f7290d9f1c3ce2ae0eef7ecf0b4ff1ee63`.
