# Repetition penalty on a different recorded corpus

Fixed local experiment f387c5a9, pinned CC BY4.0 hey-lemon data and exact HF LFS hashes, same base.en model as prior. This is a second corpus relative to the first focus clip; same speaker as older hey-lemon pilot. All eight previously unused longer whispered recordings from this dataset, one quiet normal recording whose script includes two repeated word-5-gram excess occurrences, ten existing nonspeech controls (reused, not new independent noise). No independently adjudicated transcripts. Only metadata, chosen existing speech and dataset controls accessed; no raw audio or transcripts in report. No inference on Korean, Fold5 or other speakers.

Compare repetition_penalty1.0 vs1.1, no amplitude correction, 38 actual CPU INT8 decodes.

| Condition | Reference words | S/D/I baseline | S/D/I candidate | WER baseline→candidate |
|---|---:|---|---|---|
| Whisper (8) |931|162/34/67|164/20/55|28.25→25.67%|
| Normal (1) |141|3/1/1|1/1/1|3.55→2.13%|
| Nonspeech (10)|0|0/0/103|0/0/62|not defined|

Whisper clips four improve, two unchanged, two worsen. No repeated word5grams detected in any of these eight whisper hypotheses; gain therefore cannot be attributed simply to eliminating those repeats. Substitutions increased slightly while deletions and insertions decreased. Normal reference repeat matches2/2 in both conditions; this metric is multiset excess occurrence intersection, not position or timing proof. No claim that the actual speaker's repetitions are always preserved. Nonspeech improvements are concentrated in one clip 45→1 insertion; another 52→54 and another 0→1; remaining unchanged, 62 inserted words persist. Clips producing any nonspeech text actually increased 8/10→9/10. No unconditional suppression or default is justified. In particular do not delete real repeated phrases. Further independent diverse speakers, legitimate repeats, and Korean data needed. Model/source pins in report; SHA fd978a5492a2ffc322f3aa869735dd657ff1c13ad80ae7d4d8bcbfbe58dbcdbd.
