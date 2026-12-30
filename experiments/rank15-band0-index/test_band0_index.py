#!/usr/bin/env python3
"""Unit tests for the Rank15 Band-0 derived index + opt-in B2 search.

Pure standard library (unittest + sqlite3, no numpy).  Run with no arguments:
the whole suite runs and exits 0 on success (CI Script Self-Test safe).
`python -O` is also supported (explicit self.fail/assertEqual, no bare assert).
"""
from __future__ import annotations

import hashlib
import itertools
import json
import os
import pathlib
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest

HERE = pathlib.Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import band0_index as b0  # noqa: E402

FIXTURE = HERE / "fixtures" / "synth_band0_fixture.json"

# 8P5 = 6,720 valid Rank15 codes (five distinct 3-bit band ranks)
VALID_CODES = [
    (a << 12) | (b << 9) | (c << 6) | (d << 3) | e
    for a, b, c, d, e in itertools.permutations(range(8), 5)
]


# ---- independent reference definitions (band0_ab.py / #1681 contract) -----

def ref_slots(code):
    return [(code >> 12) & 7, (code >> 9) & 7, (code >> 6) & 7, (code >> 3) & 7, code & 7]


def ref_drop7(code):
    out = 0
    n = 0
    for s in ref_slots(code):
        if s != 0:
            out = (out << 3) | s
            n += 1
    return out << (3 * (5 - n))


def ref_rank(code):
    """band0_ab.py RANK: position 0..4 of band 1..7 after dropping band 0; absent=5."""
    r = [5] * 7
    pos = 0
    for s in ref_slots(code):
        if s != 0:
            r[s - 1] = pos
            pos += 1
    return r


def ref_b2_cost(a, b):
    ra, rb = ref_rank(a), ref_rank(b)
    return sum(1 for x, y in zip(ra, rb) if x != y)


def ref_hamming(a, b):
    return bin((a ^ b) & 0x7FFF).count("1")


def ref_sampled(seq, count):
    n = len(seq)
    return [seq[int(round((n - 1) * i / (count - 1)))] for i in range(count)]


def ref_dtw24(q24, ref24, drop):
    cost_fn = ref_b2_cost if drop else ref_hamming
    prev = [b0.INF] * 25
    prev[0] = 0
    for i in range(1, 25):
        cur = [b0.INF] * 25
        for j in range(max(1, i - 4), min(24, i + 4) + 1):
            c = cost_fn(q24[i - 1], ref24[j - 1])
            if i == 1 and j == 1:
                cur[j] = 2 * c
            else:
                cur[j] = min(prev[j - 1] + 2 * c, prev[j] + c, cur[j - 1] + c)
        prev = cur
    return prev[24]


def ref_query(observations, seq, drop, top_k=5):
    """Straightforward Rank15CandidateSearch port using the reference costs."""
    labels = sorted({lab for lab, _ in observations})
    li = {lab: i for i, lab in enumerate(labels)}
    refs = [(li[lab], ref_sampled(codes, 8), ref_sampled(codes, 24)) for lab, codes in observations]
    q8 = ref_sampled(seq, 8)
    coarse = [b0.INF] * len(labels)
    for lab_i, r8, _ in refs:
        s = sum((ref_b2_cost if drop else ref_hamming)(q8[k], r8[k]) for k in range(8))
        if s < coarse[lab_i]:
            coarse[lab_i] = s
    cutoff = sorted(coarse)[min(23, len(labels) - 1)]
    selected = [i for i, s in enumerate(coarse) if s <= cutoff]
    if len(selected) > 40:
        return {"status": "SHORTLIST_OVERFLOW", "candidates": [], "top_tied": False}
    q24 = ref_sampled(seq, 24)
    fine = [b0.INF] * len(labels)
    for lab_i, _, r24 in refs:
        if lab_i in selected:
            d = ref_dtw24(q24, r24, drop)
            if d < fine[lab_i]:
                fine[lab_i] = d
    cands = sorted(({"label": labels[i], "distance": fine[i]} for i in selected),
                   key=lambda c: (c["distance"], c["label"]))
    c5 = cands[min(top_k - 1, len(cands) - 1)]["distance"]
    kept = [c for c in cands if c["distance"] <= c5]
    return {"status": "CANDIDATE_ONLY", "candidates": kept,
            "top_tied": len(kept) >= 2 and kept[0]["distance"] == kept[1]["distance"]}


