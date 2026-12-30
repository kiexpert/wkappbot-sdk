# Rank15 search keys and ordering review (2026-12-30)

## Current persisted and in-memory identities

- Released Pickle v1 official DB, SHA256 f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc, 114,575 rows: `tokens.id INTEGER PRIMARY KEY AUTOINCREMENT` (SQLite row identity); `sha256 TEXT NOT NULL UNIQUE` (observation identity/idempotency), not the acoustic token or answer pair. No verified-hit counter. Existing secondary indexes: `(lang,round)`, `(lang,label,mode)`, `(noise)`, `(origin)`, `(lang,mode,noise)`; no `frames_sha256` index. Same exact token has up to six competing labels. One tokens data table; pool_meta and SQLite sequence are existing bookkeeping.
- Phone local v2 main 56112f0d16db4f99b8f57ae10aedf8ed5915eeb3 (Rank15LocalCandidateSchema.kt): `obs_id INTEGER PRIMARY KEY AUTOINCREMENT`, `UNIQUE(label_cp,mode,rate_bucket,codes_hash)`, separate unique `evidence_key` for unknown capture, `idx_local_rank15_obs_lookup(mode,label_cp,rate_bucket)`. `public_rank15_gallery` PK (label_cp,mode,rate_bucket,codes_hash); `local_label_stats` PK (label_cp,mode). A preexisting view UNION ALL reads confirmed legacy rows only. `correct_hit_count` exists but is NULL for migrated old labels and 0 for unknown capture. No verified replayable correction producer; observation count is not a confirmed-hit count.
- WK15 legacy search is an in-memory label-indexed gallery, not direct SQL: build validates sequence and per-label reference limits, 8-point coarse Hamming shortlist with ties, 24-point ±4 DTW, per-label min error, sort by error then label ID, include equal top-five boundary. Signed policy mode/rate-1 gallery and optional cascade impose exact signed topM budget; stage-1 ties by stable label ID are intentional, while stage-2 retains boundary ties. The local overlay uses confirmed distinct templates and signed confidence, not hit count. See accompanying verified-hit ranking note for exact source blobs.

## Proposed ordering and indexes (review only)

Three distinct identities: maintain observation key (original immutable source/span receipt, speed variants do not independently increment), candidate pair key (codec namespace + exact token bytes/digest + language + mode + normalized answer), and acoustic lookup key (token digest, language, mode). Retain same-token different answers, update hit count only for new verified evidence for the same pair. Verify actual token bytes after hash seek to avoid treating digest collision as equality; conflicting evidence requires adjudication. No automatic acceptance or fake hit count.

For exact historical observations only, isolated V1-compatible index proposal:

```sql
CREATE INDEX review_exact_lookup ON tokens(frames_sha256,lang,mode,label,id);
SELECT id,label FROM tokens
 WHERE frames_sha256=? AND lang=? AND mode=? AND frames_blob=?
 ORDER BY label,id;
```

This speeds the exact token lookup without modifying existing records or creating a new table; it is not approximate acoustic search. V1 has no verified hit values.

Separate sibling V5 fixture-only verified-pair design uses `CREATE INDEX confirmed_exact_search ON tokens(lang,mode,frames_sha256,verified_hits DESC,pair_sha256) WHERE row_kind='confirmed-pair'`. Its pair label is opaque; answer resides in extra JSON. Pair digest is only a deterministic tie key, not lexical answer ordering. If owner requires literal normalized answer lexical ordering, use the same normalized answer value in an index expression and matching ORDER BY after verified_hits, with stable pair key last; require SQLite expression-index compatibility and independent migration review first. Retain every exact competitor; verified hits descending changes display order, not confidence/acceptance. For approximate matches, actual acoustic distance ascending is primary; hits descending only when the acoustic score ties, then deterministic answer/pair key. A token hash B-tree cannot replace DTW; do not alter signed candidate budgets or pretend the exact index accelerates general recognition.

## Executed proof

From official immutable V1, select 24 highest competing-label groups, deterministic tie by row count and SHA, 3 repetitions per arm. Exact observed token bytes queried (no synthetic records). Official plan uses `idx_tokens_label_mode(lang=?)` plus temp B-tree. New index seeks all three key fields with no temp sort. Same in-memory projection and separately actual disk-backed disposable official copy both produce identical ordered results (72 each); wrong-byte test returns none. Disk copy median 32.279→0.011747ms, p95 36.818→0.045675ms (warm/uncontrolled OS cache, no cold claim). Actual row count114575, exact two-way EXCEPT zero for tokens/pool_meta/sqlite_sequence, table definitions/names unchanged, integrity ok and FK0. Original official SHA unchanged. Index never installed in production.

Actual isolated Kotlin compiler host test on exact Rank15CandidateSearch.kt (2ae7172...), Rank15PolicySearch.kt (6a07453...), Rank15LocalJoin.kt (6e612c5...), with field-only source-derived policy stub, passed all three focused controls: legacy exact competing labels and duplicate observation no vote; noncascade signed search/local overlay same; hard cascade topM=1 retains only one identical-token competitor and reports topTied=false as documented candidate-only behavior. Does not exercise policy signature/parser, Android, or actual device. No runtime change.

Run proof explicitly: `python3 exact_lookup_review.py --run /path/to/official/main_pool.sqlite`. No argument prints usage only. Uses Python standard library and temporary copy; proof JSON records source SHA, complete plans, measurements and parity. Timing is local host exact-query lookup only, not word accuracy or real-time recognition.
