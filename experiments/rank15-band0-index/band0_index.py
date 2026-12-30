#!/usr/bin/env python3
"""Rank15 Band-0 exclusion derived index + opt-in approx search (B2_drop7_rank).

Pure Python standard library only (no numpy, no network imports).

Contract (single source of truth: PR #1681
`experiments/wk-shorthand-cpp/wk_token_spec.hpp`):

  * Rank15 frame word: 16-bit little-endian.
      bits 14..0  base15 (TOKEN_BASE_MASK = 0x7FFF): five 3-bit band ranks
                  (slot k = (word >> (12 - 3*k)) & 7, band 0..7, strongest first).
      bit 15      TOKEN_RESONANCE_BIT = 0x8000 (non-t0 resonance flag).
  * B2_drop7_rank: drop every slot holding band 0, keep the relative order of
    the remaining bands 1..7, left-pack and pad the tail slots with 0.
    `drop_band0_base` is the 32,768-entry LUT; its u16le bytes have FNV-1a 64
    digest 0x2957cbcb7786d105 (bit-for-bit identical to wk_token_spec.hpp).
  * The derived DB column `frames_no_band0` stores the same u16le length as
    `frames_blob` (2 bytes per frame).  The original `frames_blob` and
    `frames_sha256` (sha256 of the lower-15-bit u16le bytes) are NEVER touched.
  * B2 frame distance between two valid frames = number of bands 1..7 whose
    (re-ranked) slot position differs (absent = position 5).  This is computed
    from the LUT output words (`drop_band0_base`), matching `band0_ab.py` RANK
    and `test_wk_token_spec.cpp` b2_distance.
  * Search is the unchanged Rank15CandidateSearch contract (coarse 8-point
    shortlist over labels -> 24-point +-4 symmetric weighted DTW, diagonal 2,
    ins/del 1, shortlist kth label cutoff with overflow guard 40, candidates
    with distance <= cutoff5).  `drop_band0=True` is the opt-in B2 path; the
    default `False` path is the original 8-band Hamming search (unchanged).
    All top-1 / top-K ties are preserved (a single answer is never cut).
"""
from __future__ import annotations

import hashlib
import sqlite3
import struct

# ---- token word contract (#1681 wk_token_spec.hpp) -------------------------
TOKEN_BASE_MASK = 0x7FFF
TOKEN_RESONANCE_BIT = 0x8000
TOKEN_BASE_BITS = 15

# FNV-1a 64 over the 32,768 u16le LUT entries (golden from band0_ab.py).
DROP7_LUT_FNV1A64 = 0x2957CBCB7786D105
FNV1A64_OFFSET = 0xCBF29CE484222325
FNV1A64_PRIME = 0x100000001B3

# ---- DB schema names -------------------------------------------------------
DERIVED_COLUMN = "frames_no_band0"
PARTIAL_INDEXES = {
    "whisper": (
        "idx_tokens_no_band0_ko_whisper",
        "CREATE INDEX IF NOT EXISTS idx_tokens_no_band0_ko_whisper "
        "ON tokens(frames_no_band0) WHERE lang='ko' AND mode='whisper'",
    ),
    "normal": (
        "idx_tokens_no_band0_ko_normal",
        "CREATE INDEX IF NOT EXISTS idx_tokens_no_band0_ko_normal "
        "ON tokens(frames_no_band0) WHERE lang='ko' AND mode='normal'",
    ),
}

# ---- search contract (Rank15CandidateSearch parity) ------------------------
INF = 30000
MAX_SEQUENCE = 128


def _slots(code15: int) -> tuple[int, int, int, int, int]:
    return (
        (code15 >> 12) & 7,
        (code15 >> 9) & 7,
        (code15 >> 6) & 7,
        (code15 >> 3) & 7,
        code15 & 7,
    )


def drop_band0_base(code15: int) -> int:
    """B2_drop7_rank on a 15-bit base word via the 32,768-entry LUT."""
    return DROP7_LUT[code15 & TOKEN_BASE_MASK]


