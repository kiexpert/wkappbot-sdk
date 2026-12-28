-- Rank15 round-4 proposed DEVICE-LOCAL overlay schema (prototype, not wired into the app).
-- Lives only in the app's no-backup private directory (e.g. dictation-rank15-local-v1.db),
-- never committed, never uploaded. Public assets stay read-only and SHA-pinned:
--   rank15-public-syllables-v2.bin  sha256 ab14ad06...a1ff (unchanged)
--   public-word-review-v1.sqlite    sha256 42538c98...2923 (read-only)
--   rank15-observations-v1.bin      sha256 a9c7ceaa...803f (read-only, WK15OBS1)
-- Schema version: PRAGMA user_version = 1 (bump on every additive migration).

PRAGMA user_version = 1;

-- One locally-derived rank15 acoustic observation. No raw PCM, no raw text, no speaker id.
CREATE TABLE IF NOT EXISTS local_rank15_observation (
    obs_id        INTEGER PRIMARY KEY AUTOINCREMENT,
    label_cp      INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203), -- Hangul syllable codepoint (join key)
    mode          INTEGER NOT NULL CHECK(mode IN (0, 1)),                    -- 0 normal / 1 whisper (never cross-mode)
    rate_bucket   TEXT    NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),
    codes_hash    BLOB    NOT NULL CHECK(length(codes_hash) = 32),            -- sha256 of canonical u16le codes
    codes         BLOB    NOT NULL CHECK(length(codes) BETWEEN 2 AND 256 AND length(codes) % 2 = 0),
    source        TEXT    NOT NULL DEFAULT 'local' CHECK(source = 'local'),
    confidence    REAL    NOT NULL DEFAULT 1.0 CHECK(confidence BETWEEN 0.0 AND 1.0),
    obs_count     INTEGER NOT NULL DEFAULT 1 CHECK(obs_count >= 1),
    session_key   TEXT,                                                       -- opaque local transcript session ref (nullable)
    confirmed     INTEGER NOT NULL DEFAULT 0 CHECK(confirmed IN (0, 1)),     -- owner confirmed/corrected this pick
    created_at    INTEGER NOT NULL,                                           -- epoch ms
    updated_at    INTEGER NOT NULL,                                           -- epoch ms
    UNIQUE(label_cp, mode, rate_bucket, codes_hash)
);

CREATE INDEX IF NOT EXISTS idx_local_rank15_obs_lookup
    ON local_rank15_observation(mode, label_cp, rate_bucket);

-- Local usage / correction prior per label+mode. Drives homophone tie-breaks only
-- (score ordering is unchanged for non-ties). Stores counts/timestamps, never text.
CREATE TABLE IF NOT EXISTS local_label_stats (
    label_cp          INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203),
    mode              INTEGER NOT NULL CHECK(mode IN (0, 1)),
    confirmed_count   INTEGER NOT NULL DEFAULT 0 CHECK(confirmed_count >= 0),
    seen_count        INTEGER NOT NULL DEFAULT 0 CHECK(seen_count >= 0),
    last_confirmed_at INTEGER,
    updated_at        INTEGER NOT NULL,
    PRIMARY KEY(label_cp, mode)
);

-- Public side is read-only (attached or copied from the pinned asset). Prototype table shape:
CREATE TABLE IF NOT EXISTS public_rank15_gallery (
    label_cp   INTEGER NOT NULL,
    mode       INTEGER NOT NULL CHECK(mode IN (0, 1)),
    rate_bucket TEXT   NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),
    codes_hash BLOB    NOT NULL CHECK(length(codes_hash) = 32),
    codes      BLOB    NOT NULL,
    source     TEXT    NOT NULL DEFAULT 'public' CHECK(source = 'public'),
    PRIMARY KEY(label_cp, mode, rate_bucket, codes_hash)
);

-- Join view consumed by the overlay scorer. Mode is part of every key and filter.
CREATE VIEW IF NOT EXISTS v_rank15_gallery_join AS
    SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
           1.0 AS confidence, 1 AS obs_count, 0 AS updated_at
      FROM public_rank15_gallery
    UNION ALL
    SELECT source, label_cp, mode, rate_bucket, codes_hash, codes,
           confidence, obs_count, updated_at
      FROM local_rank15_observation
     WHERE obs_count >= 1;

-- Example lookup for one mode only (parameter binding: :mode, :label_cp):
--   SELECT * FROM v_rank15_gallery_join WHERE mode = :mode AND label_cp = :label_cp;
-- Example homophone tie-break prior (parameter binding: :mode):
--   SELECT label_cp, confirmed_count, seen_count, last_confirmed_at
--     FROM local_label_stats WHERE mode = :mode;
-- Rollback/reset (owner action): DELETE FROM local_rank15_observation;
--                               DELETE FROM local_label_stats;
-- Public assets are untouched, so removing the local DB restores public-only behaviour.
