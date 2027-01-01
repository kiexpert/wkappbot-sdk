# Evidence-adaptive echo-shadow lifetime: hard controlled stress

**Research-only.** This answers whether direct and echo-related provisional hypotheses should have different lifetimes. It does not infer real speech words, source identities, or an actual room geometry. It does not touch the live WkHush runner, its existing confirmation votes, its database, or its output. The matching model is a separate causal downstream shadow experiment, not the production echo matcher.

## Setup and frozen policies

Generated 112 clips (14 deterministic fresh seeds × eight conditions), 613.144 s total, with nonperiodic airflow passed through changing approximate vowel-formant filters. Seven independently seeded direct acoustic pulses per clip, except the deliberate confusable repeated-direct condition. The fixture includes quiet masked speech-like noise (0 dB across the clip), overlapping direct/echo arrivals, inverted-polarity taps, sparse first late reflections, progressive delayed reflections and negative/no-echo controls. Known direct and delayed insertion times are retrospective labels, not annotations of natural syllables.

The actual live v0.3.2 C ABI (source hashes below) was fed exact 160-sample hops. It emitted 8,139 provisional candidates (2,185 strict-shape flags), peak 74 active, zero cap evictions. This uses the new live track state, not the Python approximation. The second diagnostic deliberately substitutes known insertion times +20 ms for candidate times; it isolates lifetime/matching behavior and is **not a detector score**. The same PCM / proposals were replayed for all policies.

A waveform template match uses a 40ms current window ending at proposal+45ms (therefore 45ms additional decision latency), matching a past template within +/-35ms alignment. Its amplitude/polarity-tolerant correlation threshold is 0.70, fitted gain range [0.045, 0.90], eligible delays 55–2,000ms. No future audio beyond the decision timestamp; thresholds are frozen, not optimized on these cases. Unknown/noisy proposals remain hypotheses. Correlation is not proof of human/syllable identity.

- Fixed220 / fixed500 / fixed2000: fixed parent life (220/500/2,000ms) with identical matcher.
- Adaptive: first life320ms; only a measured echo match extends to at least evidence time +280ms; hard cap2,000ms.
- Each proposed event exists independently of this simulated downstream echo classification; no actual direct audio/candidate is erased. If no matching active parent, a new provisional shadow is started.
- Stale: integrated time of a verified direct parent's active shadow after its last known inserted echo (+70ms tolerance) plus 150ms; for no-echo, birth+150ms. Premature: deficit up to that last insertion (+70ms). These labels are used for **scoring only**.
- Events within 45ms of each other are marked ambiguous; extra proposals in the 90ms matching window are also not counted as separate known positives/negatives. One-to-one match of unambiguous annotations uses 0–90ms candidate lag. No claim about natural segmentation.

## Results: live candidate timing

Actual unambiguous direct proposal coverage 544/549 (99.09%); echo proposal coverage 1,095/1,135 (96.48%). These are constructed acoustic-event insertions, NOT natural speech recognition. Also 1,659 unassigned proposals, whose labels are unknown, plus ambiguous events.

| Shadow TTL | Echo-tagged / 1,095 | Correct *known* parent / tagged | Known direct incorrectly tagged / 544 | Integrated occupancy (track-s) | Stale (track-s) | Premature (track-s) | Peak |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed220 |585|129|3|1,240.191|6.860|205.673|11|
| Fixed500 |831|281|3|2,302.537|38.556|102.124|16|
| Fixed2000 |970|320|14|8,206.603|682.547|0|48|
| Adaptive |803|268|3|1,743.666|23.624|129.304|13|

No shadow cap evictions in any arm. Compared to fixed500, adaptive reduces occupancy 24.3% and stale time 38.7%, with 28 fewer echo tags and the same three known false direct tags. Compared to fixed2s, adaptive reduces occupancy 78.8%, stale time 96.5%, and false direct tags 14→3; it also loses 167 echo tags and expires before many late reflections. Fixed220 is substantially cheaper but loses many more echo tags.

