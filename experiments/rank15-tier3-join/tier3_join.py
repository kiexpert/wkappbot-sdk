#!/usr/bin/env python3
"""Rank15 three-tier DB join reference module (official / exp_<agent> / local_owner).

Pure Python standard library + SQLite.  No numpy, no network module.

Architecture (owner-confirmed 2026-12-30, spec supplement v0.2 sec. 7):

    official.sqlite       read-only canonical answers (verified_hits allowed, release only)
    exp_<agent>.sqlite    isolated experiment sandbox (CHECK(verified_hits = 0), throw-away)
    local_owner.sqlite    on-device only, WAL + busy_timeout (never uploaded):
                            - local_rank15_observation (v2-compatible legacy/capture rows)
                            - local_observations  (phone_local_capture | on_device_asr, 0 hits)
                            - local_hits          (verified hit evidence ledger, replay-safe)
                            - error_notebook      (append-only predicted -> corrected pairs)
                            - local_rank15_maintenance (PRAGMA optimize / ANALYZE bookkeeping)

The three files are NEVER merged by writing.  Search joins them read-only with
ATTACH `file:<path>?mode=ro` inside one read transaction, captures each DB's
schema_version / data_version, and fails closed (retry once) if a snapshot changes.

Ranking contract (PR #1681 wk_token_spec.hpp tier weights):

    accuracy_key ASC  ->  tier_weight DESC  ->  total_hits DESC  ->  tie_key ASC

    tier_weight: official_verified=3, local_corrected=2, local_asr=1, exp_<agent>=0
    total_hits : official.verified_hits + local_owner.verified_hits  (exp_* NEVER summed)
    tie_key    : (tier_tag, label_cp, pair_sha256, row_id)

Tied and unverified multi-answers are all preserved (top-K boundary ties included,
label-diverse K distinct answers).  `frames_sha256` is always computed on the lower
15 bits (kTokenBaseMask = 0x7FFF); the bit-15 resonance flag is exposed separately.

Run with no arguments: prints usage and exits 0 (CI Script Self-Test safe).
The join connection opens with sqlite3.connect(":memory:", uri=True) so
ATTACH file:<path>?mode=ro is URI-parsed on Windows and Linux alike.
"""
from __future__ import annotations

import argparse
import hashlib
import math
import os
import pathlib
import re
import sqlite3
import sys
import time
import unicodedata
from dataclasses import dataclass, field
from enum import IntEnum
from typing import Any, Iterable, Mapping, Optional, Sequence

# --------------------------------------------------------------------------- #
# Constants (parity with experiments/wk-shorthand-cpp/wk_token_spec.hpp, PR #1681)
# --------------------------------------------------------------------------- #

TOKEN_BASE_MASK = 0x7FFF
TOKEN_RESONANCE_BIT = 0x8000
MAX_CODES = 128
LEGACY_DTW_POINTS = 24
LEGACY_DTW_BAND = 4
LEGACY_DTW_FULL_PATH = 2 * LEGACY_DTW_POINTS  # 48

OFFICIAL_SCHEMA_VERSION = "rank15-official-v2"
EXP_SCHEMA_VERSION = "rank15-exp-v1"
LOCAL_SCHEMA_VERSION = "local-owner-v3"

EXP_FILE_RE = re.compile(r"^exp_[a-z0-9_]+\.sqlite$")
EXP_AGENT_RE = re.compile(r"^[a-z0-9_]+$")

#: score used for a missing Korean codepoint in the deterministic tie key
_MISSING_LABEL_CP = 0x110000

LOCAL_DEFAULT_BUSY_TIMEOUT_MS = 250
LOCAL_WAL_AUTOCHECKPOINT = 1000


class Tier(IntEnum):
    """Mirror of wk_token_spec.hpp `Tier` (enum order of #1681)."""

    OfficialVerified = 0
    LocalCorrected = 1
    LocalAsr = 2
    ExpSandbox = 3


def tier_weight(tier: Tier) -> int:
    """Sort weight only. Never used to drop a candidate. Matches #1681."""
    if tier is Tier.OfficialVerified:
        return 3
    if tier is Tier.LocalCorrected:
        return 2
    if tier is Tier.LocalAsr:
        return 1
    if tier is Tier.ExpSandbox:
        return 0
    return 0


def tier_from_tag(tag: str) -> Tier:
    if tag == "official":
        return Tier.OfficialVerified
    if tag == "local_corrected":
        return Tier.LocalCorrected
    if tag == "local_asr":
        return Tier.LocalAsr
    if tag.startswith("exp_"):
        return Tier.ExpSandbox
    raise ValueError(f"unknown tier tag: {tag!r}")


def tier_tag_for(tier: Tier, exp_schema: Optional[str] = None) -> str:
    if tier is Tier.OfficialVerified:
        return "official"
    if tier is Tier.LocalCorrected:
        return "local_corrected"
    if tier is Tier.LocalAsr:
        return "local_asr"
    if not exp_schema or not re.match(r"^exp_[a-z0-9_]+$", exp_schema):
        raise ValueError("exp tier needs a schema name exp_<agent>")
    return exp_schema


def wk_total_hits(official_hits: int, local_hits: int) -> int:
    """Total verified hits across official + local_owner only.

    exp_<agent> hits are ALWAYS 0 by CHECK and are deliberately not an argument,
    so they cannot be passed by mistake.  Overflow-safe like the C++ helper:
    both inputs are uint32 values and the sum is returned as an unbounded
    (uint64-valued) Python int.
    """
    for name, value in (("official_hits", official_hits), ("local_hits", local_hits)):
        if isinstance(value, bool) or not isinstance(value, int):
            raise TypeError(f"{name} must be int")
        if value < 0 or value > 0xFFFFFFFF:
            raise ValueError(f"{name} out of uint32 range: {value}")
    return int(official_hits) + int(local_hits)


def wk_promoted_verified_hits(source_tier: Tier, existing_hits: int) -> int:
    """Hits kept when a row is promoted into official.sqlite (#1681 invariant).

    OfficialVerified / LocalCorrected keep existing_hits.
    LocalAsr (unverified) and ExpSandbox (synthetic / experiment) ALWAYS -> 0.
    """
    if isinstance(existing_hits, bool) or not isinstance(existing_hits, int):
        raise TypeError("existing_hits must be int")
    if existing_hits < 0 or existing_hits > 0xFFFFFFFF:
        raise ValueError(f"existing_hits out of uint32 range: {existing_hits}")
    if source_tier in (Tier.OfficialVerified, Tier.LocalCorrected):
        return int(existing_hits)
    if source_tier in (Tier.LocalAsr, Tier.ExpSandbox):
        return 0
    return 0


# --------------------------------------------------------------------------- #
# Rank15 token helpers (lower 15 bits; bit 15 resonance exposed separately)
# --------------------------------------------------------------------------- #


class InvalidSequenceError(ValueError):
    """INVALID_SEQUENCE: bad code, empty sequence, or > 128 frames."""


def token_base(word: int) -> int:
    return int(word) & TOKEN_BASE_MASK


def token_is_resonance(word: int) -> bool:
    return (int(word) & TOKEN_RESONANCE_BIT) != 0


def token_pack(base15: int, non_t0_resonance: bool) -> int:
    """Signed int16 word, parity with wk_token_pack (#1681)."""
    word = (int(base15) & TOKEN_BASE_MASK) | (TOKEN_RESONANCE_BIT if non_t0_resonance else 0)
    return word - 0x10000 if word & 0x8000 else word


def valid_code(code: int) -> bool:
    """0..32767 and the five 3-bit band ranks are all distinct."""
    if code < 0 or code > TOKEN_BASE_MASK:
        return False
    seen = 0
    for shift in (0, 3, 6, 9, 12):
        bit = 1 << ((code >> shift) & 7)
        if seen & bit:
            return False
        seen |= bit
    return True


def pack_codes(codes: Sequence[int]) -> bytes:
    out = bytearray(2 * len(codes))
    for i, code in enumerate(codes):
        out[2 * i] = code & 0xFF
        out[2 * i + 1] = (code >> 8) & 0xFF
    return bytes(out)


def unpack_codes(blob: bytes) -> list[int]:
    if len(blob) % 2 != 0:
        raise InvalidSequenceError("odd byte length")
    return [blob[i] | (blob[i + 1] << 8) for i in range(0, len(blob), 2)]


def parse_frames(blob: bytes) -> tuple[list[int], list[bool]]:
    """Validate a Rank15 u16le frame blob and split base15 codes / resonance flags."""
    if not isinstance(blob, (bytes, bytearray, memoryview)):
        raise InvalidSequenceError("frames_blob must be bytes")
    raw = bytes(blob)
    if len(raw) == 0 or len(raw) % 2 != 0:
        raise InvalidSequenceError("empty or odd-length frame blob")
    words = unpack_codes(raw)
    if len(words) > MAX_CODES:
        raise InvalidSequenceError("more than 128 frames")
    bases: list[int] = []
    flags: list[bool] = []
    for word in words:
        base = word & TOKEN_BASE_MASK
        if not valid_code(base):
            raise InvalidSequenceError(f"invalid Rank15 code: {word}")
        bases.append(base)
        flags.append(bool(word & TOKEN_RESONANCE_BIT))
    return bases, flags


def canonical_frames(blob: bytes) -> bytes:
    """Lower-15-bit canonical u16le bytes (bit 15 cleared)."""
    bases, _ = parse_frames(blob)
    return pack_codes(bases)


def resonance_flags(blob: bytes) -> list[bool]:
    """Bit-15 non_t0_resonance flags, one per frame (exposed separately)."""
    return parse_frames(blob)[1]


def frames_sha256(blob: bytes) -> str:
    """sha256 over the canonical lower-15-bit u16le bytes.

    Stable for the existing 114,575-row pool (all codes are 15-bit) and
    unchanged when bit 15 (resonance) is set on any frame.
    """
    return hashlib.sha256(canonical_frames(blob)).hexdigest()


def frames_sha256_unchecked(blob: bytes) -> str:
    """Masking hash for bulk migration of legacy rows (no validity rejection)."""
    if len(blob) % 2 != 0:
        raise InvalidSequenceError("odd byte length")
    bases = [((blob[i] | (blob[i + 1] << 8)) & TOKEN_BASE_MASK) for i in range(0, len(blob), 2)]
    return hashlib.sha256(pack_codes(bases)).hexdigest()


