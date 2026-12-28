# 익명 세션 화자 구분 예비 실험

Public Zeroth-Korean clean read-speech, original creators Lucas Jo and Wonkyum Lee.
CC BY 4.0: https://openslr.org/40/ ; https://creativecommons.org/licenses/by/4.0/
Test parquet: https://huggingface.co/datasets/kresnik/zeroth_korean/tree/1fe937899f828af822293d05e086200946088bdf/data
Source SHA256: 2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502.
Download only permitted public corpus. No raw media is committed. The corpus ID is only an in-memory
reference to ground-truth grouping; per-person IDs, features, utterance metadata and cluster memberships
are not written out. No attempt to identify a person or link the same person between sessions.

Experiment uses 120 distinct utterances in two disjoint mock sessions of 5 participants.
Each session has 12 different utterances per participant, interleaved deterministically; no training.
The actual number of participants is **known** to the algorithm (K=5). This is an optimistic diagnostic,
not online diarization or overlap separation. Fixed low-dimensional features: MFCC c1..12 (25ms Hann,
10ms hop, 26 mel filters, 16k PCM) mean/std; compare adding 0.1/0.5/0.9 quantiles. Within-session statistics
standardize features before average-linkage Euclidean agglomerative clustering. No cross-session reuse.
Three conditions use identical underlying utterance sets in separate evaluations: normal,
every second utterance FFmpeg atempo=1.5, and all transformed to atempo=1.5. They are not 360
independent utterances. No natural rapid speech or true whisper proof, no overlap or noise results.

Reporting: permutation-matched grouping accuracy, pairwise false merges (different-reference pairs
assigned to same anonymous cluster) and false splits (same-reference pairs assigned to different clusters).
Feature timing includes both feature calculations; cluster time per 60-utterance session is host-only.
FFmpeg process launch/decode overhead reported separately. These are not latency readings from Fold5.

Results: added quantiles 120/120 permutation-matched in all three conditions, zero false merge/split;
mean/std alone 92/120 (normal), 106/120 (mixed), 106/120 (fast).
This does not validate unknown K, session-boundary detection, speech overlap, voice identity, on-device
real-time processing or generalization to other microphones and speech corpora. Independent conversations,
speaker-count inference, noise and actual whispers are required next.

Reproduce (Python NumPy/SciPy/PyArrow, ffmpeg):
```
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python evaluate.py --parquet /path/to/test.parquet --output report.json
```