def drop_band0(word: int) -> int:
    """Full 16-bit word form: bit 15 (non-t0 resonance) is preserved."""
    w = word & 0xFFFF
    return (w & TOKEN_RESONANCE_BIT) | DROP7_LUT[w & TOKEN_BASE_MASK]


def _fnv1a64_u16le(values) -> int:
    h = FNV1A64_OFFSET
    for v in values:
        h ^= v & 0xFF
        h = (h * FNV1A64_PRIME) & 0xFFFFFFFFFFFFFFFF
        h ^= (v >> 8) & 0xFF
        h = (h * FNV1A64_PRIME) & 0xFFFFFFFFFFFFFFFF
    return h


def _build_drop7_lut() -> tuple[int, ...]:
    out = [0] * 32768
    for code in range(32768):
        packed = 0
        count = 0
        for b in _slots(code):
            if b != 0:
                packed = (packed << 3) | b
                count += 1
        out[code] = packed << (3 * (5 - count))
    return tuple(out)


# Eager, deterministic module-level LUT (32,768 entries, read-only tuple).
DROP7_LUT: tuple[int, ...] = _build_drop7_lut()
DROP7_LUT_FNV1A64_ACTUAL = _fnv1a64_u16le(DROP7_LUT)


def _rankpack_from_drop7(encoded15: int) -> int:
    """Pack the post-Band-0 slot position of bands 1..7 into 7 nibbles.

    Band b (1..7) position 0..4 when present in the left-packed LUT word, 5
    when absent.  Nibble b-1 at bits 4*(b-1).
    """
    pos = [5] * 7
    k = 0
    for s in _slots(encoded15):
        if s != 0:
            pos[s - 1] = k
            k += 1
    pack = 0
    for i, p in enumerate(pos):
        pack |= p << (4 * i)
    return pack


def _build_rankpacks() -> tuple[int, ...]:
    # Built from the LUT output words, not from the raw slots: the search path
    # consumes drop_band0_base() output directly.
    return tuple(_rankpack_from_drop7(DROP7_LUT[c]) for c in range(32768))


DROP7_RANKPACK: tuple[int, ...] = _build_rankpacks()

_POPCOUNT = tuple(i.bit_count() for i in range(32768))


def b2_frame_cost(a: int, b: int) -> int:
    """B2_drop7_rank frame cost from LUT outputs: bands 1..7 position differs."""
    x = DROP7_RANKPACK[a & TOKEN_BASE_MASK] ^ DROP7_RANKPACK[b & TOKEN_BASE_MASK]
    return (((x | (x >> 1) | (x >> 2) | (x >> 3)) & 0x1111111)).bit_count()


def full8_frame_cost(a: int, b: int) -> int:
    """Original 8-band Rank15 frame cost: 15-bit Hamming distance."""
    return _POPCOUNT[(a ^ b) & TOKEN_BASE_MASK]


def b1_mask0_frame_cost(a: int, b: int) -> int:
    """Rejected variant B1 (slot masking) - kept only to show B2 differs."""
    cost = 0
    for x, y in zip(_slots(a & TOKEN_BASE_MASK), _slots(b & TOKEN_BASE_MASK)):
        if x != 0 and y != 0:
            cost += (x ^ y).bit_count()
    return cost


def c_dw025_x4_frame_cost(a: int, b: int) -> int:
    """Rejected variant C (0.25x band-0 weight, x4 integer scale) - contrast."""
    cost = 0
    for x, y in zip(_slots(a & TOKEN_BASE_MASK), _slots(b & TOKEN_BASE_MASK)):
        w = 1 if (x == 0 or y == 0) else 4
        cost += w * (x ^ y).bit_count()
    return cost


def valid_code(code: int) -> bool:
    """Rank15 validity: 0..32767 and five distinct 3-bit band ranks."""
    if not 0 <= code <= 32767:
        return False
    seen = 0
    for shift in (12, 9, 6, 3, 0):
        bit = 1 << ((code >> shift) & 7)
        if seen & bit:
            return False
        seen |= bit
    return True