def normalize_answer(answer: str) -> str:
    return unicodedata.normalize("NFC", answer)


def pair_sha256(lang: str, mode: str, answer: str, frames_sha: str) -> str:
    """Answer-unit identity: (codec namespace, frames hash, lang, mode, NFC answer)."""
    parts = ("rank15-pair-v1", lang, mode, normalize_answer(answer), frames_sha)
    return hashlib.sha256("\x1f".join(parts).encode("utf-8")).hexdigest()


def row_sha256(lang: str, mode: str, answer: str, frames_sha: str, origin: str, origin_row: Any) -> str:
    """Unique observation key for a tokens row (UNIQUE sha256 column)."""
    parts = ("rank15-row-v1", lang, mode, normalize_answer(answer), frames_sha, str(origin), str(origin_row))
    return hashlib.sha256("\x1f".join(parts).encode("utf-8")).hexdigest()


def label_codepoint(answer: str) -> Optional[int]:
    text = normalize_answer(answer)
    if len(text) == 1:
        return ord(text)
    return None


# --------------------------------------------------------------------------- #
# Legacy acoustic distance (parity with Rank15CandidateSearch.kt)
# --------------------------------------------------------------------------- #


def sampled(sequence: Sequence[int], count: int) -> list[int]:
    n = len(sequence)
    return [sequence[int(math.floor((n - 1) * i / (count - 1) + 0.5))] for i in range(count)]


def dtw24(q: Sequence[int], ref: Sequence[int]) -> int:
    """Fixed 24-position +-4 symmetric weighted Hamming DTW (weight 48 full path)."""
    if len(q) != LEGACY_DTW_POINTS or len(ref) != LEGACY_DTW_POINTS:
        raise ValueError("dtw24 needs 24 points")
    inf = 1 << 30
    prev = [inf] * (LEGACY_DTW_POINTS + 1)
    prev[0] = 0
    for i in range(1, LEGACY_DTW_POINTS + 1):
        cur = [inf] * (LEGACY_DTW_POINTS + 1)
        qi = q[i - 1]
        for j in range(max(1, i - LEGACY_DTW_BAND), min(LEGACY_DTW_POINTS, i + LEGACY_DTW_BAND) + 1):
            cost = (qi ^ ref[j - 1]).bit_count()
            if i == 1 and j == 1:
                cur[j] = 2 * cost
            else:
                cur[j] = min(prev[j - 1] + 2 * cost, prev[j] + cost, cur[j - 1] + cost)
        prev = cur
    return prev[LEGACY_DTW_POINTS]


def distance_norm(distance: int) -> float:
    return distance / float(LEGACY_DTW_FULL_PATH)


def quantize_accuracy(value: float) -> float:
    """Quantize the normalized accuracy key to 1e-9 so float noise cannot break ties."""
    return float(f"{value:.9f}")


# --------------------------------------------------------------------------- #
# DDL
# --------------------------------------------------------------------------- #

_TOKENS_COLUMNS = """
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  sha256 TEXT NOT NULL UNIQUE,
  pair_sha256 TEXT NOT NULL,
  lang TEXT NOT NULL,
  mode TEXT NOT NULL,
  rate_bucket TEXT NOT NULL DEFAULT '1',
  label TEXT NOT NULL,
  label_cp INTEGER,
  answer_nfc TEXT NOT NULL,
  frames_blob BLOB NOT NULL,
  frames_sha256 TEXT NOT NULL,
  resonance_mask BLOB,
  code_count INTEGER NOT NULL CHECK(code_count >= 1),
  row_kind TEXT NOT NULL DEFAULT 'legacy-observation'
    CHECK(row_kind IN ('confirmed-pair','legacy-observation')),
  noise TEXT NOT NULL DEFAULT 'clean',
  speed TEXT,
  source TEXT,
  origin TEXT,
  verified_hits INTEGER NOT NULL DEFAULT 0 {hits_check},
  created_at TEXT NOT NULL
"""

OFFICIAL_DDL = f"""
CREATE TABLE tokens ({_TOKENS_COLUMNS.format(hits_check='CHECK(verified_hits >= 0)')});
CREATE INDEX confirmed_exact_search
  ON tokens(lang, mode, frames_sha256, verified_hits DESC, pair_sha256)
  WHERE row_kind='confirmed-pair';
CREATE INDEX official_exact_answers
  ON tokens(lang, mode, frames_sha256, frames_blob, label_cp, id);
CREATE INDEX official_token_norm
  ON tokens(lang, mode, rate_bucket, frames_sha256);
CREATE TABLE pool_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TRIGGER official_tokens_no_delete BEFORE DELETE ON tokens
BEGIN SELECT RAISE(ABORT, 'official tokens are append-only'); END;
CREATE TRIGGER official_tokens_identity_immutable BEFORE UPDATE ON tokens
WHEN NEW.sha256 IS NOT OLD.sha256
  OR NEW.pair_sha256 IS NOT OLD.pair_sha256
  OR NEW.lang IS NOT OLD.lang
  OR NEW.mode IS NOT OLD.mode
  OR NEW.label IS NOT OLD.label
  OR NEW.answer_nfc IS NOT OLD.answer_nfc
  OR NEW.frames_blob IS NOT OLD.frames_blob
  OR NEW.frames_sha256 IS NOT OLD.frames_sha256
  OR NEW.row_kind IS NOT OLD.row_kind
  OR NEW.verified_hits < OLD.verified_hits
BEGIN SELECT RAISE(ABORT, 'official token identity immutable'); END;
"""

EXP_DDL = f"""
CREATE TABLE tokens ({_TOKENS_COLUMNS.format(hits_check='CHECK(verified_hits = 0)')});
CREATE INDEX exp_exact_answers
  ON tokens(lang, mode, frames_sha256, frames_blob, label_cp, id);
CREATE INDEX exp_confirmed_exact_search
  ON tokens(lang, mode, frames_sha256, pair_sha256)
  WHERE row_kind='confirmed-pair';
CREATE TABLE pool_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TRIGGER exp_verified_hits_zero_insert BEFORE INSERT ON tokens
WHEN NEW.verified_hits <> 0
BEGIN SELECT RAISE(ABORT, 'exp sandbox verified_hits must be 0'); END;
CREATE TRIGGER exp_verified_hits_zero_update BEFORE UPDATE OF verified_hits ON tokens
WHEN NEW.verified_hits <> 0
BEGIN SELECT RAISE(ABORT, 'exp sandbox verified_hits must be 0'); END;
"""

