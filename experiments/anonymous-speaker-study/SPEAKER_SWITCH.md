# Anonymous A/B/A sequential insertion controls (research)

Source: exact public CC BY4 Korean Zeroth data, same revision/hash as earlier tests; public CC0 bus
preview for additive +10dB control. Two distinct mock sessions, 30 anchors and 30 query utterances each.
No raw audio, participant identifiers, membership rows or embeddings stored. This is **not** real person
identification, word-level alignment, or an ASR accuracy test.

Constructed 60 turns per condition by copying a central 4s continuous A utterance and splitting at
2s, inserting a central 0.4/0.8/1.2s portion from a different anonymous B sample in the same session.
A and B samples are existing public utterances; no generated waveforms. All source intervals
have known edit origin (not annotated syllable or word boundaries). A/B/A is sequential, not concurrent
overlap. Same 60 source turns across all options, not independent speech data. Conditions:
clean A/B/A, additive +10dB bus A/B/A, and clean A-only control.

Unknown K from full clean anchors via fixed earlier silhouette (estimated 5 and 5).
Short-window reference features from three deterministic crops per clean anchor (can overlap),
labeled with the estimated session-local group. Query independent from anchor recordings.
0.8 and 1.2s symmetric sliding windows at .2s hops, using 12 MFCC mean/std/quantiles with a fixed
minimum active frame requirement. Initial target group is inferred from first clean 2s, even in
bus-corrupted condition; this is **not** noisy target acquisition. Reference mapping only for scoring.
If initial target not identified, abstain everywhere; no oracle group in decision. Compare
(a) forced keep all, (b) one whole-turn label, (c) per-window anonymous matching, and
(d) 2-consecutive same-label hysteresis (no backfill). Count .2s source intervals, including silence.
Explicit other-label rejection and abstention are separate. Handoff latency includes .4/.6s
half-window lookahead, so a short insertion may have ended before detection. Not real-time live tested.

Key results (all /60 turns, 37/60 correct initial grouping):
| Condition | method | target kept cells /1200 | intruder kept | intruder excluded |
|---|---|---:|---:|---:|
| clean 0.4s B, .8s window | forced keep | 1200 | 120/120 | 0/120 |
| same | whole turn | 680 | 68/120 | 52/120 |
| same | per-window | 252 | 1/120 | 119/120 (115 abstentions,4 other) |
| same | hysteresis | 172 | 0/120 | 120/120 (118 abstentions,2 other) |
| clean 1.2s B,1.2s window | whole turn | 620 | 186/360 |174/360 |
| same | per-window |314 |0/360 |360/360 (308 abstentions,52 other) |
| same | hysteresis |248 |0/360 |360/360 (327 abstentions,33 other) |
| bus +10dB,1.2s B,.8s window | per-window |158 |2/360 |358/360 |
| clean A-only,1.2s window | whole turn |740 | — | — |
| same | per-window |376 | — | — |

Per-window clean 1.2s B, 1.2s window detected explicit handoff in 20/60 turns, conditional median
1.1s; two consecutive windows detected 17/60, median1.3s. On 0.4s B, .8s window only2/60 explicit
handoffs and median0.5s, after insertion duration. Median host feature+prediction0.831ms.
Short-window exclusion is mainly abstention, including large target rejection. Thus it is not
an accuracy improvement: replacing the existing safe text path would delete much real speech.
Short-context matching performance and uncertainty mechanism require a distinct development dataset
and independent holdout before revisiting this fixed threshold. No post-hoc tuning here.
