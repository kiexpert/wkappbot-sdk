# Source-only recovery prototypes, not integrated

The public research checkpoint above describes frozen aggregate results. These standalone sources are original research helpers under the repository's existing license, isolated from the product. No audio, trained model, or private/independent dataset is included. A candidate is not an accepted answer or a future authorization.

## Local causal sample-energy helper

The original advisory onset helper and 49-line rolling-energy refinement are preserved with a neutral standalone package; the synthetic host proof only checks bounds, route-coordinate offset parity, suffix independence, absent/invalid abstention and unchanged PCM. The helper uses existing calibration RMS and already observed samples; no VAD, archive, source association or lexical acceptance. This standalone source is not the separate current disabled worker candidate.

From this directory, with Kotlin 2.0.20 and JDK:
```sh
kotlinc onset/*.kt -Werror -include-runtime -d /tmp/onset-recovery.jar
java -jar /tmp/onset-recovery.jar
```
The printed timing is this host's current microbenchmark, not Android or a full recognizer. Source-only checkpoint replay passed the helper contracts, host p95 9.057µs (separate from the earlier measured8.466µs). Prior fresh-panel aggregate cannot be reconstructed from the small synthetic helper fixture.

## Public same-bank prefix benchmark

Original C++20 lookup prototype compares sorted packed prefix posting lists with exhaustive linear scan; nearest 24-position Hamming skips exhaustive search only if the minimum-distance-zero bound is proven, retaining all equal observations. This is diagnostic sequence lookup, not production DTW/ASR. Run only on the generated little-endian replay from the pinned public bank; it is not an arbitrary input parser or product index.

From the SDK repository root, use a fresh temporary working directory:
```sh
work=$(mktemp -d)
demo=experiments/whisper-domain/recovery-research-2026-12-27/prefix
python "$demo/public_replay.py" android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin "$work/replay.bin"
c++ -O3 -std=c++20 "$demo/bench.cpp" -o "$work/bench"
"$work/bench" "$work/replay.bin"
```

Exact checkpoint replay observed postings parity256/256 at each prefix, whole-key truth hit256/256, zero-certified256/256 and strict nearest227/256 because aliases remain. Current host warm prefix1 p95 .491µs vs14.086µs linear; this is not independent recognition. No independent holdout is included, so only the same-bank replay, not the historical independent cross-engine metrics, is reproducible here. The independently measured held-out aggregate is recorded in the dated recovery note. No automatic interpretation or new dictionary release.