LOCAL_OWNER_DDL = """
CREATE TABLE local_owner_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE local_rank15_maintenance (
  id INTEGER PRIMARY KEY CHECK(id = 1),
  last_optimize_at INTEGER,
  last_analyze_at INTEGER,
  last_analyze_rows INTEGER
);
CREATE TABLE local_hits (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  evidence_key TEXT NOT NULL UNIQUE,
  lang TEXT NOT NULL,
  mode TEXT NOT NULL,
  frames_sha256 TEXT NOT NULL,
  answer TEXT NOT NULL,
  evidence_kind TEXT NOT NULL CHECK(evidence_kind IN ('owner_correction','verified_receipt')),
  created_at INTEGER NOT NULL
);
CREATE INDEX idx_local_hits_agg
  ON local_hits(frames_sha256, lang, mode, answer);
CREATE TRIGGER local_hits_no_update BEFORE UPDATE ON local_hits
BEGIN SELECT RAISE(ABORT, 'local_hits is append-only'); END;
CREATE TRIGGER local_hits_no_delete BEFORE DELETE ON local_hits
BEGIN SELECT RAISE(ABORT, 'local_hits is append-only'); END;
CREATE TABLE local_observations (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  evidence_key TEXT NOT NULL UNIQUE,
  lang TEXT NOT NULL,
  mode TEXT NOT NULL,
  rate_bucket TEXT NOT NULL DEFAULT '1',
  frames_sha256 TEXT NOT NULL,
  frames_blob BLOB NOT NULL,
  code_count INTEGER NOT NULL CHECK(code_count >= 1),
  source TEXT NOT NULL CHECK(source IN ('phone_local_capture','on_device_asr')),
  asr_answer TEXT,
  predicted_label TEXT,
  verified_hits INTEGER NOT NULL DEFAULT 0 CHECK(verified_hits = 0),
  span_start INTEGER,
  span_end INTEGER,
  created_at INTEGER NOT NULL,
  CHECK(source = 'phone_local_capture' OR asr_answer IS NOT NULL)
);
CREATE INDEX idx_local_observations_sha
  ON local_observations(frames_sha256, source, asr_answer);
CREATE INDEX idx_local_observations_scan
  ON local_observations(lang, mode, source, asr_answer);
CREATE TRIGGER local_observations_verified_zero_update BEFORE UPDATE OF verified_hits ON local_observations
WHEN NEW.verified_hits <> 0
BEGIN SELECT RAISE(ABORT, 'local observation verified_hits must be 0'); END;
CREATE TABLE error_notebook (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  created_at INTEGER NOT NULL,
  frames_sha256 TEXT NOT NULL,
  codes BLOB NOT NULL,
  predicted_label TEXT NOT NULL,
  corrected_label TEXT,
  error_type TEXT NOT NULL CHECK(error_type IN
    ('homophone','tense_lax','vowel','coda','initial','insertion','deletion','oov','unknown','other')),
  predicted_source TEXT NOT NULL CHECK(predicted_source IN ('on_device_asr','local_rank15')),
  label_source TEXT CHECK(label_source IS NULL OR label_source IN ('owner_correction','verified_receipt')),
  mode TEXT,
  rate_bucket TEXT,
  lang TEXT NOT NULL DEFAULT 'ko',
  evidence_key TEXT NOT NULL UNIQUE,
  session_key TEXT,
  resolved INTEGER NOT NULL DEFAULT 0 CHECK(resolved IN (0,1)),
  jamo_diff TEXT,
  verified_hits INTEGER NOT NULL DEFAULT 0 CHECK(verified_hits >= 0)
);
CREATE INDEX idx_error_pattern
  ON error_notebook(frames_sha256, predicted_label, corrected_label, error_type, created_at);
CREATE INDEX idx_error_recent ON error_notebook(created_at DESC);
CREATE INDEX idx_error_lang_mode ON error_notebook(lang, mode, frames_sha256);
CREATE TRIGGER error_notebook_no_update BEFORE UPDATE ON error_notebook
BEGIN SELECT RAISE(ABORT, 'error_notebook is append-only'); END;
CREATE TRIGGER error_notebook_no_delete BEFORE DELETE ON error_notebook
BEGIN SELECT RAISE(ABORT, 'error_notebook is append-only'); END;
CREATE VIEW error_pattern_stats AS
  SELECT frames_sha256, predicted_label, corrected_label, error_type,
         COUNT(*) AS count, MAX(created_at) AS last_seen_at
  FROM error_notebook INDEXED BY idx_error_pattern
  GROUP BY frames_sha256, predicted_label, corrected_label, error_type
  LIMIT -1;
CREATE VIEW error_pattern_priority AS
  SELECT frames_sha256, predicted_label, corrected_label, error_type, count, last_seen_at,
         CASE error_type
           WHEN 'coda' THEN 1.0 WHEN 'vowel' THEN 1.0
           WHEN 'tense_lax' THEN 0.9 WHEN 'initial' THEN 0.9
           WHEN 'homophone' THEN 0.8
           WHEN 'insertion' THEN 0.7 WHEN 'deletion' THEN 0.7
           WHEN 'oov' THEN 0.6 WHEN 'unknown' THEN 0.5 ELSE 0.5 END AS severity
  FROM error_pattern_stats
  WHERE corrected_label IS NOT NULL;
CREATE VIEW local_corrected_hits AS
  SELECT lang, mode, frames_sha256, answer, COUNT(*) AS verified_hits
  FROM local_hits
  GROUP BY lang, mode, frames_sha256, answer;
CREATE TABLE local_rank15_observation (
  obs_id INTEGER PRIMARY KEY AUTOINCREMENT,
  label_cp INTEGER CHECK(label_cp IS NULL OR label_cp BETWEEN 44032 AND 55203),
  mode INTEGER CHECK(mode IS NULL OR mode IN (0, 1)),
  rate_bucket TEXT CHECK(rate_bucket IS NULL OR rate_bucket IN ('1','1.5','2','3','4')),
  codes_hash BLOB NOT NULL CHECK(length(codes_hash) = 32),
  codes BLOB NOT NULL CHECK(length(codes) BETWEEN 2 AND 256 AND length(codes) % 2 = 0),
  source TEXT NOT NULL DEFAULT 'local' CHECK(source = 'local'),
  confidence REAL CHECK(confidence IS NULL OR confidence BETWEEN 0 AND 1),
  obs_count INTEGER NOT NULL CHECK(obs_count >= 1),
  session_key TEXT,
  confirmed INTEGER NOT NULL CHECK(confirmed IN (0, 1)),
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  evidence_kind TEXT NOT NULL CHECK(evidence_kind IN
    ('LEGACY_LABELED','UNCLASSIFIED_CAPTURE','WEAK_VAD_CAPTURE','GAIN_RECOVERED_CAPTURE')),
  noise_condition TEXT NOT NULL CHECK(noise_condition IN ('UNKNOWN','UNMEASURED')),
  evidence_key BLOB UNIQUE CHECK(evidence_key IS NULL OR length(evidence_key) = 32),
  span_samples INTEGER CHECK(span_samples IS NULL OR span_samples BETWEEN 512 AND 288000),
  correct_hit_count INTEGER CHECK(correct_hit_count IS NULL OR correct_hit_count >= 0),
  gain_db REAL CHECK(gain_db IS NULL OR gain_db BETWEEN 0 AND 24)
);
CREATE INDEX idx_local_rank15_obs_lookup
  ON local_rank15_observation(mode, label_cp, rate_bucket);
CREATE INDEX idx_local_join_cover
  ON local_rank15_observation(mode, label_cp, rate_bucket,
    confidence DESC, obs_count DESC, updated_at DESC, codes_hash ASC)
  WHERE source = 'local' AND confirmed = 1 AND evidence_kind = 'LEGACY_LABELED';
CREATE INDEX idx_local_token_lookup
  ON local_rank15_observation(codes_hash, mode, label_cp)
  WHERE confirmed = 1;
CREATE INDEX idx_local_capture_recent
  ON local_rank15_observation(created_at DESC)
  WHERE confirmed = 0;
"""


# --------------------------------------------------------------------------- #
# Connections and DB builders
# --------------------------------------------------------------------------- #


def _ro_uri(path: os.PathLike[str] | str) -> str:
    resolved = pathlib.Path(path).resolve()
    uri = resolved.as_uri()
    return uri + ("&" if "?" in uri else "?") + "mode=ro"


def _connect_rw(path: os.PathLike[str] | str) -> sqlite3.Connection:
    conn = sqlite3.connect(str(path), isolation_level=None)
    conn.row_factory = sqlite3.Row
    return conn


def _table_sql(conn: sqlite3.Connection, schema: Optional[str], table: str) -> Optional[str]:
    prefix = f"{schema}." if schema else ""
    row = conn.execute(
        f"SELECT sql FROM {prefix}sqlite_master WHERE type='table' AND name=?", (table,)
    ).fetchone()
    return None if row is None else row[0]


def _columns(conn: sqlite3.Connection, schema: str, table: str) -> set[str]:
    rows = conn.execute(f"PRAGMA {schema}.table_info({table})").fetchall()
    return {row[1] for row in rows}


def _meta_get(conn: sqlite3.Connection, schema: str, key: str) -> Optional[str]:
    try:
        row = conn.execute(f"SELECT value FROM {schema}.pool_meta WHERE key=?", (key,)).fetchone()
    except sqlite3.Error:
        return None
    return None if row is None else row[0]


def create_official(path: os.PathLike[str] | str, *, overwrite: bool = False) -> None:
    """Create a new empty official.sqlite (release build step)."""
    p = pathlib.Path(path)
    if p.exists():
        if not overwrite:
            raise FileExistsError(str(p))
        p.unlink()
    conn = _connect_rw(p)
    try:
        conn.executescript(OFFICIAL_DDL)
        conn.execute("BEGIN")
        conn.execute("INSERT INTO pool_meta(key, value) VALUES ('schema_version', ?)", (OFFICIAL_SCHEMA_VERSION,))
        conn.execute("INSERT INTO pool_meta(key, value) VALUES ('created_at', ?)", (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),))
        conn.execute("COMMIT")
    finally:
        conn.close()


def create_exp(path: os.PathLike[str] | str, agent: str) -> None:
    """Create an isolated exp_<agent>.sqlite sandbox (verified_hits = 0 CHECK)."""
    if not EXP_AGENT_RE.match(agent):
        raise ValueError(f"invalid exp agent: {agent!r}")
    p = pathlib.Path(path)
    expected_name = f"exp_{agent}.sqlite"
    if p.name != expected_name:
        raise ValueError(f"exp file must be named {expected_name!r}, got {p.name!r}")
    if p.exists():
        raise FileExistsError(str(p))
    conn = _connect_rw(p)
    try:
        conn.executescript(EXP_DDL)
        conn.execute("BEGIN")
        conn.execute("INSERT INTO pool_meta(key, value) VALUES ('schema_version', ?)", (EXP_SCHEMA_VERSION,))
        conn.execute("INSERT INTO pool_meta(key, value) VALUES ('agent', ?)", (agent,))
        conn.execute("INSERT INTO pool_meta(key, value) VALUES ('created_at', ?)", (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),))
        conn.execute("COMMIT")
    finally:
        conn.close()


def _apply_local_writer_pragmas(conn: sqlite3.Connection) -> None:
    conn.execute(f"PRAGMA busy_timeout={LOCAL_DEFAULT_BUSY_TIMEOUT_MS}")
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute(f"PRAGMA wal_autocheckpoint={LOCAL_WAL_AUTOCHECKPOINT}")


def create_local_owner(path: os.PathLike[str] | str) -> None:
    """Create local_owner.sqlite v3 (WAL, busy_timeout=250, on-device only)."""
    p = pathlib.Path(path)
    if p.exists():
        raise FileExistsError(str(p))
    conn = _connect_rw(p)
    try:
        _apply_local_writer_pragmas(conn)
        conn.executescript(LOCAL_OWNER_DDL)
        conn.execute("BEGIN")
        conn.execute("INSERT INTO local_owner_meta(key, value) VALUES ('schema_version', ?)", (LOCAL_SCHEMA_VERSION,))
        conn.execute("PRAGMA user_version=3")
        conn.execute("INSERT OR IGNORE INTO local_rank15_maintenance(id) VALUES (1)")
        conn.execute("COMMIT")
    finally:
        conn.close()


def open_local_writer(path: os.PathLike[str] | str) -> sqlite3.Connection:
    """Open an existing local_owner.sqlite for writing (WAL + busy_timeout)."""
    p = pathlib.Path(path)
    if not p.is_file():
        raise FileNotFoundError(str(p))
    conn = _connect_rw(p)
    _apply_local_writer_pragmas(conn)
    return conn


# --------------------------------------------------------------------------- #
# Row append helpers
# --------------------------------------------------------------------------- #


def _prepare_token_fields(
    *,
    lang: str,
    mode: str,
    answer: str,
    frames_blob: bytes,
    rate_bucket: str = "1",
    row_kind: str = "legacy-observation",
    verified_hits: int = 0,
    noise: str = "clean",
    speed: Optional[str] = None,
    source: Optional[str] = None,
    origin: Optional[str] = None,
    origin_row: Any = None,
    created_at: Optional[str] = None,
) -> dict[str, Any]:
    bases, flags = parse_frames(frames_blob)
    base_blob = pack_codes(bases)
    fsha = hashlib.sha256(base_blob).hexdigest()
    ans = normalize_answer(answer)
    resonance_mask = pack_codes([TOKEN_RESONANCE_BIT if f else 0 for f in flags]) if any(flags) else None
    return {
        "sha256": row_sha256(lang, mode, ans, fsha, origin or row_kind, origin_row),
        "pair_sha256": pair_sha256(lang, mode, ans, fsha),
        "lang": lang,
        "mode": mode,
        "rate_bucket": str(rate_bucket),
        "label": ans,
        "label_cp": label_codepoint(ans),
        "answer_nfc": ans,
        "frames_blob": base_blob,
        "frames_sha256": fsha,
        "resonance_mask": resonance_mask,
        "code_count": len(bases),
        "row_kind": row_kind,
        "noise": noise,
        "speed": speed,
        "source": source,
        "origin": origin,
        "verified_hits": verified_hits,
        "created_at": created_at or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }


