# Cross-engine review priority (research only)

Predeclared fixed rule before actual rerun: both empty => unresolved, only one empty => priority, otherwise normalized word edit disagreement >=0.35 or short/long output length ratio <0.67 or any repeated word 5-gram excess => priority. All other outputs routine review. No automatic acceptance, noise deletion, routing or language inference. Runtime rule has no access to references, but post-hoc evaluation on same previously used corpus is exploratory. Distinguish raw model confidence from calibrated probability. Shared input means model errors are not independent.

Two pinned existing publicly licensed English corpora, 24 files, source-specific grouping and exact original source / model / baseline digest comparisons. Report aggregate only; no transcription strings, audio, persistent voice identity or person-specific data. Model and code paths verified. No phone/product change.

## 실제 24개 결과 (2026-12-25)

Same pinned base.en CPU int8 and Vosk small-en-us-0.15 offline, exactly the approved hey-lemon CC BY4.0 and Daniel MIT fixtures used in #1253 and #1257. Both models actually decoded all 24 clips again; first five completed rows persisted and remaining nineteen restored from exact checkpoint. Prior raw counts match base 24/24 and Vosk 20/24: four Vosk clips changed slightly (hey ordinals7:137→140 and8:163→166; Daniel ordinal2:15→16 and3:27→26). Do not claim deterministic identical output or compare performance from only one run. Runtime model outputs aligned in memory; no transcript, word tokens, source audio, user data or voice identity is stored.

| cohort | priority | routine | unresolved |
|---|---:|---:|---:|
| hey whisper 8 | 8 | 0 | 0 |
| hey normal genuine repeat 1 | 1 | 0 | 0 |
| hey nonspeech 10 | 9 | 0 | 1 |
| Daniel whisper 3 | 1 | 2 | 0 |
| Daniel normal 2 | 0 | 2 | 0 |
| total 24 | 19 | 4 | 1 |

Hey whispered prior/base263/931 errors, rerun Vosk614/931. All 9 nonspeech clips with at least one engine emitting text are priority; both-empty clip unresolved. For Daniel whisper priority clip base61/Vosk26 errors over142 words, routine two base11/Vosk60 errors over276 words. Genuine repeat normal control also flagged, so priority is not a false-repeat label; routine still contains errors. Total review rate 79.17% is high, and no accuracy improvement is claimed because **nothing is auto-selected or deleted**. Reference-free disagreement is distinct from correct words. Need independent source/group data and improved selective-review efficiency. No Korean/Fold5 claim. Actual report SHA256 7a8fb46923893cccc567ec55693f6850aed09a5aa3e075f5d308ddeeb5597711; re-run code SHA5c4bec3955a1f0972e410b18e3ce8a31d3057bd874f8e1fe7d35cdb12597866e. Checkpoint is validated local state, not a signed proof.

Asset-free test: python test_evaluate.py. Actual run: python evaluate.py --root AUTHORIZED_FIXTURE_DIR --inventory ../repeat-validation-fixtures.json --base-model PINNED_BASE_MODEL --vosk-archive PINNED_VOSK_ZIP --base-report ../vad-review/report.json --vosk-report ../vosk-baseline/report.json --checkpoint PRIVATE_CHECKPOINT --output report.json.
