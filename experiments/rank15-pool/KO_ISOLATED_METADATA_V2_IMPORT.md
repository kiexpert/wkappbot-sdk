# Korean CC0 metadata-only isolated pronunciation review append
Run from experiments/rank15-pool:
    python test_ko_isolated_metadata_v2.py
Default tests (including preflight-failure SQLite close and file deletion) consume the exact bundled receipts in korean-lingua-coda-v2/ and verify all 44 rows, 25 malformed cases and a temporary one-table SQLite fixture with insert/replay/old-row/metadata preservation. The exact production-size copy comparison is optional because the full DB is not bundled:
    KO_META_V2_BASE=/path/to/118098.sqlite KO_META_V2_FINAL=/path/to/118142.sqlite python test_ko_isolated_metadata_v2.py
Both environment paths must be supplied together; hashes are pinned and checked. Tests compare all 118098 prior rows, pool_meta, 3523 old candidate validation rows, 44 new rows, integrity and overwrite refusal.
To reproduce the exact isolated append to a new output copy:
    python import_ko_isolated_metadata_v2.py --base /path/to/118098.sqlite --output-copy /path/to/new-118142.sqlite --receipt-directory korean-lingua-coda-v2
No-args prints usage; any mismatched base or existing output fails. The original base SHA6dea28cc4a180836f87fbf03bf20ba8c71ff07f2b8f0486877be8916df38984c is never modified. Actual result118142 rows SHA6e68f734fe7e4843011d1af14873f9727d8353352a0c5a8d7ca9b4117ae3ddd6; +44 and replay0, prior data untouched. Full DB binary not distributed.
Eleven existing contributor group Q1357738 CC0 human ordinary pronunciation recordings, 10.1413125s, distinct source metadata/PCM/code hashes; 1/1.5/2/3 dependent rate variants. All 44 valid no prior source/PCM/frame overlap. Metadata label hint only, no interpreter ran; NOT_RUN. No true whisper, independent new speaker or lexical correctness claim. Same existing KO_ISOLATED origin and one-table schema; explicit metadata-only-v2 branch, earlier validator unchanged. No canonical/standard/autoaccept/training admission.
Pinned receipts are in korean-lingua-coda-v2/; source attribution and exact public metadata provenance retained. No raw audio, private data, model, DB binary or runtime changes.