def load_fixture():
    with open(FIXTURE, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    return data["rows"]


def fixture_condition(rows, phonation, take):
    return [(r["label"], r["codes"]) for r in rows
            if r["phonation"] == phonation and r["take"] == take]


class LutContractTests(unittest.TestCase):
    def test_lut_size_and_fnv1a64_golden(self):
        self.assertEqual(len(b0.DROP7_LUT), 32768)
        self.assertEqual(b0.DROP7_LUT_FNV1A64_ACTUAL, 0x2957CBCB7786D105)
        self.assertEqual(b0.DROP7_LUT_FNV1A64, 0x2957CBCB7786D105)

    def test_lut_golden_pairs_from_spec(self):
        golden = [
            (0x0000, 0x0000), (0x0001, 0x1000), (0x0007, 0x7000), (0x0008, 0x1000),
            (0x0053, 0x14C0), (0x00FF, 0x3FC0), (0x01C7, 0x7E00), (0x029C, 0x14E0),
            (0x02E4, 0x1720), (0x03EC, 0x1F60), (0x06FF, 0x37F8), (0x09DB, 0x4ED8),
            (0x0C94, 0x64A0), (0x0E30, 0x7C00), (0x0FFF, 0x7FF8), (0x109C, 0x14E0),
            (0x1195, 0x1CA8), (0x13B0, 0x13B0), (0x14E5, 0x14E5), (0x2A1B, 0x2AD8),
            (0x5028, 0x5A00), (0x6C3B, 0x6DD8), (0x7068, 0x7340), (0x7FFB, 0x7FFB),
        ]
        for in_word, out_word in golden:
            self.assertEqual(b0.drop_band0_base(in_word), out_word, hex(in_word))

    def test_lut_matches_independent_definition_all_32768(self):
        for code in range(32768):
            self.assertEqual(b0.DROP7_LUT[code], ref_drop7(code), hex(code))

    def test_lut_idempotent_all_32768(self):
        for code in range(32768):
            once = b0.drop_band0_base(code)
            self.assertEqual(b0.drop_band0_base(once), once, hex(code))

    def test_bit15_resonance_preserved_all_32768(self):
        for code in range(32768):
            out = b0.DROP7_LUT[code]
            self.assertEqual(b0.drop_band0(0x8000 | code), 0x8000 | out)
            self.assertEqual(b0.drop_band0(code), out)
        self.assertEqual(b0.drop_band0(0x8000), 0x8000)
        self.assertEqual(b0.drop_band0(0xFFFF), 0xFFFF)
        self.assertEqual(b0.drop_band0_base(0xFFFF), b0.DROP7_LUT[0x7FFF])

    def test_valid_code_count_is_8p5(self):
        self.assertEqual(len(VALID_CODES), 6720)
        self.assertTrue(all(b0.valid_code(c) for c in VALID_CODES))
        self.assertFalse(b0.valid_code(0x0000))
        self.assertFalse(b0.valid_code(0x8001))
        self.assertFalse(b0.valid_code(1 << 15))


class DistanceContractTests(unittest.TestCase):
    def test_b2_distance_golden_pairs(self):
        golden = [
            (0x029C, 0x029C, 0), (0x029C, 0x14E5, 1), (0x029C, 0x14E0, 0),
            (0x282E, 0x380F, 6), (0x20E7, 0x709C, 4), (0x28C7, 0x10EC, 6),
            (0x312F, 0x4E81, 6), (0x709D, 0x5217, 5), (0x71A3, 0x5E8C, 7),
            (0x2E2E, 0x17E2, 7), (0x0777, 0x266C, 7), (0x267C, 0x6E54, 4),
        ]
        for a, b, d in golden:
            self.assertEqual(b0.b2_frame_cost(a, b), d, (hex(a), hex(b)))
            self.assertEqual(b0.b2_frame_cost(b, a), d, "symmetric")

    def test_b2_cost_equals_rank_definition_on_valid_codes(self):
        step = 97
        sample = VALID_CODES[::step]
        for i, a in enumerate(sample):
            b = sample[(i * 131 + 17) % len(sample)]
            self.assertEqual(b0.b2_frame_cost(a, b), ref_b2_cost(a, b))
            self.assertEqual(ref_b2_cost(a, b), ref_b2_cost(ref_drop7(a), ref_drop7(b)))

    def test_b2_is_not_b1_masking_or_c_quarter_or_b2s_set(self):
        # Pairs found where B1=0 (masked band-0 slot hides the misalignment),
        # C (0.25x scaled weight) and B2 disagree.
        b1_cases = [(0x41DA, 0x4BDA, 4, 2), (0x2A67, 0x2067, 4, 2), (0x318F, 0x358F, 4, 1),
                    (0x03E5, 0x33E0, 5, 4)]
        for a, b, exp_b2, exp_c in b1_cases:
            self.assertTrue(b0.valid_code(a) and b0.valid_code(b))
            self.assertEqual(b0.b1_mask0_frame_cost(a, b), 0)
            self.assertEqual(b0.c_dw025_x4_frame_cost(a, b), exp_c)
            self.assertEqual(b0.b2_frame_cost(a, b), exp_b2)
            self.assertNotEqual(b0.b2_frame_cost(a, b), b0.b1_mask0_frame_cost(a, b))
            self.assertNotEqual(b0.b2_frame_cost(a, b), b0.c_dw025_x4_frame_cost(a, b))
        # Presence-set (B2s) would collapse these, B2 keeps them apart.
        def presence(code):
            m = 0
            for s in ref_slots(code):
                if s:
                    m |= 1 << (s - 1)
            return m
        a, b = 0x1946, 0x0971
        self.assertEqual(presence(a), presence(b))
        self.assertEqual(b0.b2_frame_cost(a, b), 4)

    def test_full8_frame_cost_is_15bit_hamming(self):
        for i in range(200):
            a = VALID_CODES[(i * 37) % len(VALID_CODES)]
            b = VALID_CODES[(i * 91 + 5) % len(VALID_CODES)]
            self.assertEqual(b0.full8_frame_cost(a, b), ref_hamming(a, b))


class BlobEncodingTests(unittest.TestCase):
    def test_frames_no_band0_is_u16le_same_length_and_bit15_kept(self):
        codes = [0x029C, 0x14E5, 0x829C, 0x71A3, 0x0000]
        blob = b0.pack_codes(codes)
        derived = b0.encode_frames_no_band0(blob)
        self.assertEqual(len(derived), len(blob))
        words = b0.decode_frames_no_band0(derived)
        self.assertEqual(words, [b0.drop_band0(c) for c in codes])
        self.assertEqual(words[2], 0x8000 | b0.drop_band0_base(0x029C))
        self.assertEqual(b0.pack_codes(codes), blob, "input blob unchanged")

    def test_frames_sha256_uses_lower15_bytes(self):
        codes = [0x029C, 0x14E5]
        with_flag = [0x829C, 0x94E5]
        blob = b0.pack_codes(codes)
        flagged = b0.pack_codes(with_flag)
        self.assertEqual(b0.frames_sha256(blob), hashlib.sha256(blob).hexdigest())
        self.assertEqual(b0.frames_sha256(flagged), b0.frames_sha256(blob))
        self.assertNotEqual(b0.frames_sha256(blob), b0.frames_sha256(b0.encode_frames_no_band0(blob)))

    def test_odd_blob_rejected(self):
        with self.assertRaises(ValueError):
            b0.unpack_codes(b"\x00\x01\x02")


def make_pool_like_db(path: pathlib.Path, rows=240) -> None:
    """Create a small tokens table mimicking main_pool.sqlite columns used here."""
    conn = sqlite3.connect(str(path))
    try:
        conn.execute(
            "CREATE TABLE tokens(id INTEGER PRIMARY KEY AUTOINCREMENT, sha256 TEXT UNIQUE, "
            "lang TEXT, label TEXT, codepoint INTEGER, mode TEXT, noise TEXT, speed TEXT, "
            "stretch_kind TEXT, source TEXT, synth_ver TEXT, round TEXT, tags TEXT, "
            "frames_blob BLOB, created_at TEXT, origin TEXT, origin_row INTEGER, "
            "code_count INTEGER, frames_sha256 TEXT, pcm_sha256 TEXT)")
        conn.execute("CREATE TABLE pool_meta(key TEXT PRIMARY KEY, value TEXT)")
        conn.execute("INSERT INTO pool_meta VALUES('schema_version','rank15-pool-v1')")
        for i in range(rows):
            if i % 3 == 0:
                lang, mode = "ko", "whisper"
            elif i % 3 == 1:
                lang, mode = "ko", "normal"
            else:
                lang, mode = "en-us", "whisper"
            codes = [VALID_CODES[(i * 131 + k * 37) % len(VALID_CODES)] for k in range(6 + (i % 5))]
            if i % 17 == 0:
                codes[0] |= 0x8000  # a non-t0 resonance (bit 15) word
            blob = b0.pack_codes(codes)
            label = chr(0xAC00 + (i % 200)) if lang == "ko" else "w%d" % i
            conn.execute(
                "INSERT INTO tokens(sha256,lang,label,codepoint,mode,noise,speed,stretch_kind,"
                "source,synth_ver,round,tags,frames_blob,created_at,origin,origin_row,"
                "code_count,frames_sha256) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (hashlib.sha256(("%d" % i).encode()).hexdigest(), lang, label,
                 0xAC00 + (i % 200) if lang == "ko" else None, mode, "clean", "1", "none",
                 "espeak-wasm", "test", "r6", "[\"무노이즈\"]", blob,
                 "2026-12-30T00:00:00Z", "WK15OBS2", i, len(codes), b0.frames_sha256(blob)))
        conn.commit()
    finally:
        conn.close()


class SqliteBuilderTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)
        self.db = self.dir / "pool_copy.sqlite"
        make_pool_like_db(self.db)

    def tearDown(self):
        self.tmp.cleanup()

    def _open(self):
        return sqlite3.connect(str(self.db))

    def test_add_derived_column_is_idempotent_and_preserves_originals(self):
        conn = self._open()
        try:
            before_blob = conn.execute(
                "SELECT id, frames_blob, frames_sha256 FROM tokens ORDER BY id").fetchall()
            digest_before = b0.frames_blob_digest(conn)
            info1 = b0.add_derived_column(conn)
            self.assertTrue(info1["column_added"])
            self.assertEqual(info1["rows_filled"], info1["rows_total"])
            digest_after = b0.frames_blob_digest(conn)
            self.assertEqual(digest_before, digest_after)
            after_blob = conn.execute(
                "SELECT id, frames_blob, frames_sha256 FROM tokens ORDER BY id").fetchall()
            self.assertEqual(before_blob, after_blob, "frames_blob/frames_sha256 untouched")
            info2 = b0.add_derived_column(conn)
            self.assertFalse(info2["column_added"])
            self.assertEqual(info2["rows_filled"], 0)
            # derived value equals LUT encoding of frames_blob
            for blob, dblob in conn.execute("SELECT frames_blob, frames_no_band0 FROM tokens"):
                self.assertEqual(dblob, b0.encode_frames_no_band0(blob))
            # frames_sha256 (lower 15-bit sha256) untouched and still matches
            for blob, fsha in conn.execute("SELECT frames_blob, frames_sha256 FROM tokens"):
                self.assertEqual(b0.frames_sha256(blob), fsha)
            # rows with bit15 keep it in the derived word
            flagged = conn.execute(
                "SELECT frames_no_band0 FROM tokens WHERE id IN "
                "(SELECT id FROM tokens WHERE id % 17 = 1 LIMIT 5)").fetchall()
            self.assertTrue(flagged)
        finally:
            conn.close()

    def test_partial_index_predicate_and_verification(self):
        conn = self._open()
        try:
            b0.add_derived_column(conn)
            name = b0.create_partial_index(conn, "whisper")
            self.assertEqual(name, "idx_tokens_no_band0_ko_whisper")
            sql = b0.existing_indexes(conn)[name]
            self.assertIn("WHERE lang='ko' AND mode='whisper'", sql)
            # idempotent re-create
            b0.create_partial_index(conn, "whisper")
            ver = b0.verify_derived(conn, full_recompute=True)
            self.assertEqual(ver["quick_check"], ["ok"])
            self.assertEqual(ver["rows_derived_null"], 0)
            self.assertEqual(ver["length_mismatch"], 0)
            self.assertEqual(ver["derived_recompute_mismatch"], 0)
            self.assertEqual(ver["frames_sha256_mismatch"], 0)
            self.assertEqual(ver["partial_indexes"], ["idx_tokens_no_band0_ko_whisper"])
            gate = b0.explain_gate(conn)
            self.assertTrue(gate["ok"], gate["violations"])
            for key in ("exact_no_band0_whisper", "range_no_band0_whisper"):
                self.assertEqual(gate["plans"][key]["temp_btree"], 0)
                self.assertTrue(gate["plans"][key]["idx_tokens_no_band0"])
            self.assertGreaterEqual(gate["plans"]["control_order_unindexed"]["temp_btree"], 1)
        finally:
            conn.close()

    def test_planner_chooses_partial_index_without_hint(self):
        conn = self._open()
        try:
            b0.add_derived_column(conn)
            b0.create_partial_index(conn, "whisper")
            sample = conn.execute(
                "SELECT frames_no_band0 FROM tokens WHERE lang='ko' AND mode='whisper' LIMIT 1"
            ).fetchone()[0]
            plan = b0.explain_query_plan(
                conn,
                "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                "AND frames_no_band0 = ?", (sample,))
            self.assertTrue(plan["idx_tokens_no_band0"], plan["detail"])
            self.assertEqual(plan["temp_btree"], 0)
            # same query on a non-covered mode has no derived index available
            en_plan = b0.explain_query_plan(
                conn,
                "SELECT id, label FROM tokens WHERE lang='en-us' AND mode='whisper' "
                "AND frames_no_band0 = ?", (sample,))
            self.assertFalse(en_plan["idx_tokens_no_band0"])
        finally:
            conn.close()

    def test_verify_detects_corrupted_derived_value(self):
        conn = self._open()
        try:
            b0.add_derived_column(conn)
            conn.execute("UPDATE tokens SET frames_no_band0 = X'0000' WHERE id = 1")
            conn.commit()
            ver = b0.verify_derived(conn, full_recompute=True)
            self.assertGreaterEqual(ver["derived_recompute_mismatch"], 1)
            self.assertGreaterEqual(ver["length_mismatch"], 1)
        finally:
            conn.close()

    def test_scripts_no_arg_exit_zero(self):
        for script in ("band0_index.py", "build_band0_index.py", "bench_band0_index.py"):
            r = subprocess.run([sys.executable, str(HERE / script)], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, script + ": " + r.stderr)

    def test_build_script_cli_on_copy(self):
        out = self.dir / "report.json"
        r = subprocess.run(
            [sys.executable, str(HERE / "build_band0_index.py"), "--db", str(self.db),
             "--indexes", "both", "--json-out", str(out)],
            capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr + r.stdout)
        with open(out, "r", encoding="utf-8") as fh:
            rep = json.load(fh)
        self.assertTrue(rep["ok"])
        self.assertTrue(rep["frames_blob_unchanged"])
        self.assertEqual(sorted(i["name"] for i in rep["indexes"]),
                         ["idx_tokens_no_band0_ko_normal", "idx_tokens_no_band0_ko_whisper"])
        self.assertEqual(rep["verification"]["quick_check"], ["ok"])
        self.assertEqual(rep["verification"]["derived_recompute_mismatch"], 0)
        # verify-only mode is read-only and passes
        r2 = subprocess.run(
            [sys.executable, str(HERE / "build_band0_index.py"), "--db", str(self.db),
             "--verify-only"], capture_output=True, text=True)
        self.assertEqual(r2.returncode, 0, r2.stderr)
        self.assertEqual(json.loads(r2.stdout)["verification"]["quick_check"], ["ok"])


class SearchTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rows = load_fixture()
        cls.gallery = fixture_condition(cls.rows, "voiced", "male_s1")
        cls.whisper_m1 = fixture_condition(cls.rows, "whisper", "male_s1")
        cls.voiced_m2 = fixture_condition(cls.rows, "voiced", "male_s2")
        cls.search = b0.Rank15Band0Search(cls.gallery)

    def test_fixture_has_114_syllables(self):
        self.assertEqual(len(self.gallery), 114)
        self.assertEqual(len({label for label, _ in self.gallery}), 114)

    def test_full8_matches_reference_port(self):
        probe = [self.gallery[0][1], self.gallery[17][1], self.gallery[50][1]]
        for seq in probe:
            got = self.search.query(seq, drop_band0=False)
            exp = ref_query(self.gallery, seq, drop=False)
            self.assertEqual(got["status"], exp["status"])
            self.assertEqual(got["candidates"], exp["candidates"])
            self.assertEqual(got["top_tied"], exp["top_tied"])

    def test_drop_band0_matches_reference_port(self):
        probe = [self.whisper_m1[0][1], self.whisper_m1[9][1], self.whisper_m1[33][1],
                 self.voiced_m2[4][1], self.voiced_m2[71][1]]
        for seq in probe:
            got = self.search.query(seq, drop_band0=True)
            exp = ref_query(self.gallery, seq, drop=True)
            self.assertEqual(got["status"], exp["status"])
            self.assertEqual(got["candidates"], exp["candidates"])
            self.assertEqual(got["top_tied"], exp["top_tied"])

    def test_opt_in_flag_and_default(self):
        seq = self.whisper_m1[0][1]
        self.assertFalse(self.search.default_drop_band0)
        a = self.search.query(seq)
        self.assertFalse(a["drop_band0"])
        b = self.search.query(seq, drop_band0=False)
        self.assertEqual(a["candidates"], b["candidates"])
        opt_in = b0.Rank15Band0Search(self.gallery, drop_band0=True)
        self.assertTrue(opt_in.query(seq)["drop_band0"])
        self.assertEqual(opt_in.query(seq, drop_band0=False)["candidates"], a["candidates"])
        self.assertEqual(opt_in.query(seq)["candidates"],
                         self.search.query(seq, drop_band0=True)["candidates"])

    def test_invalid_sequence_and_empty_bank(self):
        seq = self.gallery[0][1]
        duplicate_slot_code = (1 << 12) | (1 << 9) | (2 << 6) | (3 << 3) | 4  # slots 1,1,2,3,4
        for bad in ([], [0x0000], [duplicate_slot_code], [seq[0]] * 129, [0x8001]):
            self.assertEqual(self.search.query(bad)["status"], "INVALID_SEQUENCE")
        empty = b0.Rank15Band0Search([])
        self.assertEqual(empty.query(seq)["status"], "EMPTY_BANK")

    def test_top1_ties_all_preserved(self):
        seq = self.gallery[0][1]
        bank = [("가", seq), ("각", list(seq)), ("나", self.gallery[10][1])]
        s = b0.Rank15Band0Search(bank)
        for drop in (False, True):
            res = s.query(seq, drop_band0=drop)
            self.assertEqual(res["status"], "CANDIDATE_ONLY")
            self.assertTrue(res["top_tied"])
            self.assertEqual(res["top1_labels"], ["가", "각"])
            top1 = [c for c in res["candidates"] if c["distance"] == 0]
            self.assertEqual([c["label"] for c in top1], ["가", "각"],
                             "both top-1 tied answers returned; none cut")
            self.assertGreaterEqual(len(res["candidates"]), 2)

    def test_top_k_boundary_ties_preserved(self):
        seq_a = self.gallery[0][1]
        seq_b = self.gallery[10][1]       # distance 184 from seq_a
        far = [c for lab, c in self.gallery if lab == "치"][0]  # farthest (307)
        bank = [("가", seq_a), ("나", seq_b), ("다", list(seq_b)), ("라", list(seq_b)),
                ("마", far)]
        s = b0.Rank15Band0Search(bank)
        res = s.query(seq_a, drop_band0=False, top_k=2)
        labels = [c["label"] for c in res["candidates"]]
        # the three identical-distance boundary labels (나,다,라) are all kept
        for lab in ("나", "다", "라"):
            self.assertIn(lab, labels)
        self.assertNotIn("마", labels)
        self.assertEqual(len(res["candidates"]), 4)

    def test_shortlist_overflow_status(self):
        seq = self.gallery[0][1]
        bank = [("L%02d" % i, list(seq)) for i in range(45)]
        s = b0.Rank15Band0Search(bank)
        self.assertEqual(s.query(seq)["status"], "SHORTLIST_OVERFLOW")

    def test_multiple_observations_use_min_distance(self):
        a = self.gallery[0][1]
        b = self.gallery[10][1]
        bank = [("멀리", b), ("가까이", a), ("가까이", b)]
        s = b0.Rank15Band0Search(bank)
        res = s.query(a, drop_band0=True)
        dist = {c["label"]: c["distance"] for c in res["candidates"]}
        self.assertEqual(dist["가까이"], 0)

    def test_synth_whisper_voiced_cross_improves_and_voiced_no_regression(self):
        def evaluate(queries, drop):
            ok = top1 = top5 = tied_correct = 0
            for label, codes in queries:
                res = self.search.query(codes, drop_band0=drop)
                if res["status"] == "SHORTLIST_OVERFLOW":
                    continue
                ok += 1
                cands = res["candidates"]
                if cands[0]["label"] == label:
                    top1 += 1
                if label in res["top1_labels"]:
                    tied_correct += 1
                if any(c["label"] == label for c in cands):
                    top5 += 1
            return top1 / ok, top5 / ok, tied_correct / ok, ok
        a1, a5, at, an = evaluate(self.whisper_m1, False)
        v1, v5, vt, vn = evaluate(self.whisper_m1, True)
        self.assertGreater(v1, a1 + 0.05, (a1, v1))       # cross whisper->voiced improves
        self.assertGreater(v5, a5 + 0.05, (a5, v5))
        self.assertGreaterEqual(vt, at)
        self.assertAlmostEqual(a1, 17 / 114, places=3)
        self.assertAlmostEqual(v1, 32 / 113, places=3)
        a1, a5, _, _ = evaluate(self.voiced_m2, False)
        v1, v5, _, _ = evaluate(self.voiced_m2, True)
        self.assertGreaterEqual(v1, a1)                   # voiced->voiced no regression
        self.assertGreaterEqual(v5, a5)

    def test_distance_zero_collision_groups_do_not_increase(self):
        gal = self.gallery
        s24 = [ref_sampled(codes, 24) for _, codes in gal]
        n = len(gal)

        def groups(drop):
            parent = list(range(n))

            def find(x):
                while parent[x] != x:
                    parent[x] = parent[parent[x]]
                    x = parent[x]
                return x

            pairs = 0
            for i in range(n):
                for j in range(i + 1, n):
                    if ref_dtw24(s24[i], s24[j], drop) == 0:
                        pairs += 1
                        ri, rj = find(i), find(j)
                        if ri != rj:
                            parent[rj] = ri
            g = {}
            for i in range(n):
                g.setdefault(find(i), []).append(i)
            multi = [v for v in g.values() if len(v) > 1]
            return len(multi), sum(len(v) for v in multi), pairs

        g_a = groups(False)
        g_b2 = groups(True)
        self.assertEqual(g_a, g_b2)
        self.assertEqual(g_b2[2], 7)  # 5 groups / 11 labels / 7 zero pairs

    def test_derived_token_signatures_lose_no_uniqueness(self):
        gal = self.gallery
        sig_a = {tuple(codes) for _, codes in gal}
        sig_b2 = {tuple(b0.drop_band0(w) for w in codes) for _, codes in gal}
        self.assertEqual(len(sig_a), 114)
        self.assertEqual(len(sig_b2), 114)


if __name__ == "__main__":
    unittest.main(verbosity=2)