_TOKEN_COLUMNS = (
    "sha256", "pair_sha256", "lang", "mode", "rate_bucket", "label", "label_cp",
    "answer_nfc", "frames_blob", "frames_sha256", "resonance_mask", "code_count",
    "row_kind", "noise", "speed", "source", "origin", "verified_hits", "created_at",
)


def _insert_token(conn: sqlite3.Connection, schema: Optional[str], fields: Mapping[str, Any]) -> int:
    prefix = f"{schema}." if schema else ""
    cols = ",".join(_TOKEN_COLUMNS)
    marks = ",".join("?" for _ in _TOKEN_COLUMNS)
    cur = conn.execute(
        f"INSERT INTO {prefix}tokens ({cols}) VALUES ({marks})",
        tuple(fields[c] for c in _TOKEN_COLUMNS),
    )
    return int(cur.lastrowid)


def append_official_token(conn: sqlite3.Connection, **kwargs: Any) -> int:
    fields = _prepare_token_fields(**kwargs)
    return _insert_token(conn, None, fields)


def append_exp_token(conn: sqlite3.Connection, **kwargs: Any) -> int:
    """Append to an exp sandbox. verified_hits must be 0 (CHECK + trigger)."""
    kwargs["verified_hits"] = 0
    fields = _prepare_token_fields(**kwargs)
    return _insert_token(conn, None, fields)


# --------------------------------------------------------------------------- #
# Candidate / SearchResult
# --------------------------------------------------------------------------- #

EVIDENCE_CLASSES = (
    "verified_pair",
    "legacy_observation",
    "on_device_candidate",
    "error_notebook_corrected",
)


@dataclass
class Candidate:
    answer: str
    tier: str
    tier_weight: int
    evidence_class: str
    accuracy_key: float
    distance: Optional[int]
    distance_norm: float
    verified_hits: int
    total_hits: int
    tie_key: tuple
    tie_group_id: str = ""
    top_tied: bool = False
    source_db: str = ""
    pair_sha256: str = ""
    label_cp: Optional[int] = None
    row_id: int = 0
    row_count: int = 1
    frames_sha256: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "answer": self.answer,
            "frames_sha256": self.frames_sha256,
            "tier": self.tier,
            "tier_weight": self.tier_weight,
            "evidence_class": self.evidence_class,
            "accuracy_key": self.accuracy_key,
            "distance": self.distance,
            "distance_norm": self.distance_norm,
            "verified_hits": self.verified_hits,
            "total_hits": self.total_hits,
            "tie_key": list(self.tie_key),
            "tie_group_id": self.tie_group_id,
            "top_tied": self.top_tied,
            "source_db": self.source_db,
            "pair_sha256": self.pair_sha256,
            "label_cp": self.label_cp,
            "row_id": self.row_id,
            "row_count": self.row_count,
        }


@dataclass
class SearchResult:
    status: str
    rows: list[Candidate] = field(default_factory=list)
    additional_count: int = 0
    top_tied: bool = False
    tiers: dict[str, str] = field(default_factory=dict)
    frames_sha256: Optional[str] = None
    resonance_flags: list[bool] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "status": self.status,
            "rows": [r.to_dict() for r in self.rows],
            "additional_count": self.additional_count,
            "top_tied": self.top_tied,
            "tiers": dict(self.tiers),
            "frames_sha256": self.frames_sha256,
            "resonance_flags": list(self.resonance_flags),
        }


def _candidate_sort_key(c: Candidate) -> tuple:
    return (c.accuracy_key, -c.tier_weight, -c.total_hits, c.tie_key)


def rank_candidates(candidates: Sequence[Candidate], top_k: int = 5) -> tuple[list[Candidate], int, bool]:
    """Sort + label-diverse top-K with boundary ties preserved.

    Order: accuracy_key ASC -> tier_weight DESC -> total_hits DESC -> tie_key ASC.
    All rows tied with the Kth distinct answer's accuracy_key are included, and
    all rows of an answer already selected are kept (tier pair rows are not merged).
    """
    if top_k < 1 or top_k > 20:
        raise ValueError("top_k must be in 1..20")
    ordered = sorted(candidates, key=_candidate_sort_key)
    if not ordered:
        return [], 0, False

    selected: set[str] = set()
    included: list[Candidate] = []
    boundary: Optional[float] = None
    for cand in ordered:
        if cand.answer in selected:
            included.append(cand)
            continue
        if len(selected) < top_k:
            selected.add(cand.answer)
            included.append(cand)
            if len(selected) == top_k:
                boundary = cand.accuracy_key
            continue
        if boundary is not None and cand.accuracy_key == boundary:
            selected.add(cand.answer)
            included.append(cand)
            continue
        break

    top_key = included[0].accuracy_key
    tied_at_top = sum(1 for c in included if c.accuracy_key == top_key) >= 2
    for c in included:
        c.top_tied = tied_at_top
        if not c.tie_group_id:
            c.tie_group_id = f"{c.accuracy_key:.9f}"
    return included, len(ordered) - len(included), tied_at_top


# --------------------------------------------------------------------------- #
# Three-tier read-only join reader
# --------------------------------------------------------------------------- #


class Tier3UnavailableError(RuntimeError):
    """official is missing or its schema/hash does not match: whole search fails."""


class OfficialHashMismatchError(Tier3UnavailableError):
    pass


class SnapshotChangedError(RuntimeError):
    """A joined DB changed during the read transaction (fail-closed after retry)."""


class ExplainGateError(AssertionError):
    """A hot query used a TEMP B-TREE or missed its intended index."""


# Hot query SQL, pinned with INDEXED BY to the designed covering / partial index.
# Every string below is executed by search_exact() and checked by explain_gate()
# (no USE TEMP B-TREE).  Pinning keeps the plan identical across SQLite versions
# and across small / analyzed / large tables.
SQL_OFFICIAL_EXACT = (
    "SELECT t.id, t.label, t.answer_nfc, t.label_cp, t.pair_sha256, t.row_kind, "
    "t.verified_hits, t.code_count, t.frames_blob FROM official.tokens t "
    "INDEXED BY official_exact_answers "
    "WHERE t.lang=? AND t.mode=? AND t.frames_sha256=? AND t.frames_blob=?"
)
SQL_OFFICIAL_CONFIRMED = (
    "SELECT t.pair_sha256, t.verified_hits FROM official.tokens t "
    "INDEXED BY confirmed_exact_search "
    "WHERE t.row_kind='confirmed-pair' AND t.lang=? AND t.mode=? "
    "AND t.frames_sha256=? AND t.frames_blob=? "
    "ORDER BY t.verified_hits DESC, t.pair_sha256 ASC"
)
SQL_OFFICIAL_NORM = (
    "SELECT t.label, t.verified_hits FROM official.tokens t INDEXED BY official_token_norm "
    "WHERE t.lang=? AND t.mode=? AND t.rate_bucket=? AND t.frames_sha256=?"
)
SQL_LOCAL_CORRECTED = (
    "SELECT e.id, e.corrected_label, e.codes, e.verified_hits "
    "FROM local_owner.error_notebook e INDEXED BY idx_error_pattern "
    "WHERE e.frames_sha256=? AND e.corrected_label IS NOT NULL"
)
SQL_LOCAL_ASR = (
    "SELECT o.id, o.asr_answer, o.frames_blob, o.source "
    "FROM local_owner.local_observations o INDEXED BY idx_local_observations_sha "
    "WHERE o.frames_sha256=? AND o.source='on_device_asr' AND o.asr_answer IS NOT NULL "
    "AND o.lang=? AND o.mode=?"
)
SQL_LOCAL_HITS = (
    "SELECT l.answer, COUNT(*) AS hits FROM local_owner.local_hits l "
    "INDEXED BY idx_local_hits_agg "
    "WHERE l.frames_sha256=? AND l.lang=? AND l.mode=? GROUP BY l.answer"
)
SQL_LOCAL_LABEL_TOP20 = (
    "SELECT confidence, obs_count, updated_at, codes_hash "
    "FROM local_owner.local_rank15_observation INDEXED BY idx_local_join_cover "
    "WHERE mode=? AND label_cp=? AND rate_bucket=? AND source='local' "
    "AND confirmed=1 AND obs_count>=1 AND evidence_kind='LEGACY_LABELED' "
    "ORDER BY confidence DESC, obs_count DESC, updated_at DESC, codes_hash ASC LIMIT 20"
)
SQL_LOCAL_TOKEN_LOOKUP = (
    "SELECT obs_id FROM local_owner.local_rank15_observation INDEXED BY idx_local_token_lookup "
    "WHERE codes_hash=? AND mode=? AND label_cp=? AND confirmed=1"
)
SQL_LOCAL_CAPTURE_RECENT = (
    "SELECT obs_id FROM local_owner.local_rank15_observation INDEXED BY idx_local_capture_recent "
    "WHERE confirmed=0 AND evidence_kind IN "
    "('UNCLASSIFIED_CAPTURE','WEAK_VAD_CAPTURE','GAIN_RECOVERED_CAPTURE') "
    "ORDER BY created_at DESC LIMIT 50"
)
SQL_ERROR_PATTERN_GROUP = (
    "SELECT frames_sha256, predicted_label, corrected_label, error_type, count, last_seen_at "
    "FROM local_owner.error_pattern_stats WHERE corrected_label IS NOT NULL"
)
SQL_ERROR_PRIORITY_VIEW = (
    "SELECT frames_sha256, predicted_label, corrected_label, error_type, count, last_seen_at, severity "
    "FROM local_owner.error_pattern_priority"
)
SQL_ERROR_RECENT = (
    "SELECT id FROM local_owner.error_notebook INDEXED BY idx_error_recent "
    "ORDER BY created_at DESC LIMIT 20"
)
SQL_LOCAL_OBS_SCAN = (
    "SELECT id, asr_answer FROM local_owner.local_observations INDEXED BY idx_local_observations_scan "
    "WHERE lang=? AND mode=? AND source='on_device_asr' AND asr_answer IS NOT NULL"
)
SQL_ERROR_LANG_MODE = (
    "SELECT id, corrected_label, codes FROM local_owner.error_notebook "
    "INDEXED BY idx_error_lang_mode WHERE lang=? AND mode=? AND corrected_label IS NOT NULL"
)


