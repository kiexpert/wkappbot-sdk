# Rank15 candidate-only JVM review
A standalone, unconnected research implementation of bounded approximate
retrieval on the unchanged original RetrySoundCode rank15 values.
No production source changes, no PCM, no token extraction, no authoritative
segmentation, no text recognition, no automatic acceptance, no confidence claim.
Do not activate on unsegmented waveforms or noise-only input.

Fixed two-stage search: 8 positional code samples and Hamming label shortlist
(top24 labels including tied cutoff, abstain if >40) then 24 positional code
samples with +/-4-band weighted Hamming DTW; show rank5 including ties.
Each canonical label can have at most ten synthetic observations. The
constructor defensively samples input and rejects invalid codes or excess rows.
Candidate-only outputs are unverified; inability to distinguish OOV from known
speech is a documented limitation.

Native-attested same-source synthetic 264-label, five-rate bank study:
2,112 whole-speed-held-out queries, unique Top1 1,318 -> 1,892, strict Top5
1,953 -> 2,091. Independent negative controls show the ranker still returns
candidate results for noise and unrelated OOV. This does not justify automatic
recognition. The isolated Kotlin test suite checks source contract only,
not real recognition or phone performance.

No dependency on application module, no APK integration. Run with the same
SDK Kotlin JVM2.0.20, Gradle8.9, Java17, JUnit4.13.2.
