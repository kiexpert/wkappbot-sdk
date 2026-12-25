# Unknown K, held-out within-session query and uncertainty stress

Same pinned CC BY4 Zeroth-Korean test parquet and separately licensed public CC0 bus preview
(MariaDelCastillo, https://freesound.org/people/MariaDelCastillo/sounds/442544/).
Only first 60 seconds of the previously verified prefix are used; partial preview is not full recording,
contains ordinary background conversation, not a pure noise source. No raw audio in repo.
All evaluations are mock sessions constructed from different individual utterances. No live capture or
identity matching; model and labels exist only in memory of each simulated session.

Two disjoint 5-participant groups each contain 30 distinct unlabeled anchor utterances and 30 distinct
held-out query utterances (6 per participant in each set). Actual K is not given to the clustering routine.
Use fixed silhouette criterion across k=2..8, require >=0.2, and agglomerative average-linkage.
This search does not support a lone speaker or >8 speakers; not a general speaker-count detector.
Fixed uncertainty rules: at least three anchor items per cluster; the query must be within 1.25 times
the max leave-one-out anchor centroid radius, and distance to nearest centroid <=75% of second nearest.
No labels are used to form clusters or tune the rules. Ground-truth matching of estimated cluster
labels is established using the anchors, not query labels. A new utterance is returned as unknown
when rule rejects it; no real identity is assigned. All six conditions use the same query originals.
Equal-power overlap is generated from two different anonymous speakers in same mock session, evaluating
any accepted single cluster on that mixture as an unsafe assignment (no "dominant speaker" credit).
Bus interference uses 10dB and 0dB SNR by whole-signal RMS, not subjective speech intelligibility.

Results: estimated K=5 in both sessions; clean, mixed and fast each accept 58/60, all 58 correct,
2 abstentions, zero false split/merge among accepted queries. Bus +10 dB accepts 3 (1 correct/2 incorrect),
0dB accepts none. Equal-power pair overlap abstains 51/60, still makes 9 incorrect single-label acceptances.
Do not treat this as overlap detection or deploy it automatically. Coverage collapse under noise and
remaining wrong accepts are negative results and explicit blockers to product use.
No raw audio or participant identifier is stored in report; no cross-session embeddings.

Reproduce:
```sh
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python unknown_count.py --parquet /path/to/pinned/test.parquet --noise /path/to/pinned/public-bus-preview.mp3 --output unknown-count-report.json
```
