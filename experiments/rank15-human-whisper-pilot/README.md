# Human whisper candidate pilot — 2027-01-01

Source: [Hey Lemon, Streaming Dictation ASR](https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr), public dataset under CC BY 4.0, revision `1aa347ee84acd5f8c83e8d0e23532c2e170062b6`. It describes consensually released human whispered English recordings. Attribution: Hey Lemon / Streaming Dictation ASR; transformations: FFmpeg atempo, WkHush onset windows, Rank15 sketches. No waveform, transcript, identity claim, or speaker fingerprint is included here.

Four source-described whisper recordings, 267.435 s total, one speaker, reviewed transcript at recording level (not syllable aligned):
- 040-slack-whisper.wav — ecc9fbfaf96599064308773375a38c653ce4a86f5891cfbad37a481c00d0dc68
- 042-slack-whisper.wav — 21c5c08682a3282651809e732624bbe2a87669432df7f2dbd446f47f28dcb030
- 070-notion-whisper.wav — eafd6ae579d0ed6e3547fdbc6813eaaf227a4a82b151f9329c08170687604114
- 071-notion-whisper.wav — 32534cdc36810da9f577be70e7da16863011e0b230f35a979796665884906442

The public WkHush 0.3.2 Linux x64 release archive SHA256 is `a695432e623708df78fd33da414682c18d390c1f7ff0f9b7b0db90a8030e582c`. This is an acoustic CLI, not the private current engine or a lexical recognizer.

32 complete executions: 4 clips x 4 rates x 2 configurations, with --phase0 --tempo-adapt --fast. Active syllable events (terminal status excluded):

| Rate | lattice5_echo_on | baseline_echo_off | Unique candidate windows |
|--|--:|--:|--:|
| 1 | 536 | 1077 | 1027 |
| 1.5 | 440 | 817 | 771 |
| 2 | 342 | 634 | 599 |
| 3 | 263 | 452 | 412 |
| Total | 1581 | 2980 | 2809 |

Every run ended; no cap overflow. Candidate windows are unioned by onset sample per clip/rate, bounded to next onset or 400 ms, with up to 20 ms preroll. They are NOT exact syllable boundaries. Each has source/rate/window provenance and no inferred lexical label. Natural noise remains unmeasured: every row uses `noise=unmeasured` and `noise:unmeasured`; neither clean nor noisy is asserted. The existing one-table schema and original release are preserved. Stable origin_row is `(clip_number * 10 + rate_index) * 1_000_000_000 + onset_sample` with fixed rates 1/1.5/2/3; it does not depend on the surviving row order.

The pinned official Rank15 pool raw SHA256 `f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc` was verified; on an isolated copy 114575 original rows remained identical, 2809 candidate rows/48137 code positions were inserted, repeat insertion added zero, SQLite integrity_check passed. The candidate label is "unknown"; verified lexical answers/hits = 0, no promotion into the recognition label bank. Four playback rates of one recording are not independent speakers. Do not interpret counts as WER, CER, accuracy, or a Korean whisper result.

## Reproduce
The four original pilot WAVs are documented above. The current expanded script pins all 16 source WAVs (see EXPANSION.md); place them under audio/ in a writable work directory, verify hashes above, and place the pinned official main_pool.sqlite there (do not modify it). Prepare 16 kHz mono PCM16 WAV rate variants under runs/ named e.g. 040-slack-whisper-1.5x.wav (use atempo=1.5, atempo=2, and atempo=1.5,atempo=2 for 3x). Run the verified public CLI against all 16 wave files and transformed variants, named runs/<clip>-<rate>x-<config>.ndjson:
```
wkhush --shorthand --jsonl --fingerprints --phase0 --tempo-adapt --config lattice5_echo_on --fast --wav input.wav
```
Repeat with baseline_echo_off. Invoke the ingest script from that work directory via its repo path with `--ingest --output main_pool-candidate-v2.sqlite`. A fresh output is required if the earlier review-only clean-tagged pilot has already been inserted; the tool will not silently modify that older copy. Running without arguments or `--self-test` runs the isolated, NumPy-optional synthetic candidate/SQLite self-test, not the human ingest. It uses the existing Rank15 expansion encoder and inserts into a copy, not the production database. See SCHEMA.md in rank15-pool for the original key and schema.

`candidate-token-delta.jsonl.gz` is an attributable compressed export of the 2,809 rows only, with Rank15 frames in hexadecimal and no raw recordings. SHA-256 `4fe46b176151b06b030643bab41a8147ddcc874e87c763dc0b0d7f1ddc0d4907`. It is a review artifact rather than a production release, with no independent lexical qualification.

Review follow-up: the same 2,809 source windows and 48,137 codes were reproduced exactly (old/new frame and PCM SHA and code count all identical). Fresh copy +2,809, replay +0; source pool SHA and all 114,575 rows/metadata unchanged. Self-test passes normal, optimized, and no-site-packages Python, including removing the earlier onset and reordering rows. Synthetic data is only a temporary self-test and not part of the exported human observations.

## Full dataset expansion

See [EXPANSION.md](EXPANSION.md) for the complete 16-clip human-whisper pilot, pinned source hashes in the script, additional 4,481-row export, and unchanged prior 2,809-row result.