**The parent association is weak.** Only 268/803 adaptive echo tags are attributed to the known direct parent in live mode (others may be ambiguous/duplicate hypotheses or wrong). Arbitrary echo cancellation from these tags is not justified. Known direct candidates mistaken for echoes would cause actual false suppression if a tag were naively used for cancellation. Off-target proposals tagged under adaptive275 and fixed500274; these are not proven echo false positives.

### Condition-specific failures

| Condition | Detectable known echoes | Fixed220 | Fixed500 | Fixed2000 | Adaptive |
|---|---:|---:|---:|---:|---:|
| Short |293|199|292|292|292|
| Staircase |226|168|184|220|217|
| Sparse late |145|0|69|133|0|
| Dense overlap |75|17|30|44|34|
| Reversed polarity |170|132|142|166|155|
| Quiet masked |69|19|19|19|19|
| Repeated direct |117|50|95|96|86|

The adaptive policy's 320ms initial lifetime **misses every isolated late echo**, where the first reflection appears ~460ms after the direct event. It works better when a chain of supported reflections arrives before expiry (staircase 217/226 vs fixed500 184). In 0dB masked clips, all but fixed220 have the same low number of accepted echo tags (19/69); lifetime cannot overcome insufficient acoustic evidence. Repeated-direct control: long fixedTTL 13 known direct mistakes vs adaptive2 (this condition only). Matching gains are conditional; a waveform-identical attenuated direct event is fundamentally confusable without other information.

## Known-T0 diagnostic

With controlled insertion+20ms candidate times, all 549 direct and 1,135 echo labels are available. Echo-tagged/correct-known-parent: fixed220 544/299, fixed500 831/653, fixed2000 963/762, adaptive 798/612. Adaptive correctly identifies 612/798 known parents (vs live mode268/803), showing a large role for candidate alignment/duplicate hypotheses. Adaptive occupancy 664.462 track-seconds vs fixed500795.500 and fixed20002830.000; known direct false tags 0 vs 0 and13. These are controlled diagnostic inputs, not live detection scores.

## Recommendation

Do not inject this shadow matcher into confirmed speech voting or perform waveform cancellation yet. Keep direct t0 candidate lifetime separate. Evidence-driven active echo age is promising, but preserve a bounded dormant reference for sparse late returns (do not reserve an active direct track for long tails), then validate matched parent identity, direct-vs-echo disambiguation and real room/whisper performance. The extra 45ms matching delay may be unsuitable for the direct renderer; this shadow work should stay asynchronous. This research does not change the current v0.3.2 fixed lifetime or the 1,024-slot cap.

## Reproduce

From the v0.3.2 branch root, compile actual C ABI with no modifications (GCC C++20):
```sh
g++ -O3 -std=c++20 -pthread -fPIC -shared -ffp-contract=off -Iexperiments/wk-shorthand-cpp experiments/wk-shorthand-cpp/wk_shorthand_capi.cpp experiments/wk-shorthand-cpp/wk_shorthand_pipe.cpp -o /tmp/libwk_live.so
OPENBLAS_NUM_THREADS=1 python echo_ttl_stress.py --lib /tmp/libwk_live.so --out full-results.json --seeds 14
OPENBLAS_NUM_THREADS=1 python verify_echo_ttl.py --lib /tmp/libwk_live.so --results full-results.json
```
Requires NumPy/SciPy only for research, not the production CLI or general CI. A replay of one seed per condition, both candidate modes, all four arms yielded **64 exact arm rows**, plus **32 exact actual C ABI causal prefix tests** and **32 exact waveform-match prefix tests**. No raw audio or binaries required in the published aggregate. Source pins from the locally built v0.3.2 source: lattice_runner.hpp SHA256 5262b1a5e46b979f2355adbd5f48e4cec3b3fbd3a520878e1f653f8d9e84b498; resonance_candidates.hpp SHA256 31e1249a86cbd27544045c1ca599a2e1c03e73c3d3e31ae0f903929782e6c1f7. Full-results SHA and actual binary SHA are in echo-ttl-summary.json.