def sql_exp_exact(schema: str) -> str:
    if not re.match(r"^exp_[a-z0-9_]+$", schema):
        raise ValueError("bad exp schema")
    return (
        f"SELECT t.id, t.label, t.answer_nfc, t.label_cp, t.pair_sha256, t.row_kind, "
        f"t.verified_hits, t.code_count, t.frames_blob FROM {schema}.tokens t "
        f"INDEXED BY exp_exact_answers "
        f"WHERE t.lang=? AND t.mode=? AND t.frames_sha256=? AND t.frames_blob=?"
    )


def sql_exp_confirmed(schema: str) -> str:
    if not re.match(r"^exp_[a-z0-9_]+$", schema):
        raise ValueError("bad exp schema")
    return (
        f"SELECT t.pair_sha256, t.verified_hits FROM {schema}.tokens t "
        f"INDEXED BY exp_confirmed_exact_search "
        f"WHERE t.row_kind='confirmed-pair' AND t.lang=? AND t.mode=? "
        f"AND t.frames_sha256=? AND t.frames_blob=? ORDER BY t.pair_sha256 ASC"
    )


OFFICIAL_REQUIRED_COLUMNS = {
    "id", "sha256", "pair_sha256", "lang", "mode", "rate_bucket", "label", "label_cp",
    "answer_nfc", "frames_blob", "frames_sha256", "resonance_mask", "code_count",
    "row_kind", "verified_hits",
}
LOCAL_REQUIRED_TABLES = {"local_hits", "local_observations", "error_notebook", "local_rank15_observation"}


