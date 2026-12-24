# Dictation-next: spatial exploration (review-only)

No app wiring, Gradle dependency, runtime model, audio, decoded transcript, voiceprint, personal identity or private logs. This directory is offline research evidence, not a release feature. Running the seven entry scripts with no arguments is a no-op; explicit flags below are required. No automatic network access, device access or installation. Existing AppBot defaults and microphone safeguards remain intact.

## Reviewed experiments

* `korean/KNOWLEDGE.md`: exact pinned multilingual Whisper Tiny and public Zeroth-Korean benchmark, fixed synthetic stereo and repeated instrumental. Two-source MER 54/67→14/67; new two-source holdout 55/61→15/61. Four-source weakest source missing; no all-source proof. Synthetic not real-room.
* `korean/RESIDUAL_KNOWLEDGE.md`: HELD direction-only residual experiment. Exact directions 17/21→20/21, weak-source MER142→141/142; no reliable restoration, not defaults. Technical gate: no speaker row/extra decoder jobs from phase peaks alone.
* `ami/KNOWLEDGE.md`: actual synchronized public AMI ES2008a array channels, 48s calibration + 120s heldout, 12 bounded HTTP byte ranges verified. Three rows collide at same +.25 sample lag; guard abstains. Activity proxy, not diarization error rate or ASR. HOLD spatial-only row labels.

* `enrollment/README.md`: dual-window voiced enrollment, 9 genuine host native Small decodes on fresh Korean speech with synthetic stereo and public bus noise, raw edits111/130→54/130. Moving superiority not established; alternate only, no automatic switching. Standalone 6 synthetic gate tests require no downloads.

* [commute/README.md](commute/README.md): public fan/road/commute stress, moving-noise trajectories and hypothetical acoustic map. Strong waveform gains do not establish general ASR gains; not app defaults.

* [map-background/README.md](map-background/README.md): offline synthetic world-aligned dictation background; calibrated 3D/XY/bearing-only presentation and pose uncertainty gates, stable map while phone moves. No production wiring or Fold5 spatial accuracy claim.

## Reproduction

Use fresh isolated scratch. Python 3.12, NumPy2.3.5, SciPy1.17.0, pywhispercpp1.5.1 for the Korean model benchmark (see documented exact binary hashes); do not auto-install. Inputs under per-experiment ignored cache, outputs aggregate only. Public corpus identifiers in pins are corpus-scoped anonymous sample labels, not personal names or voiceprints. Do not download or store user recordings or transmit microphone data.

Korean: in `korean/`, explicit `python fetch_public.py --fetch --model` fetches the six pinned public recordings and optional exact 77,691,713-byte model; omit --model if already cached. Then `python benchmark.py --run`, `python heldout.py --run`, `python residual_peak.py --run`, `python residual_asr.py --run`. Use CPU2/OPENBLAS_NUM_THREADS=1/OMP_NUM_THREADS=2; see per-experiment docs. `python -m unittest test_benchmark test_residual` requires cache and checks report shape/math.

AMI: in `ami/`, after explicitly downloading official manual ZIP (22,887,865B) to ignored cache/manual.zip, `python fetch.py --fetch` retrieves only pinned ranges, checks HTTP206, exact payloads and checked-in hashes. `python score.py --run`, `python -m unittest test_score` require cache. Public manual source and checksums in KNOWLEDGE.md. Annotation uses only word interval timing, never word text or identity; output refers to anonymous rows by index.

## Data attribution and licenses

Zeroth-Korean — Lucas Jo and Wonkyum Lee, [OpenSLR40](https://openslr.org/40), CC BY 4.0, pinned `kresnik/zeroth_korean` revision in source. AMI Meeting Corpus — AMI Consortium, [official download](https://groups.inf.ed.ac.uk/ami/download/), CC BY 4.0 for signal/transcription/manual annotations. Exact v1.6.2 manual ZIP and range hashes included. Whisper model and whisper.cpp runtime MIT, official `ggerganov/whisper.cpp` immutable model revision/weight hash in source; pywhispercpp binding and other dependencies separately licensed by publishers. No original corpus content or weights bundled; CC BY 4.0 [license](https://creativecommons.org/licenses/by/4.0/).
