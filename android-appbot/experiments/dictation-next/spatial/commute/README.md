# Commute and acoustic scene experiments (host only; review-only)

This source-and-aggregate collection has no product wiring. It is not evidence of
real Fold5 stereo capture, improved default recognition, 3D localization, or a
navigation aid. Native AppBot behavior, permissions, capture lifecycle, speaker
identity, and IME are unchanged. Never erase a word based on direction alone.

* [Fan / whisper VAD](fan/README.md): genuine public recordings, 16 mixtures.
* [Road / wet traffic](road/README.md): 72 mixture conditions, 108 spatial holdout
  conditions and 12 whole-span native ASR decodes.
* [Commute stress and moving interference](road/commute_README.md): 72 severe
  compound mixtures, 24 whole-span ASR decodes, 36 moving source conditions.
* [Adaptive direction tracking and hypothetical acoustic map](road/adaptive_README.md):
  60 actual-waveform tracking scenarios and 128 simulated pose/position scenarios.
* [Phone motion compensation](motion/README.md): assumed geometry, simulated sensor
  uncertainty, not a physical sensor or handset test.

Promote stationary accumulated position hypotheses only when the evidence supports
them; a moving source needs a motion model. Treat co-direction, reflections,
near-dual-mono and ambiguous identities as unreliable. None of these results
justify automatic denoising: more intelligible waveforms can still produce
worse transcripts, especially in adverse commute conditions.

## Explicit reproduction
Copy the selected subdirectory outside the Git checkout to a disposable scratch
directory. All Python entrypoints print usage and exit successfully with no
arguments; explicit `--run` is required. The experiment will refuse to run in
a Git checkout. Install dependencies in the scratch environment only (Python
3.12, numpy, scipy, FFmpeg, a C++ compiler). Use pinned whisper.cpp
`96ec4d9823e9d0211944172da35f9f29134af990` and data-only public models of the
exact hashes specified in the documents. Build its shared libraries under
`whispercpp/build/bin` in the scratch copy and set `LD_LIBRARY_PATH`.
Retrieve the documented public fixtures, verify their hashes against the
metadata; no scripts retrieve user recordings or authorize device access. The
dataset-server rows API can recreate public `refs.json` with fields id, ref,
condition, sha, dataset for the scoring entrypoints. No audio, weights, private
transcripts, or identity data are checked in.

In scratch: `python fan_vad_test.py --run`, `python road_test.py --run`,
`python road_holdout.py --run`, then build `asr.cpp` against pinned
libwhisper and run on the generated public-input eval buffers only.
`python score.py --run` aggregates the local output. Likewise
`python commute_test.py --run` then run asr on commute buffers and aggregate
with `python commute_score.py --run`. Tracks/map:
`python track_noise.py --run`, `python adaptive_tracker.py --run`,
`python robust_tracker.py --run`, `python mapping.py --run`.
No decoder invocation or network happens in app builds. Discard scratch PCM
and transcript output after aggregate metrics are computed. Source attribution
and SHA-256s are included in the nested READMEs/assets JSON. Protected recordings,
raw user data, and phone sensor streams are not part of this research.
