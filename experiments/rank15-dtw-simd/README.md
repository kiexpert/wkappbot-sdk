# Exact DTW24 16-lane SIMD (host-only optional experiment)

**Trigger → action:** if the exact native DTW24 scorer dominates host representative selection, try vectorizing *across independent references*, not changing the comparator, rank15 codes, labels, sort order, tie handling, or DB. Retain the original scalar C++ fallback and Python source comparator. Enable only on an independently verified target; never claim Android acceleration from x86 results.

## Exactness and CPU dispatch

Uses `../rank15-dtw-native/dtw24_native.cpp` unchanged (PR #1587), linked into the same library. `tile16` transposes 16 references of 24 u16 codes, computes XOR Hamming cost using AVX2 byte nibble LUT and sums bytes per u16, then uses the exact ±4-band weighted DTW recurrence from `Rank15CandidateSearch.kt` and `rank15_core.py`. The first cost is double weighted; horizontal/vertical weights are one, diagonal two. Every lane is independent. Integer DP values fit u16: finite complete path ≤48×15=720; INF=30000 plus maximum local 30 <65536; only reachable cells are overwritten, same band boundaries as the base pointer recurrence. Original ordering and all equal-distance results stay intact. No pruning, approximation, nearest-only shortcut, canonical modification, or persisted reference transpose. Tiles of 16 are used only when available; partial tails go through the existing scalar scorer.

On GCC/Clang x86 the AVX2 function is isolated with the target attribute. Generic dispatch and fallback contain no AVX instructions. `__builtin_cpu_supports("avx2")` guards CPU/OS support. `force_scalar=True` lets users compare fallback. `WK_FORCE_NO_AVX2` disables SIMD compilation entirely; on non-x86 the source uses the portable fallback only. Do not compile this library globally with `-march=native`, `-mavx2`, or any CPU-specific flags: that can defeat the runtime guard in generic functions. No NEON implementation or ARM execution is claimed. The Python wrapper inherits shape/dtype/range validation from the original NativeBatch.

## Reproducible x86_64 Linux commands

Requires C++20 GCC/Clang, Python/NumPy, previous experimental source directories `rank15-dtw-native` and `rank15-representative-opt` (PR #1587 and #1584). From repository root:

```sh
cd experiments/rank15-dtw-simd
# Compile optimized scalar baseline locally for fair performance comparison only.
g++ -std=c++20 -O3 -march=native -fPIC -shared -Wall -Wextra -Werror \
  ../rank15-dtw-native/dtw24_native.cpp -o libbaseline.so
# Capability-safe library with isolated AVX2 hot function.
g++ -std=c++20 -O3 -march=x86-64 -mno-avx -mno-avx2 -fPIC -shared -Wall -Wextra -Werror \
  dtw24_simd.cpp ../rank15-dtw-native/dtw24_native.cpp -o libsimd.so
# Explicit portable-only build to test disabled dispatch.
g++ -std=c++20 -O3 -march=x86-64 -mno-avx -mno-avx2 -DWK_FORCE_NO_AVX2 -fPIC -shared -Wall -Wextra -Werror \
  dtw24_simd.cpp ../rank15-dtw-native/dtw24_native.cpp -o libscalar.so
python test_simd.py --core ../rank15-expansion/rank15_core.py --baseline ./libbaseline.so --library ./libsimd.so
python test_simd.py --core ../rank15-expansion/rank15_core.py --baseline ./libbaseline.so --library ./libscalar.so --expect-disabled
```

If the CPU lacks AVX2, the normal test reports no AVX2 and proves fallback only. For non-x86 build, omit the x86-specific flags; it still uses scalar fallback, not a verified ARM accelerated mode. Do not deploy a downloaded unaudited shared object; build on target. If compilation or parity fails, retain the unchanged native scalar or pinned Python comparator. The disabled build is used to test branch/compile behavior, not an actual non-AVX2 hardware environment.

```sh
python benchmark_simd.py --core ../rank15-expansion/rank15_core.py --baseline ./libbaseline.so --library ./libsimd.so \
  --inputs /path/to/normalized-candidates.ndjson.gz --folds /path/to/private-source-map.json \
  --output /path/to/new-report.json
```

Same established normalized NDJSON, source map and leave-one-recording-out workflow as previous native benchmark; compact binary index requires explicit conversion. Every valid real observation belongs to the reference bank in other folds. Report only aggregate counts and timing; no identifiers, raw audio or source hashes. No input modification. New output only, aliases/existing outputs rejected. Alternate order of scalar/SIMD/forced-fallback per query and cohort. Timing includes wrapper validation, copying when necessary and output allocation; complete medoid pipeline includes exact matrix and existing weighted greedy selection, not ingestion or PCM extraction.

## Verified host results

GCC 14.2, EPYC 7763 x86_64, runtime AVX2 true; 16,137 valid observed acoustic windows, six real-human technical recording sources, 96 leave-one-source-out sampled queries. All 1,290,960 distances exactly equal pinned Python, optimized native scalar, SIMD and forced-portable. All 20 minimum-tie cases preserve stable ordering. Across 36 64-item representative cohorts: 147,456/147,456 exact scores and 1,152/1,152 identical representative IDs with unchanged nearest vectors. 62,370 synthetic comparisons each on enabled and disabled builds, including adversarial/ties, zero, 0..33 block edges, tails64±1 and128±1, invalid shapes/dtypes/range and strided arrays. Both compile with -Werror. Disassembly finds AVX instructions only inside `tile16`; disabled build has none. This is static check on this compiled host artifact, not future compiler assurance.

| Actual comparator/pipeline metric | Native baseline | SIMD | Forced portable |
|---|---:|---:|---:|
| query median | 5.56 ms | 0.657 ms | 9.63 ms |
| query p95 | 6.78 ms | 0.863 ms | 11.65 ms |
| queries total | 0.530 s | 0.0667 s (7.94×) | 0.939 s |
| complete medoid pipeline | 0.158 s | 0.090 s (1.75×) | 0.171 s |

Tile scratch: 24×16×2 B=768 B transposed reference codes + 2×25×32 B=1600 B DP arrays, plus small locals; fixed independent of total bank. Combined peak process RSS 54,928 KiB, not per-mode isolate. Locally built SIMD shared library 19,776 B, disabled 15,520 B; no binaries tracked. This speedup is measured over the already optimized scalar native kernel, not against NumPy. Ties, exact scores and representative choices were identical; **no lexical, ASR, Fold5, realtime guarantee, DB pruning or release claim**. Remain opt-in until target integration and independent verification.

Source-map resolution accepts exact original source PCM hash, exact origin identifier or unique URL substring (including exact URL). Zero or multiple matching keys are errors; unsupported RSS platforms return null, not invented zero. Source metadata is not a speaker identity.
