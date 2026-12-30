# Closed-set identity of the two authorized WkHush originals (review only)

User-authorized SDK PR #1694 exact head a6ebfac48654d4eeec21ca0abeedac5808c4e5bb, release theme-song-wkhush-1024-v1. Both original MP3s independently acquired from that user repository by adjacent sectors and exact SHA verified (source SHA and decoded mono PCM SHA in result.json). No external track, raw audio, lyrics, melody, time series, reconstructive fingerprint or per-window feature vector exported. This experiment classifies only which of these two original recordings an interval comes from.

The runner pins design SHA 6142b7… and the result records that digest; the design and result arrived in the same commit, so Git history does not independently prove the order of local design and scoring. The design specifies: 11 enrollment 5s windows per source, first half; 11 disjoint held 5s windows per source in second half, 5s gap. All held windows tested at eight fixed conditions, 176 dependent observations. Real 22 original-window test denominator per condition, not 176 independent songs. Same recording may repeat music, no claim generalizes to a cover, live recording, different microphone or unfamiliar song. No audio-to-label truth other than source identity. Exact raw held/enrollment PCM overlap zero; no acceptance/rejection threshold optimized on held labels.

Baseline pooled 8-band relative-energy mean nearest enrollment window; candidate fixed pooled 24-band timbre mean/SD and rhythm peak-strength/flux statistics. Standardization strictly enrollment only, no test-time tuning, no melodic sequence fingerprint export. Research features are stand-alone pooled summaries, not proof of existing product instrument-tracker capability.

| Held perturbation | Baseline strict /22 | Pooled timbre/rhythm strict /22 |
|---|---:|---:|
| Raw | 12 | 19 |
| Gain −18 dB | 12 | 19 |
| 12k→16k resample | 14 | 20 |
| 15 dB SNR | 10 | 18 |
| 5 dB SNR | 8 | 15 |
| Tempo 1.5× | 14 | 18 |
| Tempo 2× | 14 | 16 |
| Tempo 3× | 14 | 17 |
| **All176** | **98 (55.68%)** | **142 (80.68%)** |

Balanced two-label chance level is 50%. The baseline is close to guessing, and 176 observations are dependent transforms of 22 original held windows, not independent trials.

No ties. Theme 45→61/88, trot53→81/88. The proposed diagnostic improves this constrained held set by44 queries/25 percentage points, but **not 100%**; no activation and no further selection on this consumed test panel. Actual tempo ratios 1.4889–1.5023, 1.9835–2.0071, 2.9491–3.0048. Actual SNR within ±0.00003dB of requested. Synthetic Gaussian noise only, not actual room acoustics. Source and decoded PCM hashes / sample counts, fixed interval counts, query hash receipt, aggregate transform metrics and class margins in JSON. Candidate host feature p95 5.325ms, two-label nearest lookup p95 .168ms, feature code computes both arms together, excludes decode/perturbation, not app/hardware latency.

Reproduce only with the exact authorized local originals: `python3 song_identity_review.py --theme /path/to/wkhush-1024-theme-song.mp3 --trot /path/to/wkhush-1024-trot-song.mp3`. NumPy, SciPy and ffmpeg for explicit run; noarg -S and -O -S help only. Wrong original pin rejected in ordinary and optimized Python before decoding. No model, audio file, reference vectors or new DB emitted. No production, acceptance or instrument/lyric/beat accuracy claim.
