# Rank15 band-onset advisory (host research)

This source-only experiment **does not change the shipped recognizer, canonical rank15 code, microphone path, packaging, or decoder**. It supplies a research feature and a closed-set candidate comparison. No captured audio, transcripts, identity profiles, model binaries, or user data are included. All test waveforms are generated in memory.

## Feature

Use the existing 8 frequency bands (70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197 Hz edges; at 16 kHz, the highest represented frequency is Nyquist). Preserve the canonical 512-sample Hann frame and 160-sample hop, original FFT recurrence and rank ordering. The experiment additionally represents eight relative positive band-energy changes as a single 32-bit advisory value (eight four-bit strengths). A separate adaptive floor and previous energy for each band avoid a global energy gate. Overlapping frames give 10 ms temporal order, not precise within-window ordering. The first window establishes a floor, never invents an onset. Rise strength is prioritized, with optional fall weight no greater than one half; the default excludes falling edges. Recent weaker reappearances in the same band receive an advisory discount. The outer bands are still available as noise cues. None of these is a hard speech gate or lexical classification. A genuine weaker repeated band also gets discounted in a deterministic test (12 to 2), so the feature cannot identify a reflection on its own. Multi-band transitions and independent evidence are required before classifying an impact or removing waveform energy.

## Acoustic tests and scoring protocol

- Exact original `DeferredRecognitionQueue.kt` source SHA256: `a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4`, SDK main at `76a7261501217194fb95dab428bb1ed85f7c41ac`; `run.sh` refuses mismatched source bytes. The canonical rank15 query symbols are obtained by calling the original `RetrySoundCode.sketch()` directly.
- JUnit covers weak-band evidence behind a loud tone, reflections, reset, input preservation and 97-frame canonical parity, optional fall weighting and the genuine repeated-band limitation. Controlled burst direct/new strength 15/15, unattenuated echo 7, onset-only echo 2, half-fall echo 3.
- `generate.mjs`: 24 authored test phrase fixtures, eSpeak-ng npm 1.0.2 WASM, GPL-3.0-or-later, tarball SHA256 `01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05`. Generator not bundled. Fixture speech is synthesized, not recorded. Reference voice `ko` speed155/pitch50; independent synthesis configuration speed170/pitch65; `ko+whisper` is a pseudo-whisper, not human whisper.
- First 12 labels development, last 12 held-out labels test, separate 12-label closed-set galleries. Same-source perturbations and separately generated configurations: clean, PA-bandpass/reverb, 2 dB SNR added engine-like + white noise, noise+reverb; two deterministic independent noise seeds per noise condition. 216 probes per split, 432 total. Source configurations share the same synthesizer. There is no independent human test or human-voice claim.
- Baseline uses 24 time-resampled rank15 symbols and normalized Hamming-DTW. The top 8 candidates receive additive 24-pool onset L1 distance. Select among rise-only/half-fall and weights 0.025–0.5 on dev only: require no clean Top1/Top5 regression, strict noisy Top1 improvement, and no noisy Top5 regression. Chosen rise-only 0.5. The reusable `rerank_candidates` function retains the original baseline exactly for weight zero or missing/invalid onset evidence; source-specific onset is matched to each candidate reference. Four standalone regression tests cover fallback, zero-weight parity, bounded reranking and invalid weights. Top1 requires a unique minimum; Top5 counts ties conservatively. The controlled candidate comparison is separate from ASR/transcription.

| Held-out test scope | n | Top1 baseline → onset | Top5 baseline → onset |
|---|---:|---:|---:|
| All | 216 | 102 → 130 | 189 → 202 |
| Clean | 36 | 32 → 36 | 36 → 36 |
| Nonclean | 180 | 70 → 94 | 153 → 166 |
| Noise + reverb | 72 | 25 → 34 | 61 → 64 |
| Separate synthesis config, noise + reverb | 24 | 9 → 11 | 22 → 23 |
| Pseudo-whisper, noise + reverb | 24 | 8 → 12 | 20 → 21 |

The synthetic generator process wall clock is fixed at 1700000000000 ms to reproduce eSpeak breath noise. Two complete fixed-clock runs with the same pinned tools produced byte-identical aggregate JSON (including the reusable reranker run). Unseeded preflight runs revealed stochastic pseudo-whisper sensitivity: one held-out noise+reverb Top1 result improved 5→7 of 24, another regressed 7→6 despite Top5 16→17. This adverse result is retained and prohibits automatic promotion. The current SDK source uses `RetrySoundCode.sketch` only for the deferred-review queue descriptor; there is no production lexical rank15 candidate lookup to attach this reranker to. A separate rank15 candidate search experiment is not the shipped recognition path.

This is **synthetic phrase retrieval only**, not human Korean whisper, unrestricted transcription accuracy, comparable WER, model superiority, true room reflectivity, or Fold5 latency. Negative result risk: shallow repetition discount could penalize true repeats. Even with a held-out label split the same synthesis engine limits generalization. No runtime adoption until independent human normal/whisper and real interference/reverb holdout, realistic vocabulary-size ranking, latency and regression checks. Onset is a soft candidate score, not a subtraction mask.

