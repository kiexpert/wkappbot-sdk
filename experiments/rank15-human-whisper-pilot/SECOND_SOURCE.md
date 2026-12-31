# Independent source-group expansion — ASR-Eval-Bench

[Daniel Rosehill / ASR-Eval-Bench](https://huggingface.co/datasets/danielrosehill/ASR-Eval-Bench) is released under CC BY 4.0, pinned revision `3f37d946a6240b948c1861fc8766282bd2e98802`. Attribution: Daniel Rosehill. The dataset describes one self-recording speaker, distinct from the Hey Lemon recording group. This is not a multi-speaker recognition benchmark; it adds a distinct source group.

The actual viewer metadata exposes 499 clips. Exactly 25 carry the whispered dimension and no singing tag/category; only those 25 speech clips were fetched from revision-pinned viewer audio paths. 24 are source train split; one source test clip (row 39, 21 words) is held out and never inserted. The 25 clips total 135.093875 s; actual PCM byte counts agreed with metadata within 80ms. Viewer WAV headers may use an indefinite frame count, so a canonical 16kHz mono PCM16 WAV was rewritten with **identical** PCM bytes. Both original and normalized WAV hashes and PCM hashes are pinned in the manifest. The export contains no audio, transcript, or speaker fingerprint.

200/200 acoustic CLI executions completed (25 clips × 4 rates × 2 configurations), zero cap overflow. The held-out row is not reference data. This source provides prompt transcripts, not gold word boundaries, and the native public CLI emits acoustic events, not recognized words. Word accuracy is not measurable from this run. The English gallery field `en-us` is the existing schema's language key, not an accent claim. Source-reported SNR is provenance only; none of these windows is independently noise-measured.

| Rate | Source train lattice events | Source train baseline events | New candidate windows |
|---|---:|---:|---:|
| 1 | 223 | 767 | 766 |
| 1.5 | 151 | 574 | 574 |
| 2 | 114 | 404 | 404 |
| 3 | 74 | 260 | 259 |
| Total | 562 | 2005 | 2003 |

The one reserved test clip separately produced lattice 17/12/11/7 and baseline 37/27/19/15 active acoustic events at the four rates; no lexical score, no insertion.

Same Rank15 code, existing one-table schema and stable source row/rate/onset identity. In an isolated copy of the full first source pool (121,865 rows, including original 114,575 and Hey Lemon 7,290 candidates), 2,003 new rows/20,618 code positions were inserted. All previous 121,865 original tuples and metadata unchanged, repeat +0, integrity pass. Combined 123,868 total with 9,293 human candidate rows across the two source groups. All candidates unknown, no verified hits or automatic activation. Export `candidate-token-second-source.jsonl.gz` only new rows SHA256 `1490086f4bbe3425df50213ef6e9812b578def5060c3726e1add7da1d331348c`.

## Reproduce
Use revision-pinned Hugging Face dataset viewer row audio (25 manifest row numbers; verify SHA256), put original files under audio/ and normalize WAV headers under normalized/ without modifying PCM (verify both hashes). Run public CLI and FFmpeg rates as in README with file stem including manifest row and id. Invoke `ingest_second_source.py --ingest --work-dir <workdir> --base-pool <verified SQLite> --base-sha256 <sha> --output <isolated copy>`. With no args or `--self-test`, actual Rank15 synthetic-only isolated fixture checks stable keys, repeat insertion, held-out exclusion. This selftest does not train or score real speech.