def valid_sequence(codes) -> bool:
    return 1 <= len(codes) <= MAX_SEQUENCE and all(valid_code(c) for c in codes)


# ---- frame blob helpers ----------------------------------------------------

def pack_codes(codes) -> bytes:
    return struct.pack("<" + "H" * len(codes), *codes)


def unpack_codes(blob: bytes) -> list[int]:
    if len(blob) % 2:
        raise ValueError("odd rank15 blob length")
    return list(struct.unpack("<" + "H" * (len(blob) // 2), blob))


def blob_lower15(blob: bytes) -> bytes:
    """u16le bytes with bit 15 cleared (the frames_sha256 canonical bytes)."""
    words = unpack_codes(blob)
    return pack_codes([w & TOKEN_BASE_MASK for w in words])


def frames_sha256(blob: bytes) -> str:
    """frames_sha256 = sha256 of the lower-15-bit u16le bytes."""
    return hashlib.sha256(blob_lower15(blob)).hexdigest()


def encode_frames_no_band0(frames_blob: bytes) -> bytes:
    """Derived `frames_no_band0`: LUT each u16le word, same length, bit15 kept."""
    return pack_codes([drop_band0(w) for w in unpack_codes(frames_blob)])


def decode_frames_no_band0(derived_blob: bytes) -> list[int]:
    return unpack_codes(derived_blob)


# ---- SQLite builder / verifier --------------------------------------------

def table_columns(conn: sqlite3.Connection, table: str = "tokens") -> dict[str, dict]:
    return {row[1]: {"type": row[2], "notnull": row[3], "pk": row[5]}
            for row in conn.execute("PRAGMA table_info(%s)" % table)}


def has_derived_column(conn: sqlite3.Connection, table: str = "tokens") -> bool:
    return DERIVED_COLUMN in table_columns(conn, table)


def add_derived_column(conn: sqlite3.Connection, table: str = "tokens",
                       batch_size: int = 2000) -> dict:
    """Add and fill `frames_no_band0` without touching frames_blob/frames_sha256.

    Idempotent: existing non-NULL derived values are not rewritten.  Returns
    timing and row counts.
    """
    import time
    info = {"column_added": False, "rows_filled": 0, "rows_total": 0, "elapsed_s": 0.0}
    t0 = time.perf_counter()
    if not has_derived_column(conn, table):
        conn.execute("ALTER TABLE %s ADD COLUMN %s BLOB" % (table, DERIVED_COLUMN))
        info["column_added"] = True
    cur = conn.execute(
        "SELECT id, frames_blob FROM %s WHERE %s IS NULL ORDER BY id" % (table, DERIVED_COLUMN))
    batch = []
    for row_id, blob in cur.fetchall():
        if blob is None:
            raise ValueError("row %d has NULL frames_blob" % row_id)
        batch.append((encode_frames_no_band0(blob), row_id))
        if len(batch) >= batch_size:
            conn.executemany(
                "UPDATE %s SET %s = ? WHERE id = ?" % (table, DERIVED_COLUMN), batch)
            info["rows_filled"] += len(batch)
            batch = []
    if batch:
        conn.executemany(
            "UPDATE %s SET %s = ? WHERE id = ?" % (table, DERIVED_COLUMN), batch)
        info["rows_filled"] += len(batch)
    conn.commit()
    info["rows_total"] = conn.execute("SELECT count(*) FROM %s" % table).fetchone()[0]
    info["elapsed_s"] = round(time.perf_counter() - t0, 4)
    return info


def create_partial_index(conn: sqlite3.Connection, which: str = "whisper") -> str:
    """Create one partial derived index (`whisper`, `normal`).  Idempotent."""
    if which not in PARTIAL_INDEXES:
        raise ValueError("unknown partial index %r (choices: %s)" % (which, sorted(PARTIAL_INDEXES)))
    name, ddl = PARTIAL_INDEXES[which]
    conn.execute(ddl)
    conn.commit()
    return name


def drop_partial_index(conn: sqlite3.Connection, which: str) -> None:
    name, _ = PARTIAL_INDEXES[which]
    conn.execute("DROP INDEX IF EXISTS %s" % name)
    conn.commit()


def existing_indexes(conn: sqlite3.Connection) -> dict[str, str]:
    out = {}
    for row in conn.execute(
            "SELECT name, sql FROM sqlite_master WHERE type='index' AND tbl_name='tokens'"):
        out[row[0]] = row[1] or ""
    return out


def frames_blob_digest(conn: sqlite3.Connection, table: str = "tokens") -> str:
    """Stable digest over (id, frames_blob, frames_sha256) of every row."""
    h = hashlib.sha256()
    for row_id, blob, fsha in conn.execute(
            "SELECT id, frames_blob, frames_sha256 FROM %s ORDER BY id" % table):
        h.update(struct.pack("<I", row_id))
        h.update(struct.pack("<I", len(blob) if blob is not None else 0))
        if blob is not None:
            h.update(blob)
        h.update((fsha or "").encode("utf-8"))
        h.update(b"\x1f")
    return h.hexdigest()


def verify_derived(conn: sqlite3.Connection, table: str = "tokens",
                   full_recompute: bool = True) -> dict:
    """Verify quick_check, derived lengths, LUT recompute, and frames_sha256.

    frames_sha256 itself is only compared against sha256(lower15(frames_blob));
    nothing here writes to the database.
    """
    rep: dict = {}
    rep["quick_check"] = [r[0] for r in conn.execute("PRAGMA quick_check")]
    rep["rows_total"] = conn.execute("SELECT count(*) FROM %s" % table).fetchone()[0]
    rep["rows_ko_whisper"] = conn.execute(
        "SELECT count(*) FROM %s WHERE lang='ko' AND mode='whisper'" % table).fetchone()[0]
    rep["rows_ko_normal"] = conn.execute(
        "SELECT count(*) FROM %s WHERE lang='ko' AND mode='normal'" % table).fetchone()[0]
    rep["derived_present"] = has_derived_column(conn, table)
    if not rep["derived_present"]:
        return rep
    rep["rows_derived_null"] = conn.execute(
        "SELECT count(*) FROM %s WHERE %s IS NULL" % (table, DERIVED_COLUMN)).fetchone()[0]
    rep["length_mismatch"] = conn.execute(
        "SELECT count(*) FROM %s WHERE %s IS NOT NULL AND "
        "length(%s) != length(frames_blob)" % (table, DERIVED_COLUMN, DERIVED_COLUMN)).fetchone()[0]
    frames_sha_mismatch = 0
    frames_total = 0
    recomputed_mismatch = 0
    if full_recompute:
        for blob, dblob, fsha in conn.execute(
                "SELECT frames_blob, %s, frames_sha256 FROM %s ORDER BY id" % (DERIVED_COLUMN, table)):
            words = unpack_codes(blob)
            frames_total += len(words)
            if frames_sha256(blob) != fsha:
                frames_sha_mismatch += 1
            expect = pack_codes([drop_band0(w) for w in words])
            if expect != dblob:
                recomputed_mismatch += 1
    rep["frames_total"] = frames_total
    rep["frames_sha256_mismatch"] = frames_sha_mismatch
    rep["derived_recompute_mismatch"] = recomputed_mismatch
    rep["derived_recompute_checked"] = bool(full_recompute)
    rep["partial_indexes"] = sorted(
        n for n in existing_indexes(conn) if n.startswith("idx_tokens_no_band0_"))
    return rep


# ---- EXPLAIN gate ----------------------------------------------------------

EXPLAIN_QUERIES = {
    # Exact lookup of a derived frame sequence in the ko whisper partial index.
    "exact_no_band0_whisper": (
        "SELECT id, label FROM tokens INDEXED BY idx_tokens_no_band0_ko_whisper "
        "WHERE lang='ko' AND mode='whisper' AND frames_no_band0 = ?"
    ),
    # Ordered derived-token scan (prefix/range) without a temp B-tree sort.
    "range_no_band0_whisper": (
        "SELECT frames_no_band0, id FROM tokens INDEXED BY idx_tokens_no_band0_ko_whisper "
        "WHERE lang='ko' AND mode='whisper' AND frames_no_band0 >= ? "
        "ORDER BY frames_no_band0 LIMIT 64"
    ),
    # Control: ordering by an unindexed column forces a temp B-tree sort.
    "control_order_unindexed": (
        "SELECT id FROM tokens INDEXED BY idx_tokens_no_band0_ko_whisper "
        "WHERE lang='ko' AND mode='whisper' ORDER BY frames_sha256 LIMIT 10"
    ),
}


def explain_query_plan(conn: sqlite3.Connection, sql: str, params=()) -> dict:
    rows = conn.execute("EXPLAIN QUERY PLAN " + sql, params).fetchall()
    detail = [str(r[-1]) for r in rows]
    return {
        "sql": sql,
        "detail": detail,
        "temp_btree": sum(1 for d in detail if "USE TEMP B-TREE" in d.upper()),
        "idx_tokens_no_band0": any("idx_tokens_no_band0" in d for d in detail),
        "scan": any(d.upper().startswith("SCAN ") for d in detail),
    }


def explain_gate(conn: sqlite3.Connection) -> dict:
    """Explain the three contract queries and assert the plan invariants.

    Returns {"plans": {...}, "ok": bool, "violations": [...]}.
    """
    sample = conn.execute(
        "SELECT frames_no_band0 FROM tokens WHERE lang='ko' AND mode='whisper' "
        "AND frames_no_band0 IS NOT NULL LIMIT 1").fetchone()
    if sample is None:
        raise ValueError("no ko whisper row with derived frames")
    plans = {}
    for name in ("exact_no_band0_whisper", "range_no_band0_whisper"):
        plans[name] = explain_query_plan(conn, EXPLAIN_QUERIES[name], (sample[0],))
    plans["control_order_unindexed"] = explain_query_plan(conn, EXPLAIN_QUERIES["control_order_unindexed"])
    violations = []
    for name in ("exact_no_band0_whisper", "range_no_band0_whisper"):
        p = plans[name]
        if p["temp_btree"] != 0:
            violations.append("%s: temp B-tree present" % name)
        if not p["idx_tokens_no_band0"]:
            violations.append("%s: partial derived index not used" % name)
    if plans["control_order_unindexed"]["temp_btree"] == 0:
        violations.append("control_order_unindexed: control did not show a temp B-tree")
    return {"plans": plans, "ok": not violations, "violations": violations}


# ---- search (Rank15CandidateSearch parity + opt-in drop_band0) -------------

def sampled(seq, count: int) -> list[int]:
    n = len(seq)
    return [seq[int(round((n - 1) * i / (count - 1)))] for i in range(count)]


def dtw24_distance(q24, ref24, drop_band0_mode: bool = False) -> int:
    """Fixed 24-position +-4 symmetric weighted DTW (diagonal 2, ins/del 1).

    drop_band0_mode=False uses the original 15-bit Hamming frame cost;
    True uses the B2_drop7_rank cost from the LUT rankpacks.
    """
    if drop_band0_mode:
        rp = DROP7_RANKPACK
        rq = [rp[c & TOKEN_BASE_MASK] for c in q24]
        rr = [rp[c & TOKEN_BASE_MASK] for c in ref24]
    else:
        pop = _POPCOUNT
        rq = [c & TOKEN_BASE_MASK for c in q24]
        rr = [c & TOKEN_BASE_MASK for c in ref24]
    prev = [INF] * 25
    prev[0] = 0
    for i in range(1, 25):
        cur = [INF] * 25
        lo = max(1, i - 4)
        hi = min(24, i + 4)
        qi = rq[i - 1]
        for j in range(lo, hi + 1):
            if drop_band0_mode:
                x = qi ^ rr[j - 1]
                cost = ((x | (x >> 1) | (x >> 2) | (x >> 3)) & 0x1111111).bit_count()
            else:
                cost = pop[qi ^ rr[j - 1]]
            if i == 1 and j == 1:
                cur[j] = 2 * cost
            else:
                a = prev[j - 1] + 2 * cost
                b = prev[j] + cost
                c = cur[j - 1] + cost
                if b < a:
                    a = b
                if c < a:
                    a = c
                cur[j] = a
        prev = cur
    return prev[24]


class Rank15Band0Search:
    """Candidate-only Rank15 search with an opt-in B2_drop7_rank path.

    observations: iterable of (label, codes) pairs.  A label may appear more
    than once (multiple observations); the per-label distance is the minimum
    over its observations, exactly like Rank15CandidateSearch.
    """

    SHORTLIST_K = 24
    MAX_SHORTLIST = 40

    def __init__(self, observations, drop_band0: bool = False):
        obs = []
        for label, codes in observations:
            codes = list(codes)
            if not valid_sequence(codes):
                raise ValueError("invalid Rank15 sequence for label %r" % (label,))
            obs.append((label, codes))
        self.labels = sorted({label for label, _ in obs})
        self.label_index = {label: i for i, label in enumerate(self.labels)}
        self.n_labels = len(self.labels)
        self.default_drop_band0 = bool(drop_band0)
        self.obs_label = []
        self.ref8 = []
        self.ref24 = []
        for label, codes in obs:
            li = self.label_index[label]
            s8 = sampled(codes, 8)
            s24 = sampled(codes, 24)
            self.obs_label.append(li)
            self.ref8.append(s8)
            self.ref24.append(s24)
        self._rank8 = None
        self._rank24 = None

    def _ensure_rank(self):
        if self._rank8 is None:
            rp = DROP7_RANKPACK
            self._rank8 = [[rp[c & TOKEN_BASE_MASK] for c in s] for s in self.ref8]
            self._rank24 = [[rp[c & TOKEN_BASE_MASK] for c in s] for s in self.ref24]

    # -- frame cost helpers (query word vs pre-encoded reference word) --
    @staticmethod
    def _drop7_cost(qrp: int, rrp: int) -> int:
        x = qrp ^ rrp
        return (((x | (x >> 1) | (x >> 2) | (x >> 3)) & 0x1111111)).bit_count()

    def _coarse(self, q8, use_drop: bool):
        scores = [INF] * self.n_labels
        if use_drop:
            self._ensure_rank()
            rp = DROP7_RANKPACK
            qr = [rp[c & TOKEN_BASE_MASK] for c in q8]
            mask = 0x1111111
            for oi in range(len(self.ref8)):
                r8 = self._rank8[oi]
                s = 0
                for i in range(8):
                    x = qr[i] ^ r8[i]
                    s += ((x | (x >> 1) | (x >> 2) | (x >> 3)) & mask).bit_count()
                li = self.obs_label[oi]
                if s < scores[li]:
                    scores[li] = s
        else:
            pop = _POPCOUNT
            for oi in range(len(self.ref8)):
                r8 = self.ref8[oi]
                s = 0
                for i in range(8):
                    s += pop[(q8[i] ^ r8[i]) & TOKEN_BASE_MASK]
                li = self.obs_label[oi]
                if s < scores[li]:
                    scores[li] = s
        return scores

    def _dtw(self, q24, use_drop: bool, selected: list[int]) -> list[int]:
        """DTW against the shortlisted labels; returns per-label min distance."""
        selected_set = set(selected)
        fine = [INF] * self.n_labels
        if use_drop:
            self._ensure_rank()
            rp = DROP7_RANKPACK
            qr = [rp[c & TOKEN_BASE_MASK] for c in q24]
            rank24 = self._rank24
        else:
            pop = _POPCOUNT
            qr = [c & TOKEN_BASE_MASK for c in q24]
            rank24 = None
        for oi in range(len(self.obs_label)):
            li = self.obs_label[oi]
            if li not in selected_set:
                continue
            rr = rank24[oi] if use_drop else self.ref24[oi]
            prev = [INF] * 25
            prev[0] = 0
            for i in range(1, 25):
                cur = [INF] * 25
                lo = i - 4 if i > 4 else 1
                hi = i + 4 if i < 20 else 24
                qi = qr[i - 1]
                if use_drop:
                    for j in range(lo, hi + 1):
                        x = qi ^ rr[j - 1]
                        cost = ((x | (x >> 1) | (x >> 2) | (x >> 3)) & 0x1111111).bit_count()
                        if i == 1 and j == 1:
                            cur[j] = 2 * cost
                        else:
                            a = prev[j - 1] + 2 * cost
                            b = prev[j] + cost
                            c = cur[j - 1] + cost
                            if b < a:
                                a = b
                            if c < a:
                                a = c
                            cur[j] = a
                else:
                    for j in range(lo, hi + 1):
                        cost = pop[qi ^ rr[j - 1]]
                        if i == 1 and j == 1:
                            cur[j] = 2 * cost
                        else:
                            a = prev[j - 1] + 2 * cost
                            b = prev[j] + cost
                            c = cur[j - 1] + cost
                            if b < a:
                                a = b
                            if c < a:
                                a = c
                            cur[j] = a
                prev = cur
            d = prev[24]
            if d < fine[li]:
                fine[li] = d
        return fine

    def query(self, sequence, drop_band0: bool | None = None, top_k: int = 5):
        """Return a candidate-only result dict.

        status: CANDIDATE_ONLY | INVALID_SEQUENCE | EMPTY_BANK | SHORTLIST_OVERFLOW
        candidates: list of {"label": str, "distance": int} sorted by
            (distance, label) with all ties up to the top_k boundary kept.
        top_tied: True when the two best candidates share the same distance
            (every tied answer stays in candidates - no single cut).
        """
        if drop_band0 is None:
            drop_band0 = self.default_drop_band0
        seq = list(sequence)
        if not valid_sequence(seq):
            return {"status": "INVALID_SEQUENCE", "candidates": [], "top_tied": False,
                    "drop_band0": drop_band0}
        if self.n_labels == 0:
            return {"status": "EMPTY_BANK", "candidates": [], "top_tied": False,
                    "drop_band0": drop_band0}
        q8 = sampled(seq, 8)
        scores = self._coarse(q8, drop_band0)
        sorted_scores = sorted(scores)
        kth = sorted_scores[min(self.SHORTLIST_K - 1, len(sorted_scores) - 1)]
        selected = [i for i, s in enumerate(scores) if s <= kth]
        if len(selected) > self.MAX_SHORTLIST:
            return {"status": "SHORTLIST_OVERFLOW", "candidates": [], "top_tied": False,
                    "drop_band0": drop_band0, "selected": len(selected)}
        q24 = sampled(seq, 24)
        fine = self._dtw(q24, drop_band0, selected)
        candidates = sorted(
            ({"label": self.labels[i], "distance": fine[i]} for i in selected),
            key=lambda c: (c["distance"], c["label"]))
        cutoff5 = candidates[min(top_k - 1, len(candidates) - 1)]["distance"]
        kept = [c for c in candidates if c["distance"] <= cutoff5]
        top_tied = len(kept) >= 2 and kept[0]["distance"] == kept[1]["distance"]
        return {
            "status": "CANDIDATE_ONLY",
            "candidates": kept,
            "top_tied": top_tied,
            "top1_labels": [c["label"] for c in kept if c["distance"] == kept[0]["distance"]],
            "drop_band0": drop_band0,
        }


if __name__ == "__main__":
    print("rank15-band0-index: library module (B2_drop7_rank LUT FNV-1a 64 0x%016X, %d entries)"
          % (DROP7_LUT_FNV1A64_ACTUAL, len(DROP7_LUT)))
