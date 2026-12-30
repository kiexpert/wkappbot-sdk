CREATE TABLE tokens (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  sha256 TEXT NOT NULL UNIQUE,            -- idempotent key (see SCHEMA.md)
  lang TEXT NOT NULL,                     -- 'ko' | 'en-us'
  label TEXT NOT NULL,                    -- syllable / word text
  codepoint INTEGER,                      -- Unicode codepoint (ko syllables)
  mode TEXT NOT NULL,                     -- 'normal' | 'whisper'
  noise TEXT NOT NULL DEFAULT 'clean',    -- 'clean' | 'noisy'
  speed TEXT,                             -- '1','1.5','2','3','4' ...
  stretch_kind TEXT,                      -- 'atempo' | 'none' | 'warp:...' ...
  source TEXT,                            -- 'espeak-wasm' | 'espeak-native' ...
  synth_ver TEXT,                         -- generator version string
  round TEXT,                             -- 'r6' etc
  tags TEXT NOT NULL DEFAULT '[]',        -- JSON array (contains 무노이즈 / 잡음포함)
  frames_blob BLOB NOT NULL,              -- Rank15 raw bytes (u16le code sequence)
  created_at TEXT NOT NULL,               -- ISO-8601 UTC
  origin TEXT,                            -- WK15OBS2 | WK15OBS1 | WK15CAN2 | R6_VARWARP
  origin_row INTEGER,                     -- row ordinal inside origin
  code_count INTEGER,
  frames_sha256 TEXT,
  pcm_sha256 TEXT,
  rate_requested REAL,
  rate_observed REAL,
  canonical_id INTEGER,
  extra TEXT                              -- free JSON
);
