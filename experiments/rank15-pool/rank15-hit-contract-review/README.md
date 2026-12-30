# Confirmed hit semantics — same-table review proposal, not activated

## Exact existing evidence
Official Pickle release rank15-main-pool-v1-20261230, raw SHA
f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc.
Immutable read-only audit: 114575 distinct observation keys, 100303 distinct
frame SHA values, 72554 known PCM SHA values. Same exact token+language+answer
has 8993 repeated groups (19324 rows; max10). Same token+language has 3730
competing-answer groups (8451 rows; max6 answers), including 3730 same-mode
groups (8448 rows). Equal frame SHA never had different actual frame bytes.
These are acoustic observations, **not verified hit counts**.

Current main pool_ingest.py blob 70946a2eca7251cf043107291684509adaca05ec
and schema blob ab53586e6b6d25bd264e8d7397d4f9ecb6ae490e; review #1641
head 03424958 pool_ingest.py blob 4d6909b5e886af2d93a3062c470e21a42b1156f6,
schema blob c658362ae4220276e2b18e583e41ddee9642aefb, candidate contract blob
98303c8a00454ddf925c686a833fbd27874a29d8. All use unique observation SHA
derived from language, label, mode, noise, speed, stretch, rank hash,
origin and origin_row; INSERT OR IGNORE is replay-safe, not a hit counter.
No hit counter column or hit/confirmation key in official valid extra JSON.
code_count is number of packed Rank15 frames. Review-only candidate tags forbid
confirmed/auto/lexical join and require verified_hit_increment=0.

## Proposed explicit migration, no new table
One existing tokens table only; preserve every legacy row and its key, payload,
metadata. Add row_kind (legacy-observation default, confirmed-pair,
confirmed-receipt, confirmed-evidence), pair_sha256, observation_sha256, verified_hits default 0,
receipt_sha256 (evidence-only self-FK to tokens.sha256),
and partial unique indexes (one aggregate per pair; one evidence per observation).
CHECKs require non-null digest-shaped keys for confirmed rows, integer
nonnegative counts, legacy keys null/count zero, and evidence count zero.
Existing pool_meta unchanged in this fixture. This is not v1-compatible automatic
activation: a future versioned migration and consumer audit is required.

Pair identity is (codec namespace, exact packed Rank15 bytes/hash, language,
mode, NFC answer), no casefold or forced spelling; collision check compares
actual bytes/answer. Different answer or mode is a separate pair. Noise/rate
remain evidence metadata. Observation identity is stable original source SHA,
precise half-open original-source span and codec namespace; independent new
observations may increment once. Derived rate variants of one original interval
are not independent. Exact replay does not increment; contradictory answer/token
for same observation fails closed and requires an explicit audited correction
revision, never silent overwrite. The production observation identifier must be
issued by an authenticated source/confirmation verifier, not trusting caller-
supplied booleans, advisory ASR, titles, captions, or training hints.

Transaction BEGIN IMMEDIATE: hard runtime input checks (never Python assert),
check receipt identity and current evidence/count binding, then insert the
immutable admitted receipt and its exact-bound evidence row. The evidence self-FK
references the receipt in the same tokens table; an exact-field trigger rejects
missing, forged or mismatched receipts even if foreign_keys is disabled. AFTER INSERT trigger updates existing pair or inserts only if absent using
actual indexed evidence count in the same statement; before insert/update
triggers enforce count equality. Confirmed evidence and pair identity cannot
be changed or deleted; evidence disagreement and integer overflow fail closed.
Any failure rolls back receipt, evidence and aggregate. BEFORE INSERT/UPDATE collision guards reject OR REPLACE of confirmed pair/evidence by ID, SHA, pair or observation key, even with recursive triggers OFF. All pair metadata immutable except evidence-bound count. Recursive triggers also enabled by guarded API;
the fixture connection callback authorizes only the exact validated receipt tuple.
It is reset immediately; raw SQL cannot mint a receipt using an unmanaged or
default-denied connection. This is NOT authentication against a privileged caller
who can register SQL functions or change DB/DDL. A real verifier must exist outside
SQLite; no production caller or schema is enabled.
Same exact pair with a fresh independently confirmed receipt increments only the
aggregate; competing answer inserts its own aggregate. Store pair answer in
extra, labels opaque and noise unknown for review-only nonlexical fixture rows.
The existing id PK and sha256 observation key remain separate from the partial
pair/evidence uniqueness indexes. Exact-search index:
`CREATE INDEX confirmed_exact_search ON tokens(lang,mode,frames_sha256,verified_hits DESC,pair_sha256) WHERE row_kind='confirmed-pair';`
Exact query filters row_kind, lang, mode, frames_sha256 AND frames_blob, orders
verified_hits DESC, pair_sha256 ASC. Full disposable pool EXPLAIN returned
`SEARCH tokens USING INDEX confirmed_exact_search (lang=? AND mode=? AND frames_sha256=?)`
with no temporary B-tree; exact result equals brute sort including competing
answers and updates reorder automatically. No new table or PK replacement.
Exact-token retrieval checks actual packed bytes/hash, sorts verified_hits DESC,
then stable pair SHA only for deterministic tie order. All equal-hit alternatives
are returned. Approximate retrieval uses supplied acoustic distance ASC first,
verified_hits DESC on equal distance, stable pair SHA last; no invented distance
tolerance or replacement for acoustic scoring. Unknown/advisory observations
never participate in this verified ranking. Never convert
historical occurrence counts to correct hits, prune, merge all answers, or
activate unknown/held/advisory rows. No new tables and no production writes.

## Reproduction and limits
pair_hit_proposal_test.py is a **fixture-only model** with a private test sentinel,
no real authenticated confirmation caller or production entrypoint. Ten base tests (ordinary Python and python -O): exact unique index metadata plus same pair fresh/replay/dependent
rate, competing answer rank, mode, unknown/conflicting receipt, injected atomic
rollback and unchanged legacy, malformed runtime/SQL and overflow rejection,
concurrent independent writers (17 hits, 16 replays, one conflict), and exact/approx
ordering (2>1, preserved 2/2 tie, fresh increment flips order; lower acoustic
distance always wins despite fewer hits), plus direct INSERT/UPDATE OR REPLACE regressions under recursive_triggers=OFF.
`test_receipt_guards.py` adds five tests: raw SQL mint attempts with FK ON/OFF,
unknown unmanaged connection, immutable receipt binding and transaction rollback,
duplicate pair/evidence rejection with replacement trigger removed in isolated
fixtures, and exact mutation of each unique index proving duplicates otherwise
become possible. The base metadata check catches either nonunique mutation.
verify_disposable_copy.py accepts only explicit exact original release and a
new output fixture path. Actual full-size disposable test preserved all 114575
legacy field tuples, pool_meta, table names; 2 fixture pairs, 3 admitted receipts and 3 fixture evidence rows, verified counts 2 and 1,
original historical counts zero; final fixture-only 114583 rows, integrity/FK PASS,
original SHA unchanged. Full
disposable verifier also ran under python -O with explicit exception checks.
No human/audio verified hit was created. Never distribute disposable fixture
DB or deploy these provisional columns until a trusted caller and consumer gates
are implemented and tested. Existing official release remains immutable.
