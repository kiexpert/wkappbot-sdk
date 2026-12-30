#!/usr/bin/env python3
"""error_notebook — append-only predicted-vs-corrected notebook for Rank15.

Lives ONLY inside local_owner.sqlite (on-device, WAL, never uploaded).  Pure
standard library; no network import.

Rules (spec supplement v0.2 sec. 6 E1-E4):
  E1  predicted != corrected => new append-only row (never overwrite).
      Same evidence_key replay is ignored (UNIQUE + content comparison).
      Repeated pairs are counted by the error_pattern_stats view.
  E2  error_type auto classification from Hangul choseong/jungseong/jongseong
      (Unicode arithmetic) or edit distance for non-Hangul.
  E3  targeting priority = log(1+count) * recency * severity * (1 - D_norm),
      read from error_pattern_priority view.
  E4  ASR predictions and notebook rows NEVER add verified hits.  Only an
      owner correction / verified receipt evidence row recorded in local_hits
      (evidence_kind IN owner_correction, verified_receipt) adds +1, once per
      unique evidence_key; replay gives 0.

Stdlib only (no numpy, no sqlite close leakage: callers keep one writer conn).
No-arg execution prints usage and exits 0 (CI Script Self-Test safe).
"""
from __future__ import annotations

import argparse
import hashlib
import math
import sqlite3
import sys
import time
from typing import Any, Optional, Sequence

try:  # importable both as package module and as a plain script
    from tier3_join import (
        InvalidSequenceError,
        canonical_frames,
        frames_sha256,
        normalize_answer,
        pack_codes,
        parse_frames,
    )
except ImportError:  # pragma: no cover - direct script execution from another cwd
    import pathlib

    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
    from tier3_join import (  # type: ignore
        InvalidSequenceError,
        canonical_frames,
        frames_sha256,
        normalize_answer,
        pack_codes,
        parse_frames,
    )

ERROR_TYPES = (
    "homophone", "tense_lax", "vowel", "coda", "initial",
    "insertion", "deletion", "oov", "unknown", "other",
)
PREDICTED_SOURCES = ("on_device_asr", "local_rank15")
LABEL_SOURCES = ("owner_correction", "verified_receipt")
HIT_EVIDENCE_KINDS = ("owner_correction", "verified_receipt")
OBSERVATION_SOURCES = ("phone_local_capture", "on_device_asr")
SEVERITY = {
    "coda": 1.0, "vowel": 1.0, "tense_lax": 0.9, "initial": 0.9, "homophone": 0.8,
    "insertion": 0.7, "deletion": 0.7, "oov": 0.6, "unknown": 0.5, "other": 0.5,
}

# Hangul syllable decomposition (Unicode arithmetic)
_SBASE = 0xAC00
_LBASE = 0x1100
_VBASE = 0x1161
_TBASE = 0x11A7
_VCOUNT = 21
_TCOUNT = 28
_NCOUNT = _VCOUNT * _TCOUNT  # 588
_SCOUNT = 19 * _NCOUNT  # 11172

_CHOSEONG = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
_JUNGSEONG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
_JONGSEONG = ["", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ", "ㄾ", "ㄿ",
              "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ"]
_TENSE_PAIRS = {("ㄱ", "ㄲ"), ("ㄷ", "ㄸ"), ("ㅂ", "ㅃ"), ("ㅅ", "ㅆ"), ("ㅈ", "ㅉ")}


class EvidenceConflictError(ValueError):
    """Same evidence_key replayed with different content: requires adjudication."""


def is_hangul_syllable(ch: str) -> bool:
    code = ord(ch)
    return _SBASE <= code < _SBASE + _SCOUNT