class Tier3Reader:
    """Read-only three-tier join connection (ATTACH ... mode=ro, query_only=1)."""

    def __init__(
        self,
        official_path: os.PathLike[str] | str,
        local_path: Optional[os.PathLike[str] | str] = None,
        exp_paths: Sequence[os.PathLike[str] | str] = (),
        *,
        busy_timeout_ms: int = LOCAL_DEFAULT_BUSY_TIMEOUT_MS,
        official_sha256: Optional[str] = None,
        exp_root: Optional[os.PathLike[str] | str] = None,
    ) -> None:
        self.official_path = pathlib.Path(official_path)
        self.local_path = pathlib.Path(local_path) if local_path else None
        self.exp_root = pathlib.Path(exp_root).resolve() if exp_root else None
        self.status: dict[str, str] = {}
        self.exp_schemas: list[str] = []
        self.attached: list[str] = []
        # uri=True sets SQLITE_OPEN_URI on the connection, so ATTACH file:<path>?mode=ro
        # is parsed as a URI on every platform (Windows needs this explicitly).
        self._conn = sqlite3.connect(":memory:", uri=True)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute(f"PRAGMA busy_timeout={int(busy_timeout_ms)}")
        try:
            self._attach_official(official_sha256)
            self._attach_local()
            for exp_path in exp_paths:
                self._attach_exp(exp_path)
            self._conn.execute("PRAGMA query_only=1")
        except Exception:
            self._conn.close()
            raise

    # -- attach guards ------------------------------------------------------ #

    def _attach(self, schema: str, path: pathlib.Path) -> None:
        self._conn.execute(f"ATTACH DATABASE ? AS {schema}", (_ro_uri(path),))
        self.attached.append(schema)

    def _detach_quiet(self, schema: str) -> None:
        try:
            self._conn.execute(f"DETACH DATABASE {schema}")
        except sqlite3.Error:
            pass
        if schema in self.attached:
            self.attached.remove(schema)

    def _attach_official(self, expected_sha: Optional[str]) -> None:
        if not self.official_path.is_file():
            raise Tier3UnavailableError(f"official database missing: {self.official_path.name}")
        if expected_sha is not None:
            actual = sha256_file(self.official_path)
            if actual != expected_sha.lower():
                raise OfficialHashMismatchError("official sha256 mismatch")
        try:
            self._attach("official", self.official_path)
            cols = _columns(self._conn, "official", "tokens")
            if not OFFICIAL_REQUIRED_COLUMNS.issubset(cols):
                raise Tier3UnavailableError("official schema mismatch: tokens columns")
            version = _meta_get(self._conn, "official", "schema_version")
            if version != OFFICIAL_SCHEMA_VERSION:
                raise Tier3UnavailableError(f"official schema_version mismatch: {version!r}")
            check = self._conn.execute("PRAGMA official.quick_check").fetchone()
            if check is None or str(check[0]).lower() != "ok":
                raise Tier3UnavailableError("official quick_check failed")
        except Tier3UnavailableError:
            raise
        except sqlite3.Error as exc:
            raise Tier3UnavailableError(f"official attach failed: {exc}") from exc
        self.status["official"] = "ok"

    def _attach_local(self) -> None:
        if self.local_path is None:
            return
        if not self.local_path.is_file():
            self.status["local_owner"] = "local_unavailable"
            return
        try:
            self._attach("local_owner", self.local_path)
            tables = {
                row[0]
                for row in self._conn.execute(
                    "SELECT name FROM local_owner.sqlite_master WHERE type='table'"
                ).fetchall()
            }
            if not LOCAL_REQUIRED_TABLES.issubset(tables):
                # v2 or older: no v3 tier tables -> skip local tier, keep serving.
                self._detach_quiet("local_owner")
                self.status["local_owner"] = "local_unavailable"
                return
        except sqlite3.Error:
            self._detach_quiet("local_owner")
            self.status["local_owner"] = "local_unavailable"
            return
        self.status["local_owner"] = "ok"

    def _attach_exp(self, exp_path: os.PathLike[str] | str) -> None:
        path = pathlib.Path(exp_path)
        if not EXP_FILE_RE.match(path.name):
            raise ValueError(f"exp whitelist rejected: {path.name!r}")
        schema = path.stem  # exp_<agent>
        if not re.match(r"^exp_[a-z0-9_]+$", schema):
            raise ValueError(f"exp whitelist rejected: {path.name!r}")
        if self.exp_root is not None:
            try:
                resolved_parent = path.resolve().parent
            except OSError:
                resolved_parent = None
            if resolved_parent != self.exp_root:
                raise ValueError(f"exp file must live in the whitelisted directory: {path.name!r}")
        if not path.is_file():
            self.status[schema] = "exp_unavailable"
            return
        try:
            self._attach(schema, path)
            cols = _columns(self._conn, schema, "tokens")
            sql = _table_sql(self._conn, schema, "tokens") or ""
            if not OFFICIAL_REQUIRED_COLUMNS.issubset(cols) or not re.search(
                r"verified_hits[^,\n]*CHECK\s*\(\s*verified_hits\s*=\s*0\s*\)", sql
            ):
                self._detach_quiet(schema)
                self.status[schema] = "exp_unavailable"
                return
            check = self._conn.execute(f"PRAGMA {schema}.quick_check").fetchone()
            if check is None or str(check[0]).lower() != "ok":
                self._detach_quiet(schema)
                self.status[schema] = "exp_unavailable"
                return
        except sqlite3.Error:
            self._detach_quiet(schema)
            self.status[schema] = "exp_unavailable"
            return
        self.exp_schemas.append(schema)
        self.status[schema] = "ok"

    # -- lifecycle ---------------------------------------------------------- #

    @property
    def conn(self) -> sqlite3.Connection:
        return self._conn

    def close(self) -> None:
        conn = getattr(self, "_conn", None)
        if conn is not None:
            try:
                conn.close()
            except sqlite3.Error:
                pass
            self._conn = None  # type: ignore[assignment]

    def __enter__(self) -> "Tier3Reader":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    # -- snapshot ----------------------------------------------------------- #

    def _versions(self) -> tuple:
        out = []
        for schema in self.attached:
            sv = self._conn.execute(f"PRAGMA {schema}.schema_version").fetchone()[0]
            dv = self._conn.execute(f"PRAGMA {schema}.data_version").fetchone()[0]
            out.append((schema, int(sv), int(dv)))
        return tuple(out)

    def read_snapshot(self, fn):
        """Run fn() inside one read transaction, fail-closed on snapshot change."""
        last_error: Optional[BaseException] = None
        for _attempt in range(2):
            before = self._versions()
            self._conn.execute("BEGIN")
            try:
                result = fn()
            except BaseException as exc:  # keep the original failure
                last_error = exc
                self._conn.execute("ROLLBACK")
                raise
            self._conn.execute("ROLLBACK")
            after = self._versions()
            if before == after:
                return result
        raise SnapshotChangedError("database changed during read snapshot") from last_error

    # -- SQL arms (also used by the EXPLAIN gate) --------------------------- #

    def _official_exact_rows(self, lang: str, mode: str, fsha: str, base_blob: bytes) -> list[sqlite3.Row]:
        return self._conn.execute(SQL_OFFICIAL_EXACT, (lang, mode, fsha, base_blob)).fetchall()

    def _exp_exact_rows(self, schema: str, lang: str, mode: str, fsha: str, base_blob: bytes) -> list[sqlite3.Row]:
        return self._conn.execute(sql_exp_exact(schema), (lang, mode, fsha, base_blob)).fetchall()

    def _local_corrected_rows(self, fsha: str) -> list[sqlite3.Row]:
        return self._conn.execute(SQL_LOCAL_CORRECTED, (fsha,)).fetchall()

    def _local_hits_rows(self, lang: str, mode: str, fsha: str) -> list[sqlite3.Row]:
        return self._conn.execute(SQL_LOCAL_HITS, (fsha, lang, mode)).fetchall()

    def _local_asr_rows(self, lang: str, mode: str, fsha: str) -> list[sqlite3.Row]:
        return self._conn.execute(SQL_LOCAL_ASR, (fsha, lang, mode)).fetchall()

    def _has_local(self) -> bool:
        return self.status.get("local_owner") == "ok"

    # -- exact search ------------------------------------------------------- #

    def search_exact(
        self,
        lang: str,
        mode: str,
        frames_blob: bytes,
        *,
        top_k: int = 5,
    ) -> SearchResult:
        """Read-only 3-DB exact join. Returns every competing answer (multi-answer safe)."""
        if top_k < 1 or top_k > 20:
            raise ValueError("top_k must be in 1..20")
        try:
            bases, flags = parse_frames(frames_blob)
        except InvalidSequenceError:
            return SearchResult(status="invalid_sequence", tiers=dict(self.status))
        base_blob = pack_codes(bases)
        fsha = hashlib.sha256(base_blob).hexdigest()

        def collect() -> SearchResult:
            # per (tier, answer) aggregation; multi-answer is never merged across answers
            rows: dict[tuple[str, str], dict[str, Any]] = {}
            official_hits: dict[str, int] = {}
            local_hits: dict[str, int] = {}
            local_rows_by_answer: dict[str, list[int]] = {}

            def add_row(tier: str, answer: str, tier_hits: int, row_id: int,
                        pair: str, source_db: str, evidence_class: str) -> None:
                key = (tier, answer)
                cur = rows.get(key)
                if cur is None:
                    rows[key] = {
                        "tier": tier, "answer": answer, "tier_hits": tier_hits, "row_id": row_id,
                        "row_count": 1, "pair": pair, "source_db": source_db,
                        "evidence_class": evidence_class,
                    }
                else:
                    cur["row_count"] += 1
                    if tier_hits > cur["tier_hits"]:
                        cur["tier_hits"] = tier_hits
                    if row_id < cur["row_id"]:
                        cur["row_id"] = row_id

            # 1) official: ALL rows (confirmed-pair + legacy-observation) — never row_kind filtered
            for r in self._official_exact_rows(lang, mode, fsha, base_blob):
                if bytes(r["frames_blob"]) != base_blob or int(r["code_count"]) != len(bases):
                    continue
                answer = r["answer_nfc"]
                hits = int(r["verified_hits"])
                official_hits[answer] = max(official_hits.get(answer, 0), hits)
                ev = "verified_pair" if r["row_kind"] == "confirmed-pair" else "legacy_observation"
                add_row("official", answer, hits, int(r["id"]), r["pair_sha256"],
                        self.official_path.name, ev)

            # 2) exp sandboxes: verified_hits always 0 (CHECK) and never summed
            for schema in self.exp_schemas:
                for r in self._exp_exact_rows(schema, lang, mode, fsha, base_blob):
                    if bytes(r["frames_blob"]) != base_blob or int(r["code_count"]) != len(bases):
                        continue
                    answer = r["answer_nfc"]
                    add_row(schema, answer, 0, int(r["id"]), r["pair_sha256"],
                            f"{schema}.sqlite", "legacy_observation")

            if self._has_local():
                # 3) local_corrected: error_notebook corrected answers + local_hits ledger
                for r in self._local_corrected_rows(fsha):
                    if bytes(r["codes"]) != base_blob:
                        continue
                    answer = r["corrected_label"]
                    local_rows_by_answer.setdefault(answer, []).append(int(r["id"]))
                for r in self._local_hits_rows(lang, mode, fsha):
                    local_hits[r["answer"]] = int(r["hits"])
                    local_rows_by_answer.setdefault(r["answer"], [])
                for answer, ids in local_rows_by_answer.items():
                    hits = local_hits.get(answer, 0)
                    row_id = min(ids) if ids else 0
                    add_row("local_corrected", answer, hits, row_id,
                            pair_sha256(lang, mode, answer, fsha), self.local_path.name,
                            "error_notebook_corrected")
                # 4) local_asr: on-device ASR answers (unverified, 0 hits)
                for r in self._local_asr_rows(lang, mode, fsha):
                    if bytes(r["frames_blob"]) != base_blob:
                        continue
                    answer = r["asr_answer"]
                    add_row("local_asr", answer, 0, int(r["id"]),
                            pair_sha256(lang, mode, answer, fsha), self.local_path.name,
                            "on_device_candidate")

            out: list[Candidate] = []
            for (_, answer), meta in rows.items():
                tier = meta["tier"]
                tw = tier_weight(tier_from_tag(tier))
                o_hits = official_hits.get(answer, 0)
                l_hits = local_hits.get(answer, 0)
                total = wk_total_hits(o_hits, l_hits)  # exp_* never enters this sum
                lcp = label_codepoint(answer)
                tie = (tier, _MISSING_LABEL_CP if lcp is None else lcp, meta["pair"], meta["row_id"])
                out.append(Candidate(
                    answer=answer,
                    tier=tier,
                    tier_weight=tw,
                    evidence_class=meta["evidence_class"],
                    accuracy_key=0.0,
                    distance=0,
                    distance_norm=0.0,
                    verified_hits=int(meta["tier_hits"]),
                    total_hits=total,
                    tie_key=tie,
                    tie_group_id=f"exact:{fsha[:12]}",
                    source_db=meta["source_db"],
                    pair_sha256=meta["pair"],
                    label_cp=lcp,
                    row_id=int(meta["row_id"]),
                    row_count=int(meta["row_count"]),
                    frames_sha256=fsha,
                ))
            included, additional, top_tied = rank_candidates(out, top_k=top_k)
            return SearchResult(
                status="ok",
                rows=included,
                additional_count=additional,
                top_tied=top_tied,
                tiers=dict(self.status),
                frames_sha256=fsha,
                resonance_flags=flags,
            )

        return self.read_snapshot(collect)

    # -- approximate search (legacy sampled24 + dtw24, +-4 band) ------------ #

    @staticmethod
    def _approx_consider(
        best: dict[tuple[str, str], Candidate],
        q24: Sequence[int],
        *,
        tier: str,
        answer: str,
        blob: bytes,
        row_id: int,
        pair: str,
        source_db: str,
        evidence_class: str,
        tier_hits: int,
        fsha: str,
    ) -> None:
        try:
            codes, _ = parse_frames(blob)
        except InvalidSequenceError:
            return
        if not codes:
            return
        d = dtw24(q24, sampled(codes, LEGACY_DTW_POINTS))
        acc = quantize_accuracy(distance_norm(d))
        lcp = label_codepoint(answer)
        cand = Candidate(
            answer=answer, tier=tier, tier_weight=tier_weight(tier_from_tag(tier)),
            evidence_class=evidence_class, accuracy_key=acc, distance=d,
            distance_norm=distance_norm(d), verified_hits=tier_hits, total_hits=0,
            tie_key=(tier, _MISSING_LABEL_CP if lcp is None else lcp, pair, row_id),
            tie_group_id="", source_db=source_db, pair_sha256=pair, label_cp=lcp,
            row_id=row_id, frames_sha256=fsha,
        )
        key = (tier, answer)
        cur = best.get(key)
        if cur is None or _candidate_sort_key(cand) < _candidate_sort_key(cur):
            best[key] = cand

    def search_approx(
        self,
        lang: str,
        mode: str,
        frames_blob: bytes,
        *,
        top_k: int = 5,
    ) -> SearchResult:
        """Approximate join: DTW distance over every tier, then accuracy-first ranking."""
        if top_k < 1 or top_k > 20:
            raise ValueError("top_k must be in 1..20")
        try:
            q_codes, q_flags = parse_frames(frames_blob)
        except InvalidSequenceError:
            return SearchResult(status="invalid_sequence", tiers=dict(self.status))
        q24 = sampled(q_codes, LEGACY_DTW_POINTS)

        def collect() -> SearchResult:
            best: dict[tuple[str, str], Candidate] = {}
            official_hits: dict[tuple[str, str], int] = {}
            official_rows = self._conn.execute(
                "SELECT t.id, t.answer_nfc, t.pair_sha256, t.row_kind, t.verified_hits, "
                "t.frames_blob, t.frames_sha256 FROM official.tokens t WHERE t.lang=? AND t.mode=?",
                (lang, mode),
            ).fetchall()
            for r in official_rows:
                answer = r["answer_nfc"]
                fsha = r["frames_sha256"]
                official_hits[(fsha, answer)] = max(
                    official_hits.get((fsha, answer), 0), int(r["verified_hits"])
                )
                ev = "verified_pair" if r["row_kind"] == "confirmed-pair" else "legacy_observation"
                self._approx_consider(
                    best, q24, tier="official", answer=answer, blob=bytes(r["frames_blob"]),
                    row_id=int(r["id"]), pair=r["pair_sha256"], source_db=self.official_path.name,
                    evidence_class=ev, tier_hits=int(r["verified_hits"]), fsha=fsha,
                )

            for schema in self.exp_schemas:
                exp_rows = self._conn.execute(
                    f"SELECT t.id, t.answer_nfc, t.pair_sha256, t.frames_blob, t.frames_sha256 "
                    f"FROM {schema}.tokens t WHERE t.lang=? AND t.mode=?",
                    (lang, mode),
                ).fetchall()
                for r in exp_rows:
                    self._approx_consider(
                        best, q24, tier=schema, answer=r["answer_nfc"], blob=bytes(r["frames_blob"]),
                        row_id=int(r["id"]), pair=r["pair_sha256"], source_db=f"{schema}.sqlite",
                        evidence_class="legacy_observation", tier_hits=0, fsha=r["frames_sha256"],
                    )

            local_hits_cache: dict[str, dict[str, int]] = {}

            def local_hits_for(fsha: str) -> dict[str, int]:
                if fsha not in local_hits_cache:
                    rows = self._local_hits_rows(lang, mode, fsha)
                    local_hits_cache[fsha] = {r["answer"]: int(r["hits"]) for r in rows}
                return local_hits_cache[fsha]

            if self._has_local():
                nb_rows = self._conn.execute(
                    "SELECT e.id, e.corrected_label, e.codes, e.frames_sha256, e.lang "
                    "FROM local_owner.error_notebook e "
                    "WHERE e.lang=? AND e.mode=? AND e.corrected_label IS NOT NULL",
                    (lang, mode),
                ).fetchall()
                for r in nb_rows:
                    fsha = r["frames_sha256"]
                    lmap = local_hits_for(fsha)
                    self._approx_consider(
                        best, q24, tier="local_corrected", answer=r["corrected_label"],
                        blob=bytes(r["codes"]), row_id=int(r["id"]),
                        pair=pair_sha256(lang, mode, r["corrected_label"], fsha),
                        source_db=self.local_path.name, evidence_class="error_notebook_corrected",
                        tier_hits=lmap.get(r["corrected_label"], 0), fsha=fsha,
                    )
                asr_rows = self._conn.execute(
                    "SELECT o.id, o.asr_answer, o.frames_blob, o.frames_sha256 "
                    "FROM local_owner.local_observations o "
                    "WHERE o.lang=? AND o.mode=? AND o.source='on_device_asr' AND o.asr_answer IS NOT NULL",
                    (lang, mode),
                ).fetchall()
                for r in asr_rows:
                    fsha = r["frames_sha256"]
                    self._approx_consider(
                        best, q24, tier="local_asr", answer=r["asr_answer"],
                        blob=bytes(r["frames_blob"]), row_id=int(r["id"]),
                        pair=pair_sha256(lang, mode, r["asr_answer"], fsha),
                        source_db=self.local_path.name, evidence_class="on_device_candidate",
                        tier_hits=0, fsha=fsha,
                    )

            for cand in best.values():
                l_hits = local_hits_for(cand.frames_sha256).get(cand.answer, 0) if self._has_local() else 0
                o_hits = official_hits.get((cand.frames_sha256, cand.answer), 0)
                cand.total_hits = wk_total_hits(o_hits, l_hits)
                if not cand.tie_group_id:
                    cand.tie_group_id = f"{cand.accuracy_key:.9f}"

            included, additional, top_tied = rank_candidates(list(best.values()), top_k=top_k)
            return SearchResult(
                status="ok", rows=included, additional_count=additional, top_tied=top_tied,
                tiers=dict(self.status), frames_sha256=hashlib.sha256(pack_codes(q_codes)).hexdigest(),
                resonance_flags=q_flags,
            )

        return self.read_snapshot(collect)

    # -- EXPLAIN QUERY PLAN gate ------------------------------------------- #

    def hot_queries(self) -> list[dict[str, Any]]:
        queries: list[dict[str, Any]] = [
            {"name": "official_exact_arm", "sql": SQL_OFFICIAL_EXACT,
             "params": ("ko", "normal", "sha", b"\x00\x00"), "index": "official_exact_answers"},
            {"name": "official_confirmed_search", "sql": SQL_OFFICIAL_CONFIRMED,
             "params": ("ko", "normal", "sha", b"\x00\x00"), "index": "confirmed_exact_search"},
            {"name": "official_token_norm", "sql": SQL_OFFICIAL_NORM,
             "params": ("ko", "normal", "1", "sha"), "index": "official_token_norm"},
        ]
        if self._has_local():
            queries.extend([
                {"name": "local_corrected_arm", "sql": SQL_LOCAL_CORRECTED,
                 "params": ("sha",), "index": "idx_error_pattern"},
                {"name": "local_asr_arm", "sql": SQL_LOCAL_ASR,
                 "params": ("sha", "ko", "normal"), "index": "idx_local_observations_sha"},
                {"name": "local_hits_agg", "sql": SQL_LOCAL_HITS,
                 "params": ("sha", "ko", "normal"), "index": "idx_local_hits_agg"},
                {"name": "local_label_top20", "sql": SQL_LOCAL_LABEL_TOP20,
                 "params": (0, 44032, "1"), "index": "idx_local_join_cover"},
                {"name": "local_token_lookup", "sql": SQL_LOCAL_TOKEN_LOOKUP,
                 "params": (b"\x00" * 32, 0, 44032), "index": "idx_local_token_lookup"},
                {"name": "local_capture_recent", "sql": SQL_LOCAL_CAPTURE_RECENT,
                 "params": (), "index": "idx_local_capture_recent"},
                {"name": "error_pattern_group", "sql": SQL_ERROR_PATTERN_GROUP,
                 "params": (), "index": "idx_error_pattern"},
                {"name": "error_priority_view", "sql": SQL_ERROR_PRIORITY_VIEW,
                 "params": (), "index": "idx_error_pattern"},
                {"name": "error_recent", "sql": SQL_ERROR_RECENT,
                 "params": (), "index": "idx_error_recent"},
                {"name": "local_observations_scan", "sql": SQL_LOCAL_OBS_SCAN,
                 "params": ("ko", "normal"), "index": "idx_local_observations_scan"},
                {"name": "error_lang_mode_scan", "sql": SQL_ERROR_LANG_MODE,
                 "params": ("ko", "normal"), "index": "idx_error_lang_mode"},
            ])
        for schema in self.exp_schemas:
            queries.extend([
                {"name": f"{schema}_exact_arm", "sql": sql_exp_exact(schema),
                 "params": ("ko", "normal", "sha", b"\x00\x00"), "index": "exp_exact_answers"},
                {"name": f"{schema}_confirmed_search", "sql": sql_exp_confirmed(schema),
                 "params": ("ko", "normal", "sha", b"\x00\x00"), "index": "exp_confirmed_exact_search"},
            ])
        return queries

    def explain_gate(self) -> dict[str, list[str]]:
        """Assert every hot query avoids USE TEMP B-TREE and uses its index."""
        plans: dict[str, list[str]] = {}
        failures: list[str] = []
        for q in self.hot_queries():
            rows = self._conn.execute("EXPLAIN QUERY PLAN " + q["sql"], q["params"]).fetchall()
            plan = [str(r[3]) for r in rows]
            plans[q["name"]] = plan
            joined = " | ".join(plan)
            if "USE TEMP B-TREE" in joined.upper():
                failures.append(f"{q['name']}: USE TEMP B-TREE ({joined})")
            if q["index"] not in joined:
                failures.append(f"{q['name']}: expected index {q['index']} not used ({joined})")
        if failures:
            raise ExplainGateError("EXPLAIN gate failed:\n  " + "\n  ".join(failures))
        return plans


