# Actual 39C3 four-rate technical advisory tokens: append-only proof
Existing one-table candidate lane, no schema or shared validator change. `technical_hint_rows.py` adds explicit opt-in `four_rate=True` for these two SHA-pinned publisher groups; default legacy three-rate mapping byte-for-byte equal on all621 previous actual rows. Two CC BY4 sources (Max & Julian, rahix), actual 1200s of technical spoken lectures,59 interpreter+caption advisory intervals,236 distinct PCM and Rank15 candidate rows,59 at each 1/1.5/2/3× (7940 code positions). Exact 19 new hint terms compared to earlier pool; normal human speech, not actual whisper, no independent human word adjudication or score. Source URLs, official audio/caption SHA, model SHA, exact source timings and license in sibling receipt directories. Raw/full captions/model not committed.
New three-rate rows retain old TECH origin and opaque candidate identity; actual copied source-sample/variant-sample ratio and recipe are checked, `standard=false`, actual rate retained. Rate3 exact existing TECH_RATE3 origin,59 linked actual 1× parent rows, recipe `atempo=1.5,atempo=2` and actual ratio validated, no additional independent speakers. Existing shared validator and schema unchanged. All candidate-only, no verified lexical/hit/training/auto/standard/join. No production activation.
Exact immutable base118142 SHA6e68f734fe7e4843011d1af14873f9727d8353352a0c5a8d7ca9b4117ae3ddd6; source URL/SHA/PCM/frame/key/ordinal overlap0, repeat insertion0, all prior tuples/meta/DDL identical, SQLite integrity ok and FK0. Final copy118378 SHA2651a98d2afa8a995bcfe683a29a6af3915d928f647cb625d22eb419119fb4ad. No DB artifact merged or deployed. Result JSON retained.
From `experiments/rank15-pool/` (ordinary test needs only committed receipts, not a DB):
```
python test_technical_four_rate.py
```
Expected 22 passed + 1 optional skipped. To run complete exact-copy test with immutable verified base at any caller-supplied path:
```
WK_TECH_FOUR_RATE_BASE=/path/to/verified-118142.sqlite python test_technical_four_rate.py
```
Expected 23 passed, exact output hash compared and base hash unchanged. Full test creates its own temporary copy and deletes only that copy afterward. If a persistent verified copy is needed:
```
python import_technical_four_rate.py --run --base /path/to/verified-118142.sqlite \
  --base-sha256 6e68f734fe7e4843011d1af14873f9727d8353352a0c5a8d7ca9b4117ae3ddd6 \
  --output-copy NEW.sqlite --pager tech-new-pager/candidates.json \
  --printing tech-new-printing/candidates.json
```
File `fixtures/technical_hint_rows_v1.py.txt` is a pinned source-only test fixture (SHA811e0e0b15044e210cf884fd25763c708615a2129b0c6d88b595f5b670a211fb); used only for exact old mapping parity. Existing previous actual input receipts live in `human-tech-diverse-v2-20261230/aligned-hints.json` and `human-tech-vocab-growth-20261230/candidates.json`; no duplicated copies. Source-specific receipt and source protocol directories `tech-new-pager/` and `tech-new-printing/`, supporting pool-audit README/code under `tech-new-39c3-proof/`. Do not copy local symlinks, temp data, test DB, model or binary into Git. New source scripts ≤400 lines.

No-argument importer invocation prints usage only, does not load an input database or create output. Historical mapper is a `.py.txt` byte-exact test fixture, deliberately not a standalone selftest script.
