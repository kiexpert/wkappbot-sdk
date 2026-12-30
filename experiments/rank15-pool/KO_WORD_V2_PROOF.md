# Korean read-word v2 exact candidate append

Unchanged Korean word candidate importer/contract from prior review. Immutable prior review copy SHA503142a5803502159541f0a3b28142edf9decbbe3b8386774fbdd6cf01b247f2 (117578 rows). New receipt SHA5c9e1a7f5fc3f1ec0ff2ecb6cd0c08adf33c37fa305872b51378ff249a9aa249, design SHA95b4030435a3b5b87fdf8af93d3712bae54ca6f22fcf5685476e3a07821a51dc. Use same import command in KO_WORD_PUBLIC_IMPORT.md with these hashes and explicit paths.

Actual local copy 117761 rows, SHA d2ed09687afe74a2473f37915970041e5b53d7e02e50dcc7e02b7a0d55b89da3. +183 actual word-code observations, 61 acoustic intervals, 17 terms. Acquired 65 full clips across 30 pseudonymous corpus groups; 59 clips from 27 groups contribute hints. Three acquisition groups overlap prior v1, so this is not an independent speaker test. No source file, source ID, source row, or PCM hash overlap across complete v1/v2 receipts, including clips with zero accepted intervals. Known prior DB source and PCM hash overlaps zero, frame hash overlap zero, replay inserts zero. Missing prior digests cannot prove dedup for those rows.

Verifier compares every old and new tuple, pool_meta, foreign keys, integrity, and exact receipt/source hashes. Run:
    python verify_ko_word_v2.py --prior PRIOR.sqlite --final FINAL.sqlite --v1 V1-candidates.json --v2 V2-candidates.json --design V2-design.json

All new records are opaque human normal/read unknown-noise advisory candidates with null canonical/codepoint, zero verified hits, no auto/lexical join or actual training enrollment. Source licensing CC BY 4.0 preserved. No raw audio or full transcript, no recognition-rate claim, no production or device write. Existing four contract tests pass; exact v2 crossproof passes. This is a local review append, not a released database.
