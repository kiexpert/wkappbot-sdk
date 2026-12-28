# Successive residual direction discovery — review-only

## Verified direction evidence, not source-separation or speaker identity proof

Reuses the six public labeled Zeroth-Korean speakers, immutable corpus and exact model metadata in KNOWLEDGE.md and fetch_public.py. New heldout *conditions* (not four newly sourced voices) mix rows30,300,250,180, four distinct labeled source IDs105,112,137,147. Their speech samples include two sources from the original four-speaker experiment, so this is a heldout geometry/gain/timing combination, not fully speaker-disjoint evaluation. Fixed synthetic stereo delays and supplied direction labels only for scoring; no reference/gains/number of speakers supplied to candidate at inference. All 16s clips, gains, offsets, directions and music presence in residual_results.json. Prior repeat-removal and blind phase detector unchanged; identical original residual input for comparison.

Candidate detects additional directions only after suppressing coherent high-specificity bins of previously accepted peaks in original support order (not guaranteed loudness order). Within 1200–5000Hz, use cosine phase fit >=.94 and margin >=.035 against candidate directions >=2 samples away, and nearest phase grid within one sample. Downweight those bins to 4% jointly for both channels, preserving original phase. Do not subtract a projected microphone waveform independently; its anti-phase residual can fabricate directions. Subsequent residual search retains fixed original eligible-window denominator, requires >=5% support, residual magnitude >=12% of the original per eligible window, local sharp histogram maximum and >=1.5% original high-frequency cross-channel geometric-mean magnitude support. Never grow beyond four directions; must stay >=2 samples apart. Candidate uses no target references. Final separation always reruns original phase-mask/beam on the *unsuppressed* repeat residual with augmented direction set; no destructive edits, no actual successive source waveform reconstruction. Direction truth tests exact sample lags; output-to-reference SI-SDR assignment for scoring alone.

| Heldout condition | Exact baseline→candidate | Added false | Newly assigned −12dB SI-SDR |
|---|---:|---:|---:|
| Four new no music | 3→3 | 0 | missing |
| Four new repeat music | 3→4 | 0 | −3.128dB |
| Four reversed source loudness / repeat music | 3→4 | 0 | −3.016dB |
| Four close directions, no music | 3→4 | 0 | −3.862dB |
| Two −9dB with music | 2→2 | 0 | n/a |
| Two −9dB without music | 2→2 | 0 | n/a |
| One clean | 1→1 | 0 | n/a |

Four-source exact-direction recall 12/16→15/16; all seven 17/21→20/21, no exact false directions in this small constructed sample. 2/1-source controls unchanged, including waveform SI-SDR, activity proxy. Recovered signal remains interference-dominated (negative SI-SDR); worst existing-stream loss −0.664dB. Best existing gains +0.816dB, not universal. Avoid mistaking direction count gain for a proven speaker track, or deriving identities. A local-maximum guard is necessary because a broad interpolation direction can be spuriously supported by closely spaced overlapping sources. Conservative abstention remains required even with this guard.

## Validation boundary

Pinned multilingual Tiny ASR was run on all three cases where an additional direction was accepted (selection is direction-based, not ASR-based). Raw baseline is the same left-channel mixture decoded once and scored per source; both spatial methods decode assigned outputs using the same published model and settings; a missing output counts full deletions. This is not a full four-condition ASR benchmark.

| Direction-added case | Baseline→candidate CER errors | Baseline→candidate MER errors | Raw MER | Weak MER before→after / clean weak |
|---|---:|---:|---:|---:|
| Four with music | 148→150 /163 | 148→150 /163 | 165/163 | 58→58 /58; clean 12/58 |
| Reverse with music | 146→132 /163 | 146→132 /163 | 163/163 | 26→25 /26; clean 5/26 |
| Close/no music | 122→126 /163 | 121→124 /163 | 154/163 | 58→58 /58; clean 13/58 |
| All three | 416→408 /489 | 415→406 /489 | 482/489 | 142→141 /142 |

Weak RMS activity proxy F1 from missing=0 to .746/.568/.844, yet weak actual MER only one-character aggregate difference and negative SI-SDR. Existing streams MER 273→265/347 aggregate, but two of three full cases worsen. Weak clean stems retain substantial intelligibility; direction candidates alone do not recover it. Therefore **direction evidence only; HOLD for ASR or product activation**. No automatic source or speaker creation, no additional decoder jobs based only on a peak. No actual moving phone, reverberation, simultaneous multichannel capture or microphone routing, live latency, no device/permission/remote changes. This is retrospective complete-clip review. For product acceptance require reliable weak speech and no regression of existing streams across speaker-disjoint and moving/reverb holdout, independent speech evidence (music-only may hallucinate), actual route and thermal tests. Keep original prior two-speaker strategy and source unknown labels; never treat missing source as silence.

Run: same setup and exact public input pins as KNOWLEDGE.md; PYTHONPATH=cache/pkg OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=2 taskset -c 0,1 python residual_peak.py --run; python residual_asr.py --run with same env/affinity; python -W error::ResourceWarning -m unittest test_residual test_benchmark. 13/13 regression tests pass.
