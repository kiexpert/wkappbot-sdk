# Rank15 stored 2× rate shortlist review (2026-12-30)

Candidate-only host experiment, source commit
`a117ac7bb711774c9029f46337c991a802cace3e` (PR #1678).
No canonical insert, deletion, new DB schema, source audio or runtime change.

## Reproduce

Use the existing official 114,575-row public Rank15 pool, raw SHA-256
`f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc`.
The script checks exact hash and integrity, opens SQLite immutable/read-only,
uses temporary in-memory sort, and verifies the original hash again at the end.
No pool copy or frames are emitted; only aggregate results appear on stdout.

- `python3 -S shortlist_recall.py`: help only, exit 0, no NumPy import/workload.
- `python3 shortlist_recall.py --pool /path/to/main_pool.sqlite > results.json`:
  full benchmark (Python 3 + NumPy; version recorded in JSON). Missing dependency,
  wrong source or invalid arguments fail nonzero; no fake success.

Namespace: `lang=ko, noise=clean, mode=normal|whisper`. Each mode has
rate-1 references, rate-2 stored token queries, and represents 300 seeded queries
chosen without replacement after filtering invalid codes and removing query
frame hashes identical to any gallery hash. Sort records by existing row
SHA-256 before drawing; NumPy default_rng seed 20261230 independently per
mode. Label coverage requires the query label to exist in the reference gallery.
Normal: 3,282 labels, 7,751 reference observations, 3,022 eligible queries.
Whisper-tagged: 3,261 labels, 7,545 reference observations, 3,022 eligible queries.

Coarse score: uniformly resample token sequences to B points using rounded,
ties-to-even indices; sum 15-bit XOR population count at each sampled position;
minimum score per label. Select Kth distinct label score and all boundary ties.
More than cap candidates is overflow and counted as miss (not silently dropped).
Known-label inclusion is coarse recall, not final fine DTW, exhaustive-nearest
recall, lexical recognition, speaker recognition or real human accuracy.
Stored pool mode tags do not establish true human whispered speech, and
same-source-family separation is not established. Host coarse timer excludes
gallery preprocessing and later DTW; it is not a physical Android latency test.

## Result

| Points | K | Cap | Normal /300 | Whisper-tagged /300 | Overall /600 | Overflow |
|---:|---:|---:|---:|---:|---:|---:|
|8|24|40|215|207|70.33% (422)|4|
|8|48|96|252|239|81.83% (491)|0|
|32|24|40|270|281|91.83% (551)|0|
|32|48|96|287|291|96.33% (578)|0|
|32|96|192|298|295|98.83% (593)|0|
|32|192|384|298|297|99.17% (595)|0|

## Existing implementation boundaries

- `Rank15CandidateSearch.kt`: built-in maximum 897 labels, 10 observations
  per label, sampled Hamming 8 / shortlist top24 / cap40, DTW24 ±4,
  top5 retaining score ties. The default path can include more stored rates;
  this experiment deliberately holds references at rate 1 to isolate rate 2.
- `Rank15PublicCandidateBundle.kt`: fixed WK15CAN2 619 labels and
  4,770 observations, hash-checked, then legacy search construction; cannot load
  the experimental 3,261/3,282-label gallery as-is.
- `Rank15PolicySearch.kt`: existing signed policy knobs coarseBits/coarseTopK/
  coarseCap. The gallery currently filters rate-zero (rate-1) references.
  `Rank15EnginePolicy.kt` permits maxLabels 897..11,172, bits 8..256,
  topK 4..1,024, cap at most 2,048. A signed limit is not an actual larger
  compatible bundle; candidate-only policy remains.
- `Rank15LocalJoin.kt`: local confirmed templates rerank the existing shortlist;
  they do not recover labels discarded at coarse stage.
- `Rank15AdvisoryEngine.kt`: product qualification remains false; production
  alignment null. This test does not promote the engine nor change any policy.

Next gate: compare existing signed H32/K96/C192 and H32/K192/C384 on the same
query split, with exact fine-DTW quality, mode/source-disjoint heldout data,
overflow and boundary ties, runtime p95 and Android memory on a compatible
candidate-only bank. Do not select a default from this host evidence alone.
