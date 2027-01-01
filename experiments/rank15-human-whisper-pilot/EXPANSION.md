# Complete Hey Lemon human-whisper candidate expansion

Same CC BY 4.0 public consenting-speaker dataset and exact source revision as the original pilot: https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr (revision `1aa347ee84acd5f8c83e8d0e23532c2e170062b6`). Attribution: Hey Lemon / Streaming Dictation ASR. The updated script pins SHA-256 for all 16 original clips; all 16 recording-level transcript decisions are reviewed, but no word-level time alignment is present. No transcript, raw waveform or speaker fingerprint is exported.

The complete 16 clips total 666.027 seconds (one consenting human speaker; not 16 independent speakers). The original four clips generated 2,809 candidates; the other twelve add 4,481 in the same isolated SQLite table.

| Speed | Lattice active events | Baseline active events | Total candidate windows | Newly added |
|---|---:|---:|---:|---:|
| 1x | 1343 | 2809 | 2692 | 1665 |
| 1.5x | 1046 | 2051 | 1959 | 1188 |
| 2x | 831 | 1629 | 1537 | 938 |
| 3x | 606 | 1185 | 1102 | 690 |
| Total | 3826 | 7674 | 7290 | 4481 |

128/128 runs complete with terminal event and zero capacity overflow. Same public acoustic CLI 0.3.2 and Rank15 representation as the pilot. Candidate rows are all unknown, noise unmeasured, no lexical hits. Literal word/syllable accuracy is **not measured**; the CLI produces acoustic events, not words. Rates are dependent transformations.

The official 114,575-row original pool remains identical. The prior 117,384-row isolated candidate pool is preserved exactly (SQL row and metadata comparison). New isolated copy 121,865 rows, with 7,290 human-whisper candidate windows / 122,774 code positions total; expansion 4,481 rows / 74,637 codes. Repeat insertion adds zero. The export `candidate-token-expansion.jsonl.gz` contains only the 4,481 new rows in the same schema, not a separate production database. SHA256 `0f3cd729856e62d9d167797d716c88f4ecfd2d4d084228b5a23170a6df496b80`.

Use the README procedure for all pinned clips; `--ingest` can resume the earlier correct pilot candidate copy. No changes to official originals, recognition policy, or lexical bank. Existing selftest (normal/-S/-O) remains applicable. The expansion is not independent speaker evaluation.
