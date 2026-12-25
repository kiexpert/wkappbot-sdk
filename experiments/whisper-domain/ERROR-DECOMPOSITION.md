# Same-recording post-hoc error decomposition

Follow-up to independent-whisper-report.json, not a new holdout. Same 5 quiet speech recordings, all hashes exact prior source/model/ref, model faster-whisper1.2.1 / CTranslate2 4.9.5, CPU int8. No audio or transcript included. Program and comparison committed before second run (52605bc); this is not a preregistered independent validation because the original result was known.

All five files raw, bounded +6 dB and raw five-token no-repeat. Focus clip 3 also bounded +1,+2,+3 dB and raw repetition penalty=1.1. The latter was not tested across the other four files; no generalization/default claim. Applied dB varies because RMS/peak bounds and unity floor. Same 19 runs. Deterministic optimal edit tie rule match/substitution then deletion then insertion. Repeated word 5-grams are diagnostic, not verified hallucinations; tokenizer-word repeats differ from decoder token constraints.

| Condition | Reference | S | D | I | Total |
|---|---:|---:|---:|---:|---:|
| Whisper raw | 418 |15|0|57|72|
| Whisper +6 cap |418|15|1|5|21|
| Whisper raw five-token no-repeat |418|15|0|57|72|
| Normal (all three) |284|6|2|2|10|

Clip 3 raw: 142 reference, 196 recognized, 44 repeated word 5-grams, S7/D0/I54. +6 dB: 143 recognized, 0 repeated, S7/D1/I2. +1dB S6/D1/I3, +2dB S4/D1/I55, +3dB S5/D1/I54. Raw repetition penalty1.1 S7/D0/I2, 0 repeated word 5-grams. Raw no-repeat five-token unchanged. Thus the earlier net gain is predominantly insertion reduction, nonmonotonic in amplitude; no demonstrated improvement in aggregate substitutions. The decoder guard may be worth independent validation, with legitimate repeated speech and noise-only negative controls; do not remove repeated speech on the basis of this study. No runtime activation, no Korean/phone/independent speaker claim.

The initial measured result SHA256 is 57a985e5ee7438aade0ad21d854be82e59d78d7bd88e4fe5b07bd0eb4c2e1054. Independent review verified all rows and baseline parity; source/model/reference pins were appended as post-measurement provenance only (rows unchanged).