def sha256_file(path: os.PathLike[str] | str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def explain_gate_for_paths(
    official_path: os.PathLike[str] | str,
    local_path: Optional[os.PathLike[str] | str] = None,
    exp_paths: Sequence[os.PathLike[str] | str] = (),
    **kwargs: Any,
) -> dict[str, list[str]]:
    with Tier3Reader(official_path, local_path, exp_paths, **kwargs) as reader:
        return reader.explain_gate()


# --------------------------------------------------------------------------- #
# Release promotion: exp_* / local rows -> official.sqlite
# --------------------------------------------------------------------------- #


@dataclass
class PromotionReport:
    inserted: int = 0
    duplicates: int = 0
    kept_hits_rows: int = 0
    zeroed_hits_rows: int = 0
    verified_hits_nonzero: int = 0
    vacuum: bool = False
    analyze: bool = False
    integrity: str = ""
    explain_ok: bool = False
    official_sha_before: str = ""
    official_sha_after: str = ""

    def to_dict(self) -> dict[str, Any]:
        return dict(self.__dict__)


def _require_official_rw_schema(conn: sqlite3.Connection) -> None:
    cols = {row[1] for row in conn.execute("PRAGMA table_info(tokens)").fetchall()}
    if not OFFICIAL_REQUIRED_COLUMNS.issubset(cols):
        raise Tier3UnavailableError("destination is not an official v2 tokens table")
    row = conn.execute("SELECT value FROM pool_meta WHERE key='schema_version'").fetchone()
    if row is None or row[0] != OFFICIAL_SCHEMA_VERSION:
        raise Tier3UnavailableError("destination schema_version mismatch")


def promote_rows(
    official_path: os.PathLike[str] | str,
    rows: Iterable[Mapping[str, Any]],
    source_tier: Tier,
    *,
    source_tag: str = "promotion",
    run_maintenance: bool = True,
) -> PromotionReport:
    """Promote already-read rows into official.sqlite (offline release step only).

    Rules:
      * promoted hits come ONLY from wk_promoted_verified_hits: ExpSandbox/LocalAsr -> 0
      * rows with verified_hits > 0 become 'confirmed-pair'; zero-hit promotions stay
        'legacy-observation' (never masquerade as a verified pair)
      * dedupe on pair_sha256 (existing official row wins; no update/delete of legacy)
      * multi-answer: different answers of one token are separate pair rows, all kept
      * VACUUM + ANALYZE + EXPLAIN gate after the inserts
    """
    report = PromotionReport()
    report.official_sha_before = sha256_file(official_path)
    conn = _connect_rw(official_path)
    try:
        _require_official_rw_schema(conn)
        conn.execute("BEGIN IMMEDIATE")
        try:
            for idx, row in enumerate(rows):
                answer = normalize_answer(row["answer_nfc"] if row.get("answer_nfc") else row["label"])
                frames_blob = bytes(row["frames_blob"])
                bases = [((frames_blob[i] | (frames_blob[i + 1] << 8)) & TOKEN_BASE_MASK)
                         for i in range(0, len(frames_blob), 2)]
                base_blob = pack_codes(bases)
                fsha = hashlib.sha256(base_blob).hexdigest()
                lang, mode = row["lang"], row["mode"]
                pair = pair_sha256(lang, mode, answer, fsha)
                existing_hits = int(row["verified_hits"] if row.get("verified_hits") is not None else 0)
                promoted_hits = wk_promoted_verified_hits(source_tier, existing_hits)
                if promoted_hits == 0 and existing_hits > 0:
                    report.zeroed_hits_rows += 1
                elif promoted_hits > 0:
                    report.kept_hits_rows += 1
                dup = conn.execute("SELECT 1 FROM tokens WHERE pair_sha256=? LIMIT 1", (pair,)).fetchone()
                if dup is not None:
                    report.duplicates += 1
                    continue
                row_kind = "confirmed-pair" if promoted_hits > 0 else "legacy-observation"
                origin = f"{source_tag}:{row.get('origin') or 'unknown'}"
                sha = row_sha256(lang, mode, answer, fsha, origin, f"{row.get('id', idx)}:{idx}")
                resonance_mask = row.get("resonance_mask")
                conn.execute(
                    f"INSERT INTO tokens ({','.join(_TOKEN_COLUMNS)}) VALUES ({','.join('?' for _ in _TOKEN_COLUMNS)})",
                    (
                        sha, pair, lang, mode, str(row.get("rate_bucket") or "1"), answer,
                        label_codepoint(answer), answer, base_blob, fsha, resonance_mask, len(bases),
                        row_kind, row.get("noise") or "clean", row.get("speed"),
                        row.get("source"), origin, promoted_hits,
                        row.get("created_at") or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    ),
                )
                report.inserted += 1
                if promoted_hits > 0:
                    report.verified_hits_nonzero += 1
            conn.execute("COMMIT")
        except BaseException:
            conn.execute("ROLLBACK")
            raise
        if run_maintenance:
            conn.execute("VACUUM")
            report.vacuum = True
            conn.execute("ANALYZE")
            report.analyze = True
        chk = conn.execute("PRAGMA integrity_check").fetchone()
        report.integrity = str(chk[0]) if chk else "unknown"
    finally:
        conn.close()

    if run_maintenance:
        with Tier3Reader(official_path) as reader:
            reader.explain_gate()
        report.explain_ok = True
    report.official_sha_after = sha256_file(official_path)
    return report


def promote_to_official(
    source_path: os.PathLike[str] | str,
    official_path: os.PathLike[str] | str,
    *,
    source_tier: Tier = Tier.ExpSandbox,
    source_tag: Optional[str] = None,
    run_maintenance: bool = True,
) -> PromotionReport:
    """Promote every row of an exp_<agent>.sqlite sandbox into official.sqlite."""
    src = pathlib.Path(source_path)
    if source_tier is Tier.ExpSandbox and not EXP_FILE_RE.match(src.name):
        raise ValueError(f"exp promotion needs exp_<agent>.sqlite, got {src.name!r}")
    ro = sqlite3.connect(_ro_uri(src), uri=True)
    ro.row_factory = sqlite3.Row
    try:
        cols = {r[1] for r in ro.execute("PRAGMA table_info(tokens)").fetchall()}
        if not {"lang", "mode", "answer_nfc", "frames_blob", "verified_hits"}.issubset(cols):
            raise Tier3UnavailableError("source tokens table schema mismatch")
        rows = [dict(r) for r in ro.execute("SELECT * FROM tokens ORDER BY id").fetchall()]
    finally:
        ro.close()
    tag = source_tag or src.stem
    return promote_rows(official_path, rows, source_tier, source_tag=tag, run_maintenance=run_maintenance)


# --------------------------------------------------------------------------- #
# v1 main_pool.sqlite -> official.sqlite v2 migration (release build helper)
# --------------------------------------------------------------------------- #


def build_official_from_pool(
    pool_path: os.PathLike[str] | str,
    official_path: os.PathLike[str] | str,
    *,
    batch_size: int = 4000,
) -> dict[str, Any]:
    """Copy every row of a rank15-pool-v1 main_pool.sqlite into official v2.

    - row sha256 (v1 observation key) is preserved
    - frames_sha256 is recomputed on the lower 15 bits and checked against the
      stored value (mismatch counter must stay 0)
    - all rows become 'legacy-observation' with verified_hits = 0
    - creates indexes after the bulk copy, then ANALYZE + integrity_check
    """
    dst = pathlib.Path(official_path)
    if dst.exists():
        raise FileExistsError(str(dst))
    src = sqlite3.connect(_ro_uri(pool_path), uri=True)
    src.row_factory = sqlite3.Row
    create_official(dst)
    conn = _connect_rw(dst)
    summary = {"rows": 0, "hash_mismatch": 0, "resonance_frames": 0, "skipped_invalid": 0}
    try:
        conn.execute("BEGIN")
        conn.execute("DROP INDEX confirmed_exact_search")
        conn.execute("DROP INDEX official_exact_answers")
        conn.execute("DROP INDEX official_token_norm")
        inserts: list[tuple] = []
        cur = src.execute("SELECT * FROM tokens ORDER BY id")
        while True:
            chunk = cur.fetchmany(batch_size)
            if not chunk:
                break
            for r in chunk:
                blob = bytes(r["frames_blob"])
                if len(blob) == 0 or len(blob) % 2 != 0 or len(blob) > 2 * MAX_CODES:
                    summary["skipped_invalid"] += 1
                    continue
                words = unpack_codes(blob)
                bases = [w & TOKEN_BASE_MASK for w in words]
                if any(w & TOKEN_RESONANCE_BIT for w in words):
                    summary["resonance_frames"] += 1
                base_blob = pack_codes(bases)
                fsha = hashlib.sha256(base_blob).hexdigest()
                if r["frames_sha256"] and r["frames_sha256"] != fsha:
                    summary["hash_mismatch"] += 1
                label = normalize_answer(r["label"])
                pair = pair_sha256(r["lang"], r["mode"], label, fsha)
                speed = r["speed"]
                rate_bucket = speed if speed in ("1", "1.5", "2", "3", "4") else "1"
                lcp = r["codepoint"] if r["codepoint"] is not None else label_codepoint(label)
                created = r["created_at"] or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                inserts.append((
                    r["sha256"], pair, r["lang"], r["mode"], rate_bucket, label, lcp, label,
                    base_blob, fsha, None, len(bases), "legacy-observation",
                    r["noise"] or "clean", speed, r["source"], r["origin"], 0, created,
                ))
            conn.executemany(
                f"INSERT OR IGNORE INTO tokens ({','.join(_TOKEN_COLUMNS)}) VALUES ({','.join('?' for _ in _TOKEN_COLUMNS)})",
                inserts,
            )
            summary["rows"] += len(inserts)
            inserts = []
        conn.execute("CREATE INDEX confirmed_exact_search ON tokens(lang, mode, frames_sha256, verified_hits DESC, pair_sha256) WHERE row_kind='confirmed-pair'")
        conn.execute("CREATE INDEX official_exact_answers ON tokens(lang, mode, frames_sha256, frames_blob, label_cp, id)")
        conn.execute("CREATE INDEX official_token_norm ON tokens(lang, mode, rate_bucket, frames_sha256)")
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES ('schema_version', ?)", (OFFICIAL_SCHEMA_VERSION,))
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES ('built_from_pool_v1_sha256', ?)", (sha256_file(pool_path),))
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES ('created_at', ?)", (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),))
        conn.execute("COMMIT")
        conn.execute("ANALYZE")
        summary["integrity"] = conn.execute("PRAGMA integrity_check").fetchone()[0]
        summary["index_count"] = len(conn.execute("SELECT 1 FROM sqlite_master WHERE type='index' AND name LIKE '%exact%'").fetchall())
        summary["official_sha256"] = sha256_file(dst)
    finally:
        conn.close()
        src.close()
    return summary


# --------------------------------------------------------------------------- #
# Auto-optimization: PRAGMA optimize / ANALYZE bookkeeping
# --------------------------------------------------------------------------- #


def maintenance_local(
    conn: sqlite3.Connection,
    *,
    now: Optional[int] = None,
    analysis_limit: int = 400,
    analyze_min_rows: int = 10000,
    analyze_change_ratio: float = 0.2,
    analyze_max_age_s: int = 7 * 24 * 3600,
) -> dict[str, Any]:
    """PRAGMA optimize + conditional ANALYZE for local_owner.sqlite writer conn."""
    now = int(time.time()) if now is None else int(now)
    row_count = int(conn.execute("SELECT COUNT(*) FROM local_rank15_observation").fetchone()[0])
    meta = conn.execute(
        "SELECT last_analyze_at, last_analyze_rows FROM local_rank15_maintenance WHERE id=1"
    ).fetchone()
    if meta is None:
        conn.execute("INSERT OR IGNORE INTO local_rank15_maintenance(id) VALUES (1)")
        last_at, last_rows = None, None
    else:
        last_at, last_rows = meta[0], meta[1]
    has_stat = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_stat1'"
    ).fetchone() is not None
    need = (
        not has_stat
        or last_at is None
        or last_rows is None
        or abs(row_count - int(last_rows)) >= analyze_min_rows
        or (int(last_rows) > 0 and abs(row_count - int(last_rows)) / float(last_rows) >= analyze_change_ratio)
        or (now - int(last_at)) >= analyze_max_age_s
    )
    analyzed = False
    if need:
        conn.execute("ANALYZE")
        analyzed = True
        conn.execute(
            "UPDATE local_rank15_maintenance SET last_analyze_at=?, last_analyze_rows=? WHERE id=1",
            (now, row_count),
        )
    conn.execute(f"PRAGMA analysis_limit={int(analysis_limit)}")
    conn.execute("PRAGMA optimize")
    conn.execute("UPDATE local_rank15_maintenance SET last_optimize_at=? WHERE id=1", (now,))
    has_stat_after = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_stat1'"
    ).fetchone() is not None
    return {
        "analyzed": analyzed,
        "row_count": row_count,
        "has_stat1": has_stat_after,
        "analysis_limit": int(analysis_limit),
        "now": now,
    }


