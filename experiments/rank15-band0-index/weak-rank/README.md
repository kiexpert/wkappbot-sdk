# Weak-rank tolerance: post-hoc research, HOLD

Reviewer observation (#1693): real human frames and synthetic frames often share the five band identities but not their order. The original sketch sorts by descending energy, then numerical band ID on exact ties. Rank15 does not carry the original energy margins, so a stored token alone cannot say whether a particular swap was within 1 dB.

## Actual margin audit

`energy_margin.py` replays the exact 25 CC0 source recordings (24 spelling labels) at three dependent rates and verifies all 75 PCM and rank-code sequences. At 1x, 492/1044 frames (47.13%) have at least one adjacent weak-rank gap <=1 dB; the strongest/second gap is <=1 dB in only 13/1044 (1.25%). The overall leading gap median is 21.0 dB, versus 4.07/2.99/2.84 dB for the weak rank gaps. This is a physical diagnostic, not a recognition rate.

## Fixed exhaustive scoring comparison

`design.json` froze two new costs before measuring. The strongest band mismatch costs 4; the four weak bands are compared as a set (4 minus intersection size). The adjacent arm additionally penalizes shared weak bands moved by more than one slot. The existing full8 and B2 costs, same 24-point symmetric DTW, all labels, no shortlist, and same pinned pools are controls. Separate exact ordered and tie-boundary counts; all eight baseline aggregate/rank checks reproduce the prior diagnostic. Normal and `-O` results match for every non-timing field across 16 arms (`metrics.json` excludes timings).

| Official bank, 75 actual variants (63 covered) | Full8 | B2 | Weak set | Weak adjacent |
| --- | ---: | ---: | ---: | ---: |
| Ordered top1 / top5 | 0/0 | 0/0 | 0/0 | 0/0 |
| Median correct rank, covered | 536 | 1011 | 1115 | 465 |
| Fast synthetic control (20), top1/top5 | 12/17 | 17/19 | 3/8 | 13/17 |
| Synthetic whisper control (20), top1/top5 | 0/1 | 1/1 | 0/0 | 0/1 |

APK bank: all ordered top1 0/75; B2 ordered top5 1/75, weak-adjacent ordered top5 0/75 (tie-inclusive top5 1/75). No lexical win. These rate variants are not independent human examples or verified labels, and the reused panel cannot establish generalization. The real human reference bank is still the priority; do not turn a modest rank shift into a hit or change the production default. All sources and codes retain candidate-only status; no DB insertion, no audio publication, no verified hits.

## Reproduction

From the parent experiment checkout, with the exact pinned pool and APK bank restored independently (not distributed here):

```
python weak-rank/weak_band_review.py --pool /path/main_pool.sqlite --source-root .
python -O weak-rank/weak_band_review.py --pool /path/main_pool.sqlite --source-root .
python weak-rank/energy_margin.py --human-root human-ko --rank-core ../rank15-expansion/rank15_core.py --output weak-rank/energy-margin.json
```

Use only the exact source files recorded by `human-ko/sources.json` in the energy audit; no new acquisition is implied or performed. Source waveform hashes and code-replay equality must pass before computing margins. No production integration, no default change, no use of synthetic as human.