## Prior work and follow-up

- Chanwoo Kim and Richard M. Stern, [Nonlinear Enhancement of Onset for Robust Speech Recognition](https://www.isca-archive.org/interspeech_2010/kim10f_interspeech.pdf), Interspeech 2010: onset enhancement by suppressing sustained/falling components; compare against exponential smoothing/subtraction rather than treating onset emphasis as novel.
- Park et al., [Interspeech 2014 subband onset and binaural cues](https://www.isca-archive.org/interspeech_2014/park14_interspeech.pdf): compare per-band onset and cross-channel agreement for independent evidence rather than infer spatial/direct-path origin from mono energy alone.
- [Chronset](https://pmc.ncbi.nlm.nih.gov/articles/PMC5628189/): multi-feature onset detection, including unvoiced events; compare future temporal cue combinations instead of depending on a single rise. These references motivate experiments, not proof of the present feature or novelty.

## Reproduce

Supply already obtained Kotlin 2.0.20 compiler dependency directory and JUnit 4.13.2 + Hamcrest 1.3 directory. Requires Java, Python 3 with NumPy/SciPy, Node, and pinned eSpeak archive only for benchmark. No network or auto-download by these tools. All scripts default to usage and no work. Run from this directory:

```sh
./run.sh --unit KOTLIN_JARS JUNIT_JARS
./run.sh --benchmark KOTLIN_JARS JUNIT_JARS ESPEAK_TGZ REPORT.json
```

Benchmark writes only aggregate counts to explicit `REPORT.json`; use an absolute output path outside the source tree for local reruns. `aggregate.json` is the committed reproducible result, not a recording or per-utterance transcript. The benchmark produces no raw audio files on disk, only RAM pipes; scratch compiler artifacts are removed on exit.

## Boundary evidence and bounded onset hypotheses

`Rank15BoundaryOnsetFlow` consumes the actual borrowed overlapping band-energy array once per FFT. `primary` remains the original rise-only onset frame and exact rank15 diagnostic; `alternative` is at most one reset-landmark hypothesis for 12 hops. The independent `boundaryCue`, `externalBoundary` and `continuity` fields are not lexical scores, calibrated probabilities, speaker identity, or verified word/syllable boundaries. Only externally credible, independently established boundaries can clear recurrence peak/age on the primary detector; this retains its adaptive floor and previous-energy values. A word/beat hint or acoustic valley-and-restart is ambiguous and branches, retaining primary. No primary reset on an ambiguous cue, no hard cut; `stop` clears both states and rejects further frames until an explicit `reset`. An utterance/session or route change must reset the worker-owned flow. The existing candidate benchmark and reusable reranker are unchanged: a complete 432-probe fixed-clock rerun after the shared FFT refactor produced byte-identical aggregate JSON.

`FallingConsensus` treats a non-silent momentary valley as a candidate when at least two relevant interior bands decline across two hops; outer, absent, near-floor and very weak leakage bands are ignored **for this boundary evidence only**, never for primary feature extraction. Competing rises break consensus. Pending decline expires after 12 hops. A later meaningful increase in at least two previously falling bands produces only `AMBIGUOUS_RESTART`, never a credible reset. This avoids some transient leakage and cannot distinguish actual new speech from a delayed reflected rise. The rule may also miss single-band or very weak restarts, which continue to produce ordinary primary onset evidence. Subsequent high-entropy blended speech is not the primary onset signature. Continuity is separate weighted overlap of consecutive nonzero rise profiles, not part of the boundary selection. Both onset branches consume the same FFT results synchronously; the scratch energy and spectrum are cleared in `finally`.

Controlled synthetic regression results (not annotated human syllables):

- Initial any-band fresh-rise prototype emitted one false ambiguous restart for decaying echo-only PCM, identical to true generated non-silent valley. Requiring significant relevant-band recurrence preserved one true restart and reduced that false ambiguity to zero; echo-only still reports decline-pending.
- Held-out additive noise fixtures (3 amplitude levels × 3 seeds, with a continuous 125 Hz tone): generated restart observations 9/9; echo-only false ambiguity 0/9. A delayed renewed echo can still yield ambiguity in the separate scalar test. These 18 controlled signals cannot establish real-room specificity.
- Credible externally labeled synthetic same-band repeat behind a strong tone: rise score 2→7, exact canonical rank15 diagnostics equal, borrowed PCM unchanged. This is a labeled generation offset, not a detected syllable. Ambiguity retains both branches without accepting either; branch lifetime is bounded, stop/reset clears both and pending state.
- Integrated PCM tests compare primary frames against the unchanged standalone rise-only detector on every window and verify equal rank15 for each alternate. The checked canonical `RetrySoundCode.sketch()` parity test remains in the suite (97 frames). No production wiring, binary change or automatic syllable confirmation.