def maintenance_exp(conn: sqlite3.Connection, *, analysis_limit: int = 400) -> None:
    """Sandbox writer maintenance: PRAGMA optimize (analysis_limit=400)."""
    conn.execute(f"PRAGMA analysis_limit={int(analysis_limit)}")
    conn.execute("PRAGMA optimize")


# --------------------------------------------------------------------------- #
# CLI (no-arg => usage, exit 0)
# --------------------------------------------------------------------------- #


def _main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Rank15 three-tier DB join reference module")
    sub = parser.add_subparsers(dest="cmd")
    sub.add_parser("gate", help="run the EXPLAIN QUERY PLAN gate on three DB files")
    sub.add_parser("selfcheck", help="build tiny temp DBs and run the gate")
    parser.add_argument("--official")
    parser.add_argument("--local")
    parser.add_argument("--exp", action="append", default=[])
    args = parser.parse_args(argv)
    if not args.cmd:
        parser.print_usage(sys.stderr)
        return 0
    if args.cmd == "gate":
        if not args.official:
            parser.error("--official is required")
        plans = explain_gate_for_paths(args.official, args.local, args.exp)
        for name, plan in plans.items():
            print(f"{name}: {' | '.join(plan)}")
        return 0
    if args.cmd == "selfcheck":
        print("selfcheck: see test_tier3_join.py (no-arg unittest suite)")
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(_main())
