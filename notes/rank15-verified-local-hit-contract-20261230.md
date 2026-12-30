# Phone-local verified-hit feedback audit
Exact main 56112f0d16db4f99b8f57ae10aedf8ed5915eeb3. Paths relative to android-appbot/app/src/main/java/kr/kivilab/appbot/ui.

Rank15LocalCandidateWriter.kt (60c3731d5594030c46a57fb89577104864c46712) is the only actual production observation INSERT; source search found no verified-label writer. It creates unconfirmed event observations with obs_count=1, correct_hit_count=0, label/mode/rate/confidence NULL. Opaque evidence_key is unique per exact capture event (process seed + route generation + ordinal), replay checks byte/hash and provenance. Distinct capture events with same code are preserved, not verified hits.

Rank15LocalCandidateSchema.kt (f07fa7b46da5cdbf02912043f1ffba3608bb127e) already has UNIQUE(label_cp, mode, rate_bucket, codes_hash), allowing same token/different verified label to remain separate. But LEGACY_LABELED requires evidence_key NULL, and correct_hit_count is nullable; no receipt ledger/one-time proven event increment exists. Rank15LocalDb.kt (332d4e857d6f9b6e8fc28935963ebae2909b5c4b) selects only confirmed labeled rows with actual mode/rate; Rank15LocalJoin.kt (6e612c5d68ababc402282aee88903b1b671cb15e) uses unique confirmed templates, not repeated frequency as independent votes. Existing Android proof source android-git-proof/dictation-android-proof/kr/kivilab/appbot/Rank15LocalStorageAndroidProof.kt (6bcf0af61b42714918894ee1d68230c8510d8e6e) asserts duplicate event and hits0; source only in this run.

PrivateDictationEditDialog.kt (12d72968fefa0a3633a23fd5911c421dc966af7d) confirms whole text/archive session+sequence+revision; it does not prove a specific acoustic token/label. Rank15AdvisoryEngine.kt (c900420ac032a1056b60f0874661e8ab04169197) production alignment null and qualification disabled. Therefore no safe verified-hit updater can be connected now.

## Exact disposable SQL proof
test_sql.py loads actual writer INSERT and current v2 schema strings verbatim. Actual in-memory SQLite:
- Same token/different opaque event => two unknown rows, replay same event unique constraint, verified hits0, confirmed join0.
- Same token/different known answer => two separate labeled rows; same answer duplicate rejected by unique key.
- Event receipt on LEGACY_LABELED refused by current CHECK; thus replay-safe known-answer hit accounting cannot be proven without a reviewed extension.
- Four rows retained and integrity OK. No actual phone/private data, Kotlin or Android runtime or production mutation performed.

Repro: python3 test_sql.py in this fixture directory.

## Proposed smallest safe next path
Require genuine aligned candidate receipt tied to exact current route/sample span, archive revision, explicitly verified answer, measured mode/rate, not whole-text correction or interpreter/TTS hint alone. Extend same existing table via reviewed migration: preserve original unknown event row and its unique evidence_key, add separate verified-answer/mode/rate/receipt annotation fields with unique verified receipt and one-time admission. In one SQLite transaction check exact row/hash+bytes, valid receipt, route and owner authorization, mark accepted only once; update existing confirmed aggregate on label+mode+rate+same token hash+bytes or insert a new competing-answer aggregate. Increment only new verified event; replay no increment; differing answer from new event remains distinct. An inconsistent replay/changed correction revision must be explicitly handled, never silently double count. Keep unverified samples/hints at zero, original rows unchanged, no deletion/pruning. No new DB/table required, but migration and genuine caller qualification are required; no dormant production patch proposed now.

## Acceptance criteria before any production migration
1. Qualify and prove actual caller's acoustic alignment, source event, exact observed bytes and owner-confirmed label; no guessed syllable from transcript position, no LLM-only agreement, no default mode/rate.
2. Validate signed/current schema and applicable local review policy on I/O worker. One atomic receipt+aggregate transaction; revoke before admission prevents both; crash rolls both back. No external transfers; no raw PCM storage.
3. New verified event + same token/same answer => exactly one hit increment; replay same event/receipt => unchanged count even after process restart; same event with differing receipt/answer => conflict, no increment. New verified event + same token/different answer => separate aggregate, existing candidate remains. Same digest/different bytes => reject, no merge. Mode/rate qualification preserved.
4. Every unverified source (capture, gain, VAD, TTS, ASR/caption/interpreter hint), unknown/noise-only record, and invalid/stale route contributes zero verified hits. Historical legacy nullable hit values remain unknown; do not initialize from obs_count.
5. Existing tagged unknown rows, all previous answers, canonical references, and private DB contents preserved. Confirmed lookup may consume validated hit counts as candidate ordering only under reviewed policy; no automatic label acceptance or display mutation. Prove idempotent replay, concurrent updates, transaction rollback, malformed/collision inputs, no new table/database, and actual Android caller/runtime before release.
