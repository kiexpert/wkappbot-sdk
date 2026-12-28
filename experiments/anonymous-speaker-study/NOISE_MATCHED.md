# Noise-matched anonymous grouping (research, no identity)

Same exact licensed Zeroth Korean CC BY4 source and public CC0 bus preview
as UNKNOWN_COUNT.md. Source preview contains ambience and conversation, not clean noise.
No raw media committed; all audio/feature data is transient. No live microphone,
persistent biometrics, absolute locations or cross-session matching.

The previous unknown-K method used clean-anchor spectral grouping and conservative distance/radius
abstention. It was poor under bus interference. Here use disjoint first 0–20 sec public bus ambience to
augment the unlabeled clean anchors with +10 and 0dB RMS signal-to-interference ratio; independent
query interference occupies 40–60 sec on the same preview. This is time-disjoint, not a new bus environment.
Reference group assignments come from unknown-K clean clustering, not reference labels.
For each candidate noise domain, mean/std feature scaling and centroid/leave-one-out radius are calculated
using anchor features only. The same fixed radius and nearest/second margin rules are retained.
There is no SNR oracle at inference: valid domain labels must all agree; conflicting votes abstain.
No threshold tuning on queries. Two sessions, each 30 anchor and 30 different query utterances,
same sixty held-out queries across conditions. Clean control and equal-power two-speaker overlay also tested.
The optional previous MIT ONNX overlap gate rejects a single-label assignment whenever a 250ms
two-active run is detected (unchanged rule and pinned model).

Actual additive +10dB bus results: baseline 3/60 accepted (1 correct,2 wrong), noise-matched 30/60 accepted
(30 correct,0 wrong), 30 abstained. Clean 58/60 accepted and correct in both algorithms.
0dB baseline 0/60 accepted, new 1/60 accepted incorrectly; this is a negative result.
Equal-power overlap unsafe acceptance remains 9/60 before separate neural gate.
These are small, same-corpus mock-session results only. The new reference spectra are not persistent
speaker fingerprints. The bus source has ambient speech and the result does not demonstrate diarization
for a real mixed conversation. False merge/split denominator includes accepted query pairs only.

Reproduce:
```sh
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python noise_matched.py --parquet /path/to/pinned/test.parquet --noise /path/to/pinned/bus.mp3 --output noise-matched-report.json
# optional --model /path/to/pinned/mit-onnx --output noise-matched-gated-report.json
```

The gated re-run exactly reproduced all non-gated baseline/augmented count fields.
With the unchanged overlap gate, equal-power unsafe acceptance 9→0/60; clean 58/60
and bus +10dB 30/60 accepted correctly remain unchanged. The one wrong 0dB acceptance
also remains: combined model is not suitable for automatic use under severe interference.
Gate host median of session medians about 101 ms clean, 93 ms +10dB, 108 ms 0dB, 85 ms overlay
in this loaded host run; not device/streaming latency.
