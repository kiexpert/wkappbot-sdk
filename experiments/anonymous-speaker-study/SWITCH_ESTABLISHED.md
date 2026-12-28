# Duration-matched target acquisition and established-group conditional test

Exploratory re-analysis of the same 60 public Zeroth Korean query turns as SPEAKER_SWITCH.md;
not an independent holdout. Previous short-window method already used duration-matched anchor
crops. This run adds 1.6s matched reference/query windows and separates target acquisition from
short-window matching performance. Three fixed modes:
- Old full-utterance model on first clean 2s (inferred).
- Unique plurality of at least 2 accepted, fully-contained short windows in first clean 2s
  (inferred, no reference labels used).
- Established anonymous same-session target group provided through anchor mapping
  (oracle conditional diagnostic, not an independently detected initial group).

The same clean A-only, A/B/A sequential 0.4/0.8/1.2s B insertion controls are extended to equal-power
0.8s B overlay over A. Only existing source speech is mixed/edited. For simultaneous overlap, the
contaminated interval is withheld/reviewed as a unit; no attempt to claim B separated or A recognized.
All audio data remains available for further processing, not physically discarded. Metrics are source
interval decisions not word accuracy. No raw audio, identities, embeddings, or per-utterance results
are committed. Fixed short features/radius/margin unchanged; unknown K=5 in both sessions.
Ground truth only used for evaluation and established-group conditional diagnostic.

| Condition (1.6s window) | old inferred target cells kept | short-vote inferred kept | established conditional kept | established excluded B/contaminated |
|---|---:|---:|---:|---:|
| A only |553/1200|629/1200|733/1200| — |
| A/B/A 0.4s |485/1200|556/1200|638/1200|78/120|
| A/B/A 0.8s |455/1200|519/1200|594/1200|225/240|
| A/B/A 1.2s |455/1200|517/1200|596/1200|358/360|
| A + B overlay 0.8s |410/960|465/960|537/960|143/240|

Full inferred initial correct 37/60; short-vote 30/60 at .8s, 33/60 at 1.2s, 41/60 at 1.6s.
Established conditional assignment correct by construction, 60/60. Even then, clean retention 61.1%
in 1.6s windows; 0.4s short B flows into 35% of contaminated bins, overlap ~40% kept. Longer
windows improve target retention at cost of blurred boundaries. At 1.2s B in 1.6s window, observed
explicit handoffs 27/60, median 1.1s with lookahead, so not syllable-fast. No product deployment
or automatic deletion. Prior short gate should remain review-only.

Reproduce: python switch_established.py --parquet /path/to/pinned/test.parquet --output switch-established-report.json
