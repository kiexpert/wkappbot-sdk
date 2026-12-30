# PR #1690 B2 bounded tie expansion — independent review experiment

Exact head 11c99f9516561b0793f6b51db3b98259f4d09786.
The unchanged `band0_index.py` is Git blob ed3e4b6ba656785af1ed50deb2a5e8cdaa9154ba; unchanged bench selector blob 60fbe3cac47721fbbddb8447183c46a847791283. Copy this review module beside them. No changes to production Kotlin/C++, signed policy, source DB, original B2 default, or schema.

`ExpandedReview` changes only the explicit candidate shortlist cap to 96/192 (review only), retaining every member of the existing coarse rank-24 boundary. If that whole tie group exceeds the chosen cap, return explicit SHORTLIST_OVERFLOW and no candidates; never truncate by label. The inherited fine DTW and final top-K tie preservation remain unchanged. Invalid top_k gets ValueError, rather than accidentally using negative indexes. The existing default search is untouched.

Run `python overflow_review.py --test` and `python -O overflow_review.py --test` (3/3 each). 65 equal-distance labels retained at cap96, 97-way tie returns overflow, ordinary results identical, invalid top_k rejected. Noarg prints usage.

## Actual public reference pool benchmark (synthetic, not human)

Run `python overflow_review.py --pool /path/to/main_pool.sqlite --out results.json --queries 300`.
Original release raw SHA f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc; immutable read-only, 114,575 rows. Original deterministic benchmark SQL selector: 3,256 normal-speech gallery labels. Select 300 each of whisper speed1 and normal wpm200 query labels using original sample selector. Full denominator = 300 per condition, including overflow, invalid and misses. Exact unchanged function compared on same samples.

| Query | Arm | Top1 / 300 | Top1 tie-inclusive / 300 | Top5 / 300 | Overflow | p95 ms |
|---|---|---:|---:|---:|---:|---:|
| whisper→voiced | old full8 |12|13|31|10|4.89|
| whisper→voiced | old B2/40 |52|58|119|45|10.95|
| whisper→voiced | B2/96 |62|69|140|0|10.92|
| whisper→voiced | B2/192 |62|69|140|0|12.02|
| voiced→voiced | old full8 |157|181|254|0|4.97|
| voiced→voiced | old B2/40 |198|226|286|5|12.26|
| voiced→voiced | B2/96 |201|230|291|0|14.55|
| voiced→voiced | B2/192 |201|230|291|0|11.10|

550/550 original B2 nonoverflow outputs exactly equal after both cap expansions. 96 and 192 have identical aggregate metrics on this sample; 96 is the lower resource provisional candidate. Timings are single host run, not phone measurements; noisy cap96 voiced max90.24ms merits repeated profiling before deployment. No arbitrary shortlist pruning or answer promotion. Do not infer generalization, real-human whisper accuracy, or production readiness. Original Kotlin hard cap40 and metadata bound40 remain in force; any future signed review-only cap extension requires qualification and actual held-out human evidence.
