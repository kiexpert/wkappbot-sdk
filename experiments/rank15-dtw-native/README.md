# Exact DTW24 native batch acceleration (host experiment)

**Trigger → action.** When the exact DTW24 matrix dominates representative-selection runtime, keep the existing distance rule, input codes, candidate order, greedy selection, and ties. Experiment with this small host batch scorer before altering the search strategy. No canonical database, promotion, pruning, or Android change is made. No private data belongs in this directory.

## Source contract

Pinned source `2ba83643164ee5df53bfb2c04850c55c4ebabed8`:

- `android-appbot/app/src/main/java/kr/kivilab/appbot/ui/Rank15CandidateSearch.kt` Git blob `2ae717257da8a9d0f1c5271bd536f206139f1612`: fixed 24 positions, ±4 band, XOR popcount, first cell double weighted, diagonal weight 2 and horizontal/vertical weight 1, INF=30000. Its Kotlin implementation is still authoritative for app behavior.
- `experiments/rank15-expansion/rank15_core.py` Git blob `a4ea4ad21627554416d493d0aeb4e0330c14fe61`: same scalar and NumPy batched rule. Existing extractor, validity, and bank sampling remain unchanged.
- Existing `experiments/pronunciation-rank15-native-parity` validates the actual Kotlin PCM sketch against a Python port, not a C++ full-distance batch scorer. This experiment does not replace that pipeline.

This native port uses the same integer recurrence and `std::popcount`. Two fixed arrays are reused per reference, filling only unreachable band boundaries. Every reachable cell is overwritten. Distances remain exact integers; no approximation, reranking, or boundary tie removal. For all distances, use the full batch; do not substitute a nearest-only prune. The public Python entry point requires uint16 arrays (24,) and (M,24), rejects high-bit codes and does not silently cast. Full original sequence validation/sampling remains the responsibility of the pinned core loader. The caller must use a locally reviewed, compiled library, not an arbitrary downloaded shared object.

## Reproduce (Linux host, C++20, Python 3 + NumPy)

From repository root with `experiments/rank15-representative-opt` available (PR #1584):

```sh
cd experiments/rank15-dtw-native
g++ -std=c++20 -O3 -fPIC -shared -Wall -Wextra -Werror dtw24_native.cpp -o libdtw24.so
python test_native.py --core ../rank15-expansion/rank15_core.py --library ./libdtw24.so
```

To measure optimized host-local build, add `-march=native` and rebuild on the exact target CPU. Do not share that binary between incompatible architectures. The command above targets a portable baseline, not Android/JNI. Run synthetic parity before every use on a new toolchain. A missing compiler/library or mismatch means fall back to unchanged Python `core.dtw24_batch`, not a partial/native result. Do not silently patch production.

```sh
python benchmark.py --core ../rank15-expansion/rank15_core.py --library ./libdtw24.so \
  --inputs /path/to/normalized-candidates.ndjson.gz \
  --folds /path/to/private-source-map.json --output /path/to/new-report.json
```

The benchmark reads the existing representative optimizer normalized input schema; compact binary/index archives require an explicit conversion. `--folds` needs a `source_map` object mapping unique URL patterns to `{ "source": "recording-id", "domain": "description" }`; leave-one-source-out uses that source key, not arbitrary variants. No path or ID is emitted in the aggregate report. All original records remain intact and all valid observations serve as references in other source folds. Query sample count defaults to 16 per source, seed fixed. The benchmark compares exact scores, stable sorting/ties, and complete existing weighted greedy medoid IDs/nearest vectors on 64-item cohorts with 32 representatives. It includes Python wrapper validation, allocation and medoid selection time, but not source ingestion/PCM extraction, app rendering, or storage. Timings alternate execution order per query/group to reduce order bias; wall clock depends on machine/load. Output path must not exist or alias any input.

## Technical speech results (host only)

GCC 14.2, x86_64 EPYC 7763, `-O3 -march=native`, six public real-human speech source recordings, 16,137 valid Rank15 windows (68 short/null excluded), 96 sampled leave-one-recording-out queries. 1,290,960/1,290,960 exact scores; 20 minimum-tie cases stable. 36 representative groups, 147,456/147,456 exact matrix pair scores and 1,152/1,152 identical selected IDs. 39,140 additional synthetic scores checked including adversarial full 15-bit range, duplicate, ties, scalar baseline, invalid input, strided and empty cases.

| Metric | Existing Python | Native host |
|---|---:|---:|
| Query median | 30.56 ms | 5.74 ms |
| Query p95 | 40.86 ms | 8.26 ms |
| 96 queries total | 3.063 s | 0.586 s (5.22×) |
| Full medoid pipeline total | 4.926 s | 0.142 s (34.81×) |

Native kernel's two `int[25]` arrays are 200 bytes on this host; Python DP's two int32 matrices alone require 2×M×25×4 bytes (3,227,400 bytes at M=16,137), not counting temporaries. Native wrapper still allocates output and input validation/copy when necessary. Measured whole-process peak RSS combined 53,076 KiB; this is not isolated per-engine RAM. Local machine-specific shared object 15,104 bytes, not committed. This is exact parity on host candidate codes, NOT a lexical recognition score, throughput guarantee on Samsung Fold, a reduction of original token count, or a new backend deployment. Do not use elapsed time as evidence of speech accuracy.

Source-map resolution accepts exact original source PCM hash, exact origin identifier or unique URL substring (including exact URL). Zero or multiple matching keys are errors; unsupported RSS platforms return null, not invented zero. Source metadata is not a speaker identity.