def decompose_syllable(ch: str) -> tuple[str, str, str]:
    code = ord(ch) - _SBASE
    cho = _CHOSEONG[code // _NCOUNT]
    jung = _JUNGSEONG[(code % _NCOUNT) // _TCOUNT]
    jong = _JONGSEONG[code % _TCOUNT]
    return cho, jung, jong


def jamo_diff(predicted: str, corrected: str) -> Optional[str]:
    """Return 'initial/vowel/coda' difference description for two single syllables."""
    p, c = normalize_answer(predicted), normalize_answer(corrected)
    if len(p) != 1 or len(c) != 1 or not (is_hangul_syllable(p) and is_hangul_syllable(c)):
        return None
    pc, pv, pt = decompose_syllable(p)
    cc, cv, ct = decompose_syllable(c)
    parts = []
    if pc != cc:
        parts.append(f"initial:{pc}->{cc}")
    if pv != cv:
        parts.append(f"vowel:{pv}->{cv}")
    if pt != ct:
        parts.append(f"coda:{pt or '∅'}->{ct or '∅'}")
    return ";".join(parts) if parts else "same"


def _edit_distance(a: str, b: str) -> int:
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def classify_error_type(predicted: str, corrected: str) -> str:
    """E2 auto classification.

    Korean single syllable:
      initial difference in a tense/lax pair -> tense_lax
      initial difference otherwise          -> initial
      vowel difference                       -> vowel
      coda difference                        -> coda
    Multi-char / non-Hangul: edit distance -> insertion / deletion / other.
    """
    p, c = normalize_answer(predicted), normalize_answer(corrected)
    if p == c:
        return "other"
    if len(p) == 1 and len(c) == 1 and is_hangul_syllable(p) and is_hangul_syllable(c):
        pc, pv, pt = decompose_syllable(p)
        cc, cv, ct = decompose_syllable(c)
        if pt != ct:
            return "coda"
        if pv != cv:
            return "vowel"
        if pc != cc:
            if (pc, cc) in _TENSE_PAIRS or (cc, pc) in _TENSE_PAIRS:
                return "tense_lax"
            return "initial"
        return "other"
    if len(p) == len(c):
        if _edit_distance(p, c) == 1:
            return "other"
        return "other"
    if abs(len(p) - len(c)) == 1 and _edit_distance(p, c) == 1:
        return "insertion" if len(c) > len(p) else "deletion"
    return "other"


def _now() -> int:
    return int(time.time())


def _evidence_digest(value: str | bytes) -> str:
    if isinstance(value, (bytes, bytearray)):
        return hashlib.sha256(bytes(value)).hexdigest()
    return str(value)


def append_error(
    conn: sqlite3.Connection,
    *,
    evidence_key: str,
    predicted_label: str,
    corrected_label: Optional[str] = None,
    error_type: Optional[str] = None,
    predicted_source: str = "on_device_asr",
    label_source: Optional[str] = None,
    frames_blob: Optional[bytes] = None,
    codes: Optional[bytes] = None,
    frames_sha256: Optional[str] = None,
    mode: Optional[str] = None,
    rate_bucket: Optional[str] = None,
    lang: str = "ko",
    session_key: Optional[str] = None,
    created_at: Optional[int] = None,
) -> int:
    """Append one notebook row (append-only; same evidence_key -> 0).

    Returns 1 when a new row is inserted, 0 for an identical replay.
    Never touches local_hits / verified_hits (E4: no automatic hit).
    """
    key = _evidence_digest(evidence_key)
    predicted = normalize_answer(predicted_label)
    corrected = normalize_answer(corrected_label) if corrected_label is not None else None
    if corrected is not None:
        if label_source is None:
            label_source = "owner_correction"
        if label_source not in LABEL_SOURCES:
            raise ValueError(f"invalid label_source: {label_source!r}")
        if predicted == corrected:
            raise ValueError("predicted_label equals corrected_label")
        if error_type is None:
            error_type = classify_error_type(predicted, corrected)
    else:
        label_source = None
        if error_type is None:
            error_type = "unknown"
    if error_type not in ERROR_TYPES:
        raise ValueError(f"invalid error_type: {error_type!r}")
    if predicted_source not in PREDICTED_SOURCES:
        raise ValueError(f"invalid predicted_source: {predicted_source!r}")

    if codes is None and frames_blob is not None:
        bases, _ = parse_frames(frames_blob)
        codes = pack_codes(bases)
    if codes is None:
        raise ValueError("codes or frames_blob is required")
    if len(codes) == 0 or len(codes) % 2 != 0:
        raise InvalidSequenceError("codes must be non-empty u16le bytes")
    if frames_sha256 is None:
        frames_sha256 = hashlib.sha256(bytes(codes)).hexdigest()
    diff = jamo_diff(predicted, corrected) if corrected is not None else None
    resolved = 1 if corrected is not None else 0
    stamp = _now() if created_at is None else int(created_at)

    existing = conn.execute(
        "SELECT frames_sha256, predicted_label, corrected_label, error_type, predicted_source, "
        "label_source, mode, rate_bucket, lang FROM error_notebook WHERE evidence_key=?",
        (key,),
    ).fetchone()
    if existing is not None:
        same = (
            tuple(existing[:9])
            == (frames_sha256, predicted, corrected, error_type, predicted_source,
                label_source, mode, rate_bucket, lang)
        )
        if not same:
            raise EvidenceConflictError("same evidence_key with different notebook content")
        return 0
    conn.execute(
        "INSERT INTO error_notebook (created_at, frames_sha256, codes, predicted_label, "
        "corrected_label, error_type, predicted_source, label_source, mode, rate_bucket, lang, "
        "evidence_key, session_key, resolved, jamo_diff, verified_hits) "
        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)",
        (stamp, frames_sha256, bytes(codes), predicted, corrected, error_type, predicted_source,
         label_source, mode, rate_bucket, lang, key, session_key, resolved, diff),
    )
    return 1


def append_local_observation(
    conn: sqlite3.Connection,
    *,
    evidence_key: str,
    lang: str,
    mode: str,
    frames_blob: bytes,
    source: str,
    asr_answer: Optional[str] = None,
    predicted_label: Optional[str] = None,
    rate_bucket: str = "1",
    span_start: Optional[int] = None,
    span_end: Optional[int] = None,
    created_at: Optional[int] = None,
) -> int:
    """Store a local capture / on-device ASR observation. verified_hits stays 0."""
    if source not in OBSERVATION_SOURCES:
        raise ValueError(f"invalid observation source: {source!r}")
    bases, _ = parse_frames(frames_blob)
    base_blob = pack_codes(bases)
    fsha = hashlib.sha256(base_blob).hexdigest()
    if source == "on_device_asr":
        if not asr_answer:
            raise ValueError("on_device_asr needs asr_answer")
        asr_answer = normalize_answer(asr_answer)
    else:
        asr_answer = None
    key = _evidence_digest(evidence_key)
    cur = conn.execute(
        "INSERT OR IGNORE INTO local_observations (evidence_key, lang, mode, rate_bucket, "
        "frames_sha256, frames_blob, code_count, source, asr_answer, predicted_label, "
        "verified_hits, span_start, span_end, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,0,?,?,?)",
        (key, lang, mode, str(rate_bucket), fsha, base_blob, len(bases), source,
         asr_answer, predicted_label, span_start, span_end, _now() if created_at is None else int(created_at)),
    )
    return int(cur.rowcount)


def record_local_hit(
    conn: sqlite3.Connection,
    *,
    evidence_key: str,
    lang: str,
    mode: str,
    frames_sha256: str,
    answer: str,
    evidence_kind: str,
    created_at: Optional[int] = None,
) -> int:
    """Record an independent verified hit evidence (owner correction / receipt only).

    Returns 1 for a new independent evidence (=> +1 hit), 0 for a replay of the
    same evidence_key.  ASR predictions / notebook rows cannot call this
    (evidence_kind CHECK + Python validation).
    """
    if evidence_kind not in HIT_EVIDENCE_KINDS:
        raise ValueError(f"hit evidence must be one of {HIT_EVIDENCE_KINDS}, got {evidence_kind!r}")
    key = _evidence_digest(evidence_key)
    ans = normalize_answer(answer)
    existing = conn.execute(
        "SELECT lang, mode, frames_sha256, answer, evidence_kind FROM local_hits WHERE evidence_key=?",
        (key,),
    ).fetchone()
    if existing is not None:
        if tuple(existing) != (lang, mode, frames_sha256, ans, evidence_kind):
            raise EvidenceConflictError("same evidence_key with different hit content")
        return 0
    conn.execute(
        "INSERT INTO local_hits (evidence_key, lang, mode, frames_sha256, answer, evidence_kind, created_at) "
        "VALUES (?,?,?,?,?,?,?)",
        (key, lang, mode, frames_sha256, ans, evidence_kind,
         _now() if created_at is None else int(created_at)),
    )
    return 1


def error_pattern_stats(conn: sqlite3.Connection) -> list[sqlite3.Row]:
    """Repeated-error counts from the aggregate view (sorted in Python, no SQL sort)."""
    rows = conn.execute(
        "SELECT frames_sha256, predicted_label, corrected_label, error_type, count, last_seen_at "
        "FROM error_pattern_priority"
    ).fetchall()
    return sorted(rows, key=lambda r: (-int(r["count"]), -int(r["last_seen_at"])))


def priority_value(
    count: int,
    last_seen_at: int,
    error_type: str,
    *,
    now: int,
    half_life_s: float = 7 * 24 * 3600,
    distance_norm: float = 0.0,
) -> float:
    """E3: log(1+count) * recency * severity * (1 - D_norm)."""
    age = max(0.0, float(now - last_seen_at))
    recency = 2.0 ** (-age / float(half_life_s)) if half_life_s > 0 else 1.0
    severity = SEVERITY.get(error_type, 0.5)
    d = min(max(float(distance_norm), 0.0), 1.0)
    return math.log1p(max(0, int(count))) * recency * severity * (1.0 - d)


def rank_error_targets(
    conn: sqlite3.Connection,
    *,
    now: Optional[int] = None,
    half_life_s: float = 7 * 24 * 3600,
    distance_norm_by_frames: Optional[dict[str, float]] = None,
) -> list[dict[str, Any]]:
    """Targeting priority queue (owner correction / local TTS / verification prompts).

    Only aggregates (frames hash, labels, error_type, count, priority) leave this
    function; raw labels stay in the local database.
    """
    now_i = _now() if now is None else int(now)
    dist_map = distance_norm_by_frames or {}
    out: list[dict[str, Any]] = []
    for row in conn.execute(
        "SELECT frames_sha256, predicted_label, corrected_label, error_type, count, last_seen_at, severity "
        "FROM error_pattern_priority"
    ).fetchall():
        d = dist_map.get(row["frames_sha256"], 0.0)
        prio = priority_value(int(row["count"]), int(row["last_seen_at"]), row["error_type"],
                              now=now_i, half_life_s=half_life_s, distance_norm=d)
        out.append({
            "frames_sha256": row["frames_sha256"],
            "predicted_label": row["predicted_label"],
            "corrected_label": row["corrected_label"],
            "error_type": row["error_type"],
            "count": int(row["count"]),
            "last_seen_at": int(row["last_seen_at"]),
            "severity": float(row["severity"]),
            "distance_norm": float(d),
            "priority": prio,
        })
    out.sort(key=lambda r: (-r["priority"], r["frames_sha256"], r["predicted_label"]))
    return out


def _main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Rank15 error notebook (local_owner only)")
    parser.parse_args(argv)
    parser.print_usage(sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(_main())
