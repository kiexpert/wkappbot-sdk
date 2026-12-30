#!/usr/bin/env python3
"""Unit tests for the Rank15 three-tier DB join + error_notebook reference module.

Pure standard library (unittest + sqlite3).  Run with no arguments: the whole
suite runs and exits 0 on success (CI Script Self-Test safe, Windows and Linux).
`python -O` is also supported because tests use explicit assertions/raises,
not `assert`.
"""
from __future__ import annotations

import hashlib
import itertools
import pathlib
import random
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import error_notebook as enb  # noqa: E402
import tier3_join as t3  # noqa: E402

# 8P5 = 6,720 valid Rank15 codes (five distinct 3-bit band ranks)
VALID_CODES = [
    (a << 12) | (b << 9) | (c << 6) | (d << 3) | e
    for a, b, c, d, e in itertools.permutations(range(8), 5)
]


def make_codes(seed: int, length: int = 8, salt: int = 0) -> list[int]:
    return [VALID_CODES[(seed * 131 + salt * 17 + k * 37) % len(VALID_CODES)] for k in range(length)]


def make_blob(seed: int, length: int = 8, salt: int = 0) -> bytes:
    return t3.pack_codes(make_codes(seed, length, salt))


def make_blob_with_resonance(seed: int, length: int = 8, flags: tuple[int, ...] = ()) -> bytes:
    codes = make_codes(seed, length)
    for idx in flags:
        codes[idx] |= t3.TOKEN_RESONANCE_BIT
    return t3.pack_codes(codes)


SHYUL = ("쇰", 0xC070)
SHYEM = ("쉠", 0xC1E0)
SSWAEL = ("쐼", 0xC43C)
SSWEM = ("쒬", 0xC52C)
MULTI_ANSWERS = ["쇰", "쉠", "쐼", "쒬"]


class Fixture:
    def __init__(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self._tmp.name)
        self.official = self.dir / "official.sqlite"
        self.local = self.dir / "local_owner.sqlite"
        self.exp_paths: dict[str, pathlib.Path] = {}
        self.exp_conns: dict[str, sqlite3.Connection] = {}
        t3.create_official(self.official)
        self.off = sqlite3.connect(str(self.official), isolation_level=None)
        t3.create_local_owner(self.local)
        self.loc = t3.open_local_writer(self.local)

    def exp(self, agent: str) -> sqlite3.Connection:
        if agent not in self.exp_conns:
            path = self.dir / f"exp_{agent}.sqlite"
            t3.create_exp(path, agent)
            conn = sqlite3.connect(str(path), isolation_level=None)
            self.exp_conns[agent] = conn
            self.exp_paths[agent] = path
        return self.exp_conns[agent]

    def add_official(self, answer: str, frames: bytes, **kw):
        hits = kw.get("hits", 0)
        kw.pop("hits", None)
        row_kind = kw.pop("row_kind", "confirmed-pair" if hits > 0 else "legacy-observation")
        kw.setdefault("lang", "ko")
        kw.setdefault("mode", "normal")
        return t3.append_official_token(
            self.off, answer=answer, frames_blob=frames, row_kind=row_kind, verified_hits=hits, **kw
        )

    def reader(self, **kw):
        return t3.Tier3Reader(self.official, self.local, list(self.exp_paths.values()), **kw)

    def close(self) -> None:
        for conn in [self.off, self.loc, *self.exp_conns.values()]:
            try:
                conn.close()
            except sqlite3.Error:
                pass
        self._tmp.cleanup()


class FixtureCase(unittest.TestCase):
    def setUp(self) -> None:
        self.fx = Fixture()
        self.addCleanup(self.fx.close)


# --------------------------------------------------------------------------- #
# 1) Token spec parity (#1681 wk_token_spec.hpp)
# --------------------------------------------------------------------------- #


class TestTokenSpecParity(unittest.TestCase):
    def test_base_and_resonance_bits(self) -> None:
        self.assertEqual(t3.token_base(0x8001), 0x0001)
        self.assertEqual(t3.token_base(0xFFFF), 0x7FFF)
        self.assertTrue(t3.token_is_resonance(0x8000))
        self.assertFalse(t3.token_is_resonance(0x7FFF))
        self.assertEqual(t3.token_pack(0x7FFF, True), -1)
        self.assertEqual(t3.token_pack(0, False), 0)

    def test_frames_sha256_uses_lower_15_bits_and_exposes_resonance(self) -> None:
        base = make_blob(7, 10)
        reso = make_blob_with_resonance(7, 10, (0, 3))
        self.assertNotEqual(base, reso)
        self.assertEqual(t3.frames_sha256(base), t3.frames_sha256(reso))
        self.assertEqual(t3.frames_sha256(reso), hashlib.sha256(base).hexdigest())
        self.assertEqual(t3.resonance_flags(reso), [True, False, False, True, False, False, False, False, False, False])
        self.assertEqual(t3.resonance_flags(base), [False] * 10)
        self.assertEqual(t3.canonical_frames(reso), base)
        # bulk-migration unchecked hash agrees for 15-bit pool-style blobs
        self.assertEqual(t3.frames_sha256_unchecked(base), t3.frames_sha256(base))
        self.assertEqual(t3.frames_sha256_unchecked(reso), t3.frames_sha256(base))

    def test_tier_weights_match_1681(self) -> None:
        self.assertEqual(int(t3.Tier.OfficialVerified), 0)
        self.assertEqual(int(t3.Tier.LocalCorrected), 1)
        self.assertEqual(int(t3.Tier.LocalAsr), 2)
        self.assertEqual(int(t3.Tier.ExpSandbox), 3)
        self.assertEqual(t3.tier_weight(t3.Tier.OfficialVerified), 3)
        self.assertEqual(t3.tier_weight(t3.Tier.LocalCorrected), 2)
        self.assertEqual(t3.tier_weight(t3.Tier.LocalAsr), 1)
        self.assertEqual(t3.tier_weight(t3.Tier.ExpSandbox), 0)
        self.assertGreater(t3.tier_weight(t3.Tier.OfficialVerified), t3.tier_weight(t3.Tier.LocalAsr))
        self.assertGreater(t3.tier_weight(t3.Tier.LocalCorrected), t3.tier_weight(t3.Tier.ExpSandbox))

    def test_total_hits_overflow_safe_and_exp_not_an_argument(self) -> None:
        self.assertEqual(t3.wk_total_hits(0xFFFFFFFF, 0xFFFFFFFF), 0x1FFFFFFFE)
        self.assertEqual(t3.wk_total_hits(0xFFFFFFFF, 1), 0x100000000)
        self.assertEqual(t3.wk_total_hits(0, 0), 0)
        self.assertEqual(t3.wk_total_hits(3, 4), 7)
        for bad in (True, -1, 0x100000000, 1.5, "1"):
            with self.assertRaises((TypeError, ValueError)):
                t3.wk_total_hits(bad, 0)
        with self.assertRaises(TypeError):
            t3.wk_total_hits(1, 2, 3)  # type: ignore[call-arg]

    def test_promoted_verified_hits_invariant(self) -> None:
        self.assertEqual(t3.wk_promoted_verified_hits(t3.Tier.ExpSandbox, 42), 0)
        self.assertEqual(t3.wk_promoted_verified_hits(t3.Tier.LocalAsr, 42), 0)
        self.assertEqual(t3.wk_promoted_verified_hits(t3.Tier.LocalCorrected, 7), 7)
        self.assertEqual(t3.wk_promoted_verified_hits(t3.Tier.OfficialVerified, 5), 5)

    def test_valid_code_and_invalid_sequence(self) -> None:
        self.assertTrue(t3.valid_code(VALID_CODES[0]))
        self.assertFalse(t3.valid_code(0))  # all five slots = band 0 (duplicate)
        self.assertFalse(t3.valid_code(0x8000))  # > 32767
        for bad in (b"", b"\x00", t3.pack_codes([0]), t3.pack_codes([VALID_CODES[0]] * 129)):
            with self.assertRaises(t3.InvalidSequenceError):
                t3.parse_frames(bad)
        self.assertEqual(len(VALID_CODES), 6720)

    def test_legacy_dtw_and_quantize_sanity(self) -> None:
        codes = make_codes(3, 30)
        s = t3.sampled(codes, 24)
        self.assertEqual(len(s), 24)
        self.assertEqual(s[0], codes[0])
        self.assertEqual(s[-1], codes[-1])
        self.assertEqual(t3.dtw24(s, s), 0)
        mutated = list(s)
        mutated[5] ^= 0x7
        self.assertGreater(t3.dtw24(s, mutated), 0)
        self.assertAlmostEqual(t3.distance_norm(12), 12 / 48.0)
        self.assertEqual(t3.quantize_accuracy(0.1 + 1e-12), t3.quantize_accuracy(0.1))


# --------------------------------------------------------------------------- #
# 2) Schema & isolation
# --------------------------------------------------------------------------- #


class TestSchemaAndIsolation(FixtureCase):
    def test_official_schema_indexes_and_meta(self) -> None:
        names = {
            r[0]
            for r in self.fx.off.execute(
                "SELECT name FROM sqlite_master WHERE type IN ('index','trigger')"
            ).fetchall()
        }
        for expected in ("confirmed_exact_search", "official_exact_answers", "official_token_norm",
                         "official_tokens_no_delete", "official_tokens_identity_immutable"):
            self.assertIn(expected, names)
        ver = self.fx.off.execute("SELECT value FROM pool_meta WHERE key='schema_version'").fetchone()[0]
        self.assertEqual(ver, t3.OFFICIAL_SCHEMA_VERSION)
        with self.assertRaises(sqlite3.IntegrityError):
            self.fx.off.execute(
                "INSERT INTO tokens (sha256,pair_sha256,lang,mode,label,answer_nfc,frames_blob,"
                "frames_sha256,code_count,verified_hits,created_at) VALUES "
                "('s','p','ko','normal','가','가',X'00', 'h', 1, -1, 't')"
            )

    def test_official_readonly_hash_pinned_and_unchanged(self) -> None:
        blob = make_blob(11)
        self.fx.add_official("가", blob)
        before = t3.sha256_file(self.fx.official)
        with self.fx.reader(official_sha256=before) as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(res.status, "ok")
            self.assertEqual(len(res.rows), 1)
            reader.explain_gate()
            with self.assertRaises(sqlite3.OperationalError):
                reader.conn.execute("INSERT INTO official.pool_meta(key,value) VALUES('x','y')")
            with self.assertRaises(sqlite3.OperationalError):
                reader.conn.execute("UPDATE official.tokens SET verified_hits=99")
        self.assertEqual(t3.sha256_file(self.fx.official), before)
        with self.assertRaises(t3.OfficialHashMismatchError):
            t3.Tier3Reader(self.fx.official, official_sha256="0" * 64)

    def test_official_missing_fails_whole_search(self) -> None:
        with self.assertRaises(t3.Tier3UnavailableError):
            t3.Tier3Reader(self.fx.dir / "does-not-exist.sqlite")

    def test_exp_verified_hits_zero_check_and_trigger(self) -> None:
        conn = self.fx.exp("dotapp")
        blob = make_blob(12)
        t3.append_exp_token(conn, lang="ko", mode="normal", answer="가", frames_blob=blob)
        row = conn.execute("SELECT verified_hits FROM tokens").fetchone()
        self.assertEqual(row[0], 0)
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute("UPDATE tokens SET verified_hits=1")
        with self.assertRaises(sqlite3.IntegrityError):
            conn.execute(
                "INSERT INTO tokens (sha256,pair_sha256,lang,mode,label,answer_nfc,frames_blob,"
                "frames_sha256,code_count,verified_hits,created_at) VALUES "
                "('s2','p2','ko','normal','가','가',?, 'h', 1, 1, 't')",
                (blob,),
            )

    def test_exp_whitelist_rejects_bad_names_and_outside_dir(self) -> None:
        with self.assertRaises(ValueError):
            t3.create_exp(self.fx.dir / "exp_Bad.sqlite", "Bad")
        with self.assertRaises(ValueError):
            t3.create_exp(self.fx.dir / "other.sqlite", "dotapp")
        bad = self.fx.dir / "evil.sqlite"
        sqlite3.connect(str(bad)).close()
        with self.assertRaises(ValueError):
            t3.Tier3Reader(self.fx.official, None, [bad])
        # exp file outside the whitelisted root directory is rejected
        other_dir = self.fx.dir / "sub"
        other_dir.mkdir()
        outside = other_dir / "exp_dotapp.sqlite"
        t3.create_exp(outside, "dotapp")
        with self.assertRaises(ValueError):
            t3.Tier3Reader(self.fx.official, None, [outside], exp_root=self.fx.dir)

    def test_exp_unavailable_is_isolated(self) -> None:
        blob = make_blob(13)
        self.fx.add_official("가", blob)
        corrupt = self.fx.dir / "exp_broken.sqlite"
        corrupt.write_bytes(b"not a sqlite database")
        missing = self.fx.dir / "exp_missing.sqlite"
        mismatched = self.fx.dir / "exp_nocheck.sqlite"
        conn = sqlite3.connect(str(mismatched))
        conn.executescript(
            "CREATE TABLE tokens (id INTEGER PRIMARY KEY, sha256 TEXT, pair_sha256 TEXT, lang TEXT, "
            "mode TEXT, rate_bucket TEXT, label TEXT, label_cp INTEGER, answer_nfc TEXT, frames_blob BLOB, "
            "frames_sha256 TEXT, resonance_mask BLOB, code_count INTEGER, row_kind TEXT, noise TEXT, "
            "speed TEXT, source TEXT, origin TEXT, verified_hits INTEGER DEFAULT 0, created_at TEXT);"
        )
        conn.close()
        with t3.Tier3Reader(self.fx.official, self.fx.local, [corrupt, missing, mismatched]) as reader:
            self.assertEqual(reader.status["official"], "ok")
            self.assertEqual(reader.status["local_owner"], "ok")
            self.assertEqual(reader.status.get("exp_broken"), "exp_unavailable")
            self.assertEqual(reader.status.get("exp_missing"), "exp_unavailable")
            self.assertEqual(reader.status.get("exp_nocheck"), "exp_unavailable")
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(res.status, "ok")
            self.assertEqual([r.answer for r in res.rows], ["가"])

    def test_local_owner_v3_pragmas_and_append_only(self) -> None:
        self.assertEqual(self.fx.loc.execute("PRAGMA journal_mode").fetchone()[0], "wal")
        self.assertEqual(self.fx.loc.execute("PRAGMA busy_timeout").fetchone()[0], 250)
        self.assertEqual(self.fx.loc.execute("PRAGMA wal_autocheckpoint").fetchone()[0], 1000)
        self.assertEqual(self.fx.loc.execute("PRAGMA user_version").fetchone()[0], 3)
        tables = {
            r[0]
            for r in self.fx.loc.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        for name in ("local_hits", "local_observations", "error_notebook", "local_rank15_observation",
                     "local_rank15_maintenance", "local_owner_meta"):
            self.assertIn(name, tables)
        with self.assertRaises(sqlite3.IntegrityError):
            self.fx.loc.execute(
                "INSERT INTO local_observations (evidence_key,lang,mode,frames_sha256,frames_blob,"
                "code_count,source,verified_hits,created_at) VALUES ('k','ko','normal','h',X'00',1,"
                "'phone_local_capture',1,0)"
            )
        blob = make_blob(14)
        self.assertEqual(
            enb.append_error(self.fx.loc, evidence_key="ev-nb-1", predicted_label="쓸",
                             corrected_label="슬", frames_blob=blob, mode="normal"),
            1,
        )
        with self.assertRaises(sqlite3.IntegrityError):
            self.fx.loc.execute("UPDATE error_notebook SET corrected_label='쉘'")
        with self.assertRaises(sqlite3.IntegrityError):
            self.fx.loc.execute("DELETE FROM error_notebook")

    def test_local_missing_or_v2_skips_local_tier(self) -> None:
        blob = make_blob(15)
        self.fx.add_official("가", blob)
        with t3.Tier3Reader(self.fx.official, self.fx.dir / "no-local.sqlite") as reader:
            self.assertEqual(reader.status["local_owner"], "local_unavailable")
            self.assertEqual(reader.search_exact("ko", "normal", blob).status, "ok")
        v2 = self.fx.dir / "v2.sqlite"
        conn = sqlite3.connect(str(v2))
        conn.execute("CREATE TABLE local_rank15_observation (obs_id INTEGER PRIMARY KEY)")
        conn.close()
        with t3.Tier3Reader(self.fx.official, v2) as reader:
            self.assertEqual(reader.status["local_owner"], "local_unavailable")
            self.assertEqual(reader.search_exact("ko", "normal", blob).status, "ok")


# --------------------------------------------------------------------------- #
# 3) Exact 3-tier join, multi-answer preservation, ranking contract
# --------------------------------------------------------------------------- #


class TestExactJoinAndMultiAnswer(FixtureCase):
    def test_shyul_multianswer_never_concealed(self) -> None:
        """#1678 regression: all four competing answers stay visible in every hit state."""
        blob = make_blob(21, 10)
        for answer in MULTI_ANSWERS:
            self.fx.add_official(answer, blob)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(res.status, "ok")
            self.assertEqual([r.answer for r in res.rows], MULTI_ANSWERS)
            self.assertEqual({r.tier for r in res.rows}, {"official"})
            self.assertEqual({r.evidence_class for r in res.rows}, {"legacy_observation"})
            self.assertEqual({r.total_hits for r in res.rows}, {0})
            self.assertTrue(res.top_tied)
            self.assertEqual(res.additional_count, 0)

    def test_shyul_one_confirmed_keeps_other_three(self) -> None:
        blob = make_blob(22, 10)
        self.fx.add_official("쇰", blob, hits=1)
        for answer in MULTI_ANSWERS[1:]:
            self.fx.add_official(answer, blob)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual([r.answer for r in res.rows], ["쇰", "쉠", "쐼", "쒬"])
            self.assertEqual(len(res.rows), 4)
            first = res.rows[0]
            self.assertEqual(first.answer, "쇰")
            self.assertEqual(first.verified_hits, 1)
            self.assertEqual(first.total_hits, 1)
            self.assertEqual(first.evidence_class, "verified_pair")
            for rest in res.rows[1:]:
                self.assertEqual(rest.verified_hits, 0)
                self.assertEqual(rest.total_hits, 0)
                self.assertEqual(rest.evidence_class, "legacy_observation")

    def test_shyul_two_hits_beats_one_hit_order_but_keeps_all(self) -> None:
        blob = make_blob(23, 10)
        self.fx.add_official("쇰", blob, hits=2)
        self.fx.add_official("쉠", blob, hits=1)
        for answer in MULTI_ANSWERS[2:]:
            self.fx.add_official(answer, blob)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual([r.answer for r in res.rows], ["쇰", "쉠", "쐼", "쒬"])
            self.assertEqual([r.total_hits for r in res.rows], [2, 1, 0, 0])
            # deterministic across repeated calls
            res2 = reader.search_exact("ko", "normal", blob)
            self.assertEqual([r.answer for r in res2.rows], [r.answer for r in res.rows])

    def test_legacy_only_token_returns_rows(self) -> None:
        blob = make_blob(24)
        self.fx.add_official("쓸", blob)
        self.fx.add_official("슬", blob)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(len(res.rows), 2)  # never 0 rows for legacy-only tokens
            self.assertEqual([r.answer for r in res.rows], ["슬", "쓸"])

    def test_frames_sha256_lower_15bit_compat_and_resonance_exposed(self) -> None:
        plain = make_blob(25, 9)
        reso = make_blob_with_resonance(25, 9, (1, 4))
        stored_sha = hashlib.sha256(plain).hexdigest()
        self.fx.add_official("가", plain)
        row = self.fx.off.execute("SELECT frames_sha256 FROM tokens").fetchone()
        self.assertEqual(row[0], stored_sha)
        with self.fx.reader() as reader:
            res_plain = reader.search_exact("ko", "normal", plain)
            res_reso = reader.search_exact("ko", "normal", reso)
            self.assertEqual(len(res_plain.rows), 1)
            self.assertEqual(len(res_reso.rows), 1)
            self.assertEqual(res_reso.frames_sha256, stored_sha)
            self.assertEqual(res_reso.rows[0].answer, "가")
            self.assertEqual(res_reso.resonance_flags, [False, True, False, False, True, False, False, False, False])
            self.assertEqual(res_plain.resonance_flags, [False] * 9)

    def test_total_hits_official_plus_local_only_exp_never_summed(self) -> None:
        blob = make_blob(26, 9)
        fsha = t3.frames_sha256(blob)
        self.fx.add_official("가", blob, hits=2)
        exp_conn = self.fx.exp("dotapp")
        t3.append_exp_token(exp_conn, lang="ko", mode="normal", answer="가", frames_blob=blob)
        t3.append_exp_token(exp_conn, lang="ko", mode="normal", answer="나", frames_blob=blob)
        enb.append_error(self.fx.loc, evidence_key="ev-nb-26a", predicted_label="다",
                         corrected_label="가", frames_blob=blob, mode="normal")
        self.assertEqual(enb.record_local_hit(self.fx.loc, evidence_key="ev-hit-26a", lang="ko",
                                              mode="normal", frames_sha256=fsha, answer="가",
                                              evidence_kind="owner_correction"), 1)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            by_tier_answer = {(r.tier, r.answer): r for r in res.rows}
            off = by_tier_answer[("official", "가")]
            self.assertEqual(off.verified_hits, 2)
            self.assertEqual(off.total_hits, 3)  # 2 official + 1 local, exp excluded
            loc = by_tier_answer[("local_corrected", "가")]
            self.assertEqual(loc.verified_hits, 1)
            self.assertEqual(loc.total_hits, 3)
            self.assertEqual(loc.evidence_class, "error_notebook_corrected")
            exp_a = by_tier_answer[("exp_dotapp", "가")]
            self.assertEqual(exp_a.verified_hits, 0)
            self.assertEqual(exp_a.total_hits, 3)  # exp row reports the pair total, adds nothing
            exp_b = by_tier_answer[("exp_dotapp", "나")]
            self.assertEqual(exp_b.verified_hits, 0)
            self.assertEqual(exp_b.total_hits, 0)
            # tier order: official(3) -> local_corrected(2) -> exp(0)
            self.assertEqual(
                [r.tier for r in res.rows],
                ["official", "local_corrected", "exp_dotapp", "exp_dotapp"],
            )

    def test_tier_mix_five_answers_all_returned_in_weight_order(self) -> None:
        blob = make_blob(27, 9)
        fsha = t3.frames_sha256(blob)
        self.fx.add_official("가", blob, hits=1)
        self.fx.exp("codex")
        t3.append_exp_token(self.fx.exp("codex"), lang="ko", mode="normal", answer="마", frames_blob=blob)
        enb.append_error(self.fx.loc, evidence_key="ev-nb-27", predicted_label="아",
                         corrected_label="나", frames_blob=blob, mode="normal")
        enb.record_local_hit(self.fx.loc, evidence_key="ev-hit-27", lang="ko", mode="normal",
                             frames_sha256=fsha, answer="나", evidence_kind="verified_receipt")
        enb.append_local_observation(self.fx.loc, evidence_key="ev-obs-27a", lang="ko", mode="normal",
                                     frames_blob=blob, source="on_device_asr", asr_answer="다")
        enb.append_local_observation(self.fx.loc, evidence_key="ev-obs-27b", lang="ko", mode="normal",
                                     frames_blob=blob, source="on_device_asr", asr_answer="라")
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            answers = [r.answer for r in res.rows]
            self.assertEqual(sorted(answers), sorted(["가", "나", "다", "라", "마"]))
            self.assertEqual(len(res.rows), 5)
            self.assertEqual([r.tier for r in res.rows],
                             ["official", "local_corrected", "local_asr", "local_asr", "exp_codex"])
            local_asr_rows = [r for r in res.rows if r.tier == "local_asr"]
            self.assertEqual([r.answer for r in local_asr_rows], ["다", "라"])  # label_cp order
            self.assertEqual({r.evidence_class for r in local_asr_rows}, {"on_device_candidate"})
            self.assertEqual({r.verified_hits for r in local_asr_rows}, {0})

    def test_rank_hits_order_same_tier_and_distance_primary(self) -> None:
        blob = make_blob(28, 9)
        self.fx.add_official("가", blob, hits=2)
        self.fx.add_official("나", blob, hits=1)
        self.fx.add_official("다", blob)
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual([r.answer for r in res.rows], ["가", "나", "다"])

        def cand(answer, acc, tw, hits, lcp=44032, tier="official", row=1):
            return t3.Candidate(
                answer=answer, tier=tier, tier_weight=tw, evidence_class="legacy_observation",
                accuracy_key=t3.quantize_accuracy(acc), distance=None, distance_norm=acc,
                verified_hits=hits, total_hits=hits,
                tie_key=(tier, lcp, f"pair-{answer}", row),
            )

        # lower acoustic distance with 0 hits still beats higher distance with 5 hits
        rows, additional, _ = t3.rank_candidates([
            cand("B", 0.2, 3, 5, 44033),
            cand("A", 0.1, 1, 0, 44032, "local_asr"),
        ])
        self.assertEqual([r.answer for r in rows], ["A", "B"])
        self.assertEqual(additional, 0)

    def test_rank_boundary_tie_and_label_diverse_topk(self) -> None:
        def cand(answer, acc, tier="official", tw=3, hits=0, row=1, lcp=44032):
            return t3.Candidate(
                answer=answer, tier=tier, tier_weight=tw, evidence_class="legacy_observation",
                accuracy_key=t3.quantize_accuracy(acc), distance=None, distance_norm=acc,
                verified_hits=hits, total_hits=hits, tie_key=(tier, lcp, answer, row),
            )

        # 5th and 6th share the boundary distance -> 6th is included
        five = [cand(chr(0xAC00 + i), 0.1 + 0.01 * i, row=i) for i in range(4)]
        five += [cand("가5", 0.2, row=5), cand("가6", 0.2, row=6), cand("가7", 0.3, row=7)]
        rows, additional, _ = t3.rank_candidates(five, top_k=5)
        self.assertEqual(len(rows), 6)
        self.assertEqual(additional, 1)
        self.assertEqual([r.answer for r in rows][-2:], ["가5", "가6"])

        # duplicate observations of one answer do not fill the K slots
        dup = [cand("가", 0.1, tier="official", row=1), cand("가", 0.1, tier="exp_x", tw=0, row=2)]
        dup += [cand(chr(0xAC01 + i), 0.1, row=10 + i) for i in range(5)]
        rows, additional, top_tied = t3.rank_candidates(dup, top_k=5)
        self.assertEqual(len({r.answer for r in rows}), 6)  # all tied at 0.1 => boundary inclusion
        self.assertTrue(top_tied)
        # with distinct distances: duplicate rows stay with their answer, K distinct answers
        dup2 = [cand("가", 0.1, tier="official", row=1), cand("가", 0.1, tier="exp_x", tw=0, row=2)]
        dup2 += [cand(chr(0xAC01 + i), 0.1 + 0.01 * (i + 1), row=10 + i) for i in range(5)]
        rows, additional, _ = t3.rank_candidates(dup2, top_k=3)
        self.assertEqual([r.answer for r in rows], ["가", "가", "각", "갂"])
        self.assertEqual(additional, 3)

        # deterministic tie order independent of input order
        def cands():
            return [cand("쇰", 0.1, row=3, lcp=0xC070), cand("쉠", 0.1, row=2, lcp=0xC1E0),
                    cand("쐼", 0.1, row=1, lcp=0xC43C)]
        first = [r.answer for r in t3.rank_candidates(cands())[0]]
        shuffled = cands()
        random.Random(7).shuffle(shuffled)
        second = [r.answer for r in t3.rank_candidates(shuffled)[0]]
        self.assertEqual(first, second)
        self.assertEqual(first, ["쇰", "쉠", "쐼"])

    def test_hash_match_but_byte_mismatch_returns_zero(self) -> None:
        blob = make_blob(29)
        other = make_blob(29, 8, salt=1)
        fsha = t3.frames_sha256(blob)
        # forged row: hash matches the query, stored bytes do not
        self.fx.off.execute(
            "INSERT INTO tokens (sha256,pair_sha256,lang,mode,label,answer_nfc,frames_blob,"
            "frames_sha256,code_count,row_kind,verified_hits,created_at) VALUES "
            "('forged','forgedpair','ko','normal','가','가',?, ?, 8, 'legacy-observation', 0, 't')",
            (other, fsha),
        )
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(res.status, "ok")
            self.assertEqual(res.rows, [])

    def test_exact_invalid_sequence_returns_empty(self) -> None:
        with self.fx.reader() as reader:
            for bad in (b"", b"\x00\x00", t3.pack_codes([VALID_CODES[0]] * 129)):
                res = reader.search_exact("ko", "normal", bad)
                self.assertEqual(res.status, "invalid_sequence")
                self.assertEqual(res.rows, [])

    def test_approx_search_distance_order_and_norm(self) -> None:
        q = make_blob(30, 12)
        close_codes = make_codes(30, 12)
        slots = [(close_codes[6] >> sh) & 7 for sh in (12, 9, 6, 3, 0)]
        slots[0], slots[1] = slots[1], slots[0]
        close_codes[6] = (slots[0] << 12) | (slots[1] << 9) | (slots[2] << 6) | (slots[3] << 3) | slots[4]
        self.assertTrue(t3.valid_code(close_codes[6]))
        close = t3.pack_codes(close_codes)
        far = make_blob(31, 12)
        self.fx.add_official("가", q, hits=0)
        self.fx.add_official("나", close, hits=3)
        self.fx.exp("dotapp")
        t3.append_exp_token(self.fx.exp("dotapp"), lang="ko", mode="normal", answer="다", frames_blob=far)
        with self.fx.reader() as reader:
            res = reader.search_approx("ko", "normal", q)
            self.assertEqual(res.status, "ok")
            self.assertEqual(res.rows[0].answer, "가")
            self.assertEqual(res.rows[0].distance, 0)
            self.assertEqual(res.rows[0].distance_norm, 0.0)
            self.assertTrue(all(r.distance_norm == r.distance / 48.0 for r in res.rows))
            dists = [r.distance for r in res.rows]
            self.assertEqual(dists, sorted(dists))
            by_answer = {r.answer: r for r in res.rows}
            self.assertLess(by_answer["나"].distance, by_answer["다"].distance)
            self.assertEqual(by_answer["나"].total_hits, 3)
            # lower distance (0 hits) still precedes higher distance with hits
            self.assertLess(res.rows.index(by_answer["가"]), res.rows.index(by_answer["나"]))

    def test_approx_duplicate_answers_deduped_per_tier_answer(self) -> None:
        q = make_blob(32, 10)
        self.fx.add_official("가", q, origin="a", origin_row=0)
        self.fx.add_official("가", q, origin="b", origin_row=1)
        self.fx.add_official("나", q, origin="c", origin_row=2)
        with self.fx.reader() as reader:
            res = reader.search_approx("ko", "normal", q)
            answers = [r.answer for r in res.rows]
            self.assertEqual(answers, ["가", "나"])
            self.assertEqual(res.rows[0].row_count, 1)
            self.assertTrue(res.top_tied)


# --------------------------------------------------------------------------- #
# 4) error_notebook + local observations
# --------------------------------------------------------------------------- #


class TestErrorNotebook(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.dir = pathlib.Path(self._tmp.name)
        self.db = self.dir / "local_owner.sqlite"
        t3.create_local_owner(self.db)
        self.conn = t3.open_local_writer(self.db)
        self.addCleanup(self._close_conn)
        self.blob = make_blob(40, 10)
        self.fsha = t3.frames_sha256(self.blob)

    def _close_conn(self) -> None:
        try:
            self.conn.close()
        except sqlite3.Error:
            pass

    def test_append_stats_replay_and_conflict(self) -> None:
        self.assertEqual(
            enb.append_error(self.conn, evidence_key="ev-1", predicted_label="쓸", corrected_label="슬",
                             frames_blob=self.blob, mode="normal", created_at=1000),
            1,
        )
        self.assertEqual(
            enb.append_error(self.conn, evidence_key="ev-2", predicted_label="쓸", corrected_label="슬",
                             frames_blob=self.blob, mode="normal", created_at=2000),
            1,
        )
        rows = self.conn.execute("SELECT COUNT(*) FROM error_notebook").fetchone()[0]
        self.assertEqual(rows, 2)
        stats = enb.error_pattern_stats(self.conn)
        self.assertEqual(len(stats), 1)
        self.assertEqual(stats[0]["count"], 2)
        self.assertEqual(stats[0]["last_seen_at"], 2000)
        self.assertEqual(stats[0]["error_type"], "tense_lax")
        # identical replay -> 0, count unchanged
        self.assertEqual(
            enb.append_error(self.conn, evidence_key="ev-2", predicted_label="쓸", corrected_label="슬",
                             frames_blob=self.blob, mode="normal", created_at=2000),
            0,
        )
        self.assertEqual(enb.error_pattern_stats(self.conn)[0]["count"], 2)
        # unresolved prediction (corrected_label NULL) is stored but not in pattern stats
        self.assertEqual(
            enb.append_error(self.conn, evidence_key="unresolved-1", predicted_label="뫄",
                             frames_blob=self.blob, mode="normal"),
            1,
        )
        self.assertEqual(len(enb.error_pattern_stats(self.conn)), 1)
        self.assertEqual(enb.error_pattern_stats(self.conn)[0]["count"], 2)
        # same evidence_key with different content -> conflict, no write
        with self.assertRaises(enb.EvidenceConflictError):
            enb.append_error(self.conn, evidence_key="ev-2", predicted_label="쓸", corrected_label="쉴",
                             frames_blob=self.blob, mode="normal", created_at=2000)

    def test_changed_prediction_creates_new_notebook_row(self) -> None:
        self.assertEqual(enb.append_error(self.conn, evidence_key="p1", predicted_label="쓸",
                                          corrected_label="슬", frames_blob=self.blob), 1)
        self.assertEqual(enb.append_error(self.conn, evidence_key="p2", predicted_label="쉴",
                                          corrected_label="슬", frames_blob=self.blob), 1)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM error_notebook").fetchone()[0], 2)
        self.assertEqual(len(enb.error_pattern_stats(self.conn)), 2)

    def test_error_type_classification(self) -> None:
        cases = [
            ("쓸", "슬", "tense_lax"),
            ("섬", "썸", "tense_lax"),
            ("푀", "풰", "vowel"),
            ("가", "간", "coda"),
            ("가", "나", "initial"),
            ("가나", "가나다", "insertion"),
            ("가나다", "가나", "deletion"),
            ("abc", "abd", "other"),
            ("쓸", "쓸", "other"),
        ]
        for predicted, corrected, expected in cases:
            self.assertEqual(enb.classify_error_type(predicted, corrected), expected,
                             f"{predicted}->{corrected}")
        self.assertEqual(enb.jamo_diff("쓸", "슬"), "initial:ㅆ->ㅅ")
        self.assertIn("vowel:ㅚ->ㅞ", enb.jamo_diff("푀", "풰"))

    def test_notebook_and_asr_never_add_verified_hits(self) -> None:
        enb.append_error(self.conn, evidence_key="e1", predicted_label="쓸", corrected_label="슬",
                         frames_blob=self.blob)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM local_hits").fetchone()[0], 0)
        self.assertEqual(
            self.conn.execute("SELECT verified_hits FROM error_notebook").fetchone()[0], 0
        )
        enb.append_local_observation(self.conn, evidence_key="o1", lang="ko", mode="normal",
                                     frames_blob=self.blob, source="on_device_asr", asr_answer="슬")
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM local_hits").fetchone()[0], 0)
        self.assertEqual(
            self.conn.execute("SELECT verified_hits FROM local_observations").fetchone()[0], 0
        )
        # an ASR prediction cannot be used as verified hit evidence
        for bad_kind in ("on_device_asr", "asr_prediction", "local_rank15", "notebook"):
            with self.assertRaises(ValueError):
                enb.record_local_hit(self.conn, evidence_key="x", lang="ko", mode="normal",
                                     frames_sha256=self.fsha, answer="슬", evidence_kind=bad_kind)
        # owner correction evidence: +1 once, replay 0, new independent evidence +1
        self.assertEqual(enb.record_local_hit(self.conn, evidence_key="h1", lang="ko", mode="normal",
                                              frames_sha256=self.fsha, answer="슬",
                                              evidence_kind="owner_correction"), 1)
        self.assertEqual(enb.record_local_hit(self.conn, evidence_key="h1", lang="ko", mode="normal",
                                              frames_sha256=self.fsha, answer="슬",
                                              evidence_kind="owner_correction"), 0)
        self.assertEqual(enb.record_local_hit(self.conn, evidence_key="h2", lang="ko", mode="normal",
                                              frames_sha256=self.fsha, answer="슬",
                                              evidence_kind="verified_receipt"), 1)
        hits = self.conn.execute("SELECT COUNT(*) FROM local_hits").fetchone()[0]
        self.assertEqual(hits, 2)
        view = self.conn.execute("SELECT verified_hits FROM local_corrected_hits").fetchone()[0]
        self.assertEqual(view, 2)
        with self.assertRaises(sqlite3.IntegrityError):
            self.conn.execute("UPDATE local_hits SET answer='x'")
        with self.assertRaises(sqlite3.IntegrityError):
            self.conn.execute("DELETE FROM local_hits")
        with self.assertRaises(enb.EvidenceConflictError):
            enb.record_local_hit(self.conn, evidence_key="h1", lang="ko", mode="normal",
                                 frames_sha256=self.fsha, answer="다른", evidence_kind="owner_correction")

    def test_local_observation_source_checks(self) -> None:
        with self.assertRaises(ValueError):
            enb.append_local_observation(self.conn, evidence_key="s1", lang="ko", mode="normal",
                                         frames_blob=self.blob, source="other")
        with self.assertRaises(ValueError):
            enb.append_local_observation(self.conn, evidence_key="s2", lang="ko", mode="normal",
                                         frames_blob=self.blob, source="on_device_asr")  # no answer
        self.assertEqual(
            enb.append_local_observation(self.conn, evidence_key="s3", lang="ko", mode="normal",
                                         frames_blob=self.blob, source="phone_local_capture"), 1
        )
        # replay of same evidence key -> 0 rows inserted
        self.assertEqual(
            enb.append_local_observation(self.conn, evidence_key="s3", lang="ko", mode="normal",
                                         frames_blob=self.blob, source="phone_local_capture"), 0
        )
        row = self.conn.execute("SELECT source, asr_answer FROM local_observations").fetchone()
        self.assertEqual(tuple(row), ("phone_local_capture", None))
        with self.assertRaises(sqlite3.IntegrityError):
            self.conn.execute("UPDATE local_observations SET verified_hits=1")

    def test_error_priority_queue(self) -> None:
        now = 1_000_000
        for i in range(3):
            enb.append_error(self.conn, evidence_key=f"c{i}", predicted_label="가", corrected_label="간",
                             frames_blob=self.blob, mode="normal", created_at=now - 10)
        enb.append_error(self.conn, evidence_key="v1", predicted_label="푀", corrected_label="풰",
                         frames_blob=make_blob(41), mode="normal", created_at=now - 10)
        enb.append_error(self.conn, evidence_key="ins1", predicted_label="가", corrected_label="가간",
                         frames_blob=make_blob(42), mode="normal", created_at=now - 10)
        enb.append_error(self.conn, evidence_key="old1", predicted_label="나", corrected_label="난",
                         frames_blob=make_blob(43), mode="normal", created_at=now - 30 * 24 * 3600)
        ranked = enb.rank_error_targets(self.conn, now=now)
        self.assertEqual(ranked[0]["corrected_label"], "간")  # repeated (count 3)
        self.assertEqual(ranked[0]["count"], 3)
        # severity: coda 1.0 (vowel 1.0) same count beats insertion 0.7
        by_corr = {r["corrected_label"]: r for r in ranked}
        self.assertGreater(by_corr["풰"]["priority"], by_corr["가간"]["priority"])
        # recency decay: 30-day-old single error ranks last
        self.assertEqual(ranked[-1]["corrected_label"], "난")
        # priority matches the formula and (1-D_norm) scaling
        base = enb.priority_value(3, now - 10, "coda", now=now)
        self.assertAlmostEqual(ranked[0]["priority"], base)
        scaled = enb.priority_value(3, now - 10, "coda", now=now, distance_norm=0.5)
        self.assertAlmostEqual(scaled, base * 0.5)
        ranked_d = enb.rank_error_targets(self.conn, now=now,
                                          distance_norm_by_frames={self.fsha: 0.9})
        top = [r for r in ranked_d if r["corrected_label"] == "간"][0]
        self.assertAlmostEqual(top["priority"], base * 0.1)

    def test_no_network_imports_in_modules(self) -> None:
        for path in (HERE / "tier3_join.py", HERE / "error_notebook.py"):
            src = path.read_text(encoding="utf-8")
            for banned in ("import socket", "import urllib", "import http", "import requests",
                           "from urllib", "from http", "import ftplib"):
                self.assertNotIn(banned, src, f"{path.name} imports network module {banned}")


# --------------------------------------------------------------------------- #
# 5) Promotion, auto-optimization, EXPLAIN gate, snapshot
# --------------------------------------------------------------------------- #


class TestPromotionAndOptimization(FixtureCase):
    def test_promote_exp_to_official_zero_hits_and_multi_answer(self) -> None:
        blob = make_blob(50, 10)
        self.fx.add_official("쇰", blob)  # pre-existing legacy official row
        exp_conn = self.fx.exp("dotapp")
        for answer in MULTI_ANSWERS:
            t3.append_exp_token(exp_conn, lang="ko", mode="normal", answer=answer, frames_blob=blob)
        report = t3.promote_to_official(self.fx.exp_paths["dotapp"], self.fx.official)
        self.assertEqual(report.inserted, 3)  # 쇰 already in official -> dedupe
        self.assertEqual(report.duplicates, 1)
        self.assertTrue(report.vacuum)
        self.assertTrue(report.analyze)
        self.assertEqual(report.integrity, "ok")
        self.assertTrue(report.explain_ok)
        self.assertNotEqual(report.official_sha_before, report.official_sha_after)
        rows = self.fx.off.execute(
            "SELECT label, verified_hits, row_kind FROM tokens ORDER BY label_cp"
        ).fetchall()
        self.assertEqual([(r[0], r[1], r[2]) for r in rows],
                         [(a, 0, "legacy-observation") for a in MULTI_ANSWERS])
        # idempotent re-promotion: 0 inserted, 4 duplicates
        again = t3.promote_to_official(self.fx.exp_paths["dotapp"], self.fx.official)
        self.assertEqual(again.inserted, 0)
        self.assertEqual(again.duplicates, 4)
        stat1 = self.fx.off.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_stat1'"
        ).fetchone()
        self.assertIsNotNone(stat1)
        with self.assertRaises(sqlite3.IntegrityError):
            self.fx.off.execute("DELETE FROM tokens WHERE id=1")
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            official_rows = [r for r in res.rows if r.tier == "official"]
            exp_rows = [r for r in res.rows if r.tier == "exp_dotapp"]
            self.assertEqual(len(official_rows), 4)  # official 4 answers, 0 hits
            self.assertEqual(sorted(r.answer for r in official_rows), sorted(MULTI_ANSWERS))
            self.assertEqual({r.total_hits for r in res.rows}, {0})
            self.assertEqual({r.evidence_class for r in official_rows}, {"legacy_observation"})
            self.assertEqual(len(exp_rows), 4)  # sandbox still attached, adds nothing

    def test_promote_rows_tier_hits_contract(self) -> None:
        blob = make_blob(51, 9)
        row_local_corrected = {
            "label": "가", "answer_nfc": "가", "lang": "ko", "mode": "normal",
            "frames_blob": blob, "verified_hits": 7, "id": 1,
        }
        row_local_asr = {
            "label": "나", "answer_nfc": "나", "lang": "ko", "mode": "normal",
            "frames_blob": blob, "verified_hits": 99, "id": 2,
        }
        report = t3.promote_rows(self.fx.official, [row_local_corrected], t3.Tier.LocalCorrected)
        self.assertEqual(report.inserted, 1)
        self.assertEqual(report.kept_hits_rows, 1)
        self.assertEqual(report.verified_hits_nonzero, 1)
        got = self.fx.off.execute(
            "SELECT label, verified_hits, row_kind FROM tokens WHERE label='가'"
        ).fetchone()
        self.assertEqual(tuple(got), ("가", 7, "confirmed-pair"))
        report2 = t3.promote_rows(self.fx.official, [row_local_asr], t3.Tier.LocalAsr)
        self.assertEqual(report2.inserted, 1)
        self.assertEqual(report2.zeroed_hits_rows, 1)
        self.assertEqual(report2.verified_hits_nonzero, 0)
        got2 = self.fx.off.execute(
            "SELECT label, verified_hits, row_kind FROM tokens WHERE label='나'"
        ).fetchone()
        self.assertEqual(tuple(got2), ("나", 0, "legacy-observation"))
        report3 = t3.promote_rows(self.fx.official, [
            {"label": "다", "answer_nfc": "다", "lang": "ko", "mode": "normal",
             "frames_blob": blob, "verified_hits": 42, "id": 3}
        ], t3.Tier.ExpSandbox)
        self.assertEqual(report3.inserted, 1)
        self.assertEqual(report3.zeroed_hits_rows, 1)
        got3 = self.fx.off.execute(
            "SELECT verified_hits, row_kind FROM tokens WHERE label='다'"
        ).fetchone()
        self.assertEqual(tuple(got3), (0, "legacy-observation"))

    def test_promote_rejects_non_exp_source_name(self) -> None:
        bad = self.fx.dir / "notexp.sqlite"
        t3.create_official(bad, overwrite=True)
        with self.assertRaises(ValueError):
            t3.promote_to_official(bad, self.fx.official)

    def test_maintenance_local_analyze_threshold(self) -> None:
        now = 1_700_000_000
        for i in range(5):
            self.fx.loc.execute(
                "INSERT INTO local_rank15_observation (label_cp,mode,rate_bucket,codes_hash,codes,"
                "source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,"
                "noise_condition) VALUES (44032,0,'1',?,?,'local',0.9,1,1,?,?,'LEGACY_LABELED','UNMEASURED')",
                (b"\x11" * 32, t3.pack_codes(make_codes(i, 4)), now, now),
            )
        r1 = t3.maintenance_local(self.fx.loc, now=now)
        self.assertTrue(r1["analyzed"])
        self.assertTrue(r1["has_stat1"])
        stat1 = self.fx.loc.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_stat1'"
        ).fetchone()
        self.assertIsNotNone(stat1)
        row = self.fx.loc.execute(
            "SELECT last_optimize_at, last_analyze_at, last_analyze_rows FROM local_rank15_maintenance WHERE id=1"
        ).fetchone()
        self.assertEqual(tuple(row), (now, now, 5))
        # immediate second run -> no ANALYZE
        r2 = t3.maintenance_local(self.fx.loc, now=now + 60)
        self.assertFalse(r2["analyzed"])
        # small change (1 row = 20% -> boundary) vs 2 rows (>20%) -> analyze
        self.fx.loc.execute(
            "INSERT INTO local_rank15_observation (label_cp,mode,rate_bucket,codes_hash,codes,"
            "source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,"
            "noise_condition) VALUES (44032,0,'1',?,?,'local',0.9,1,1,?,?,'LEGACY_LABELED','UNMEASURED')",
            (b"\x22" * 32, t3.pack_codes(make_codes(9, 4)), now, now),
        )
        r3 = t3.maintenance_local(self.fx.loc, now=now + 120)
        self.assertTrue(r3["analyzed"])  # 1/5 == 20% threshold reached
        self.assertEqual(r3["row_count"], 6)
        # 7 days later -> age-triggered analyze even without row change
        r4 = t3.maintenance_local(self.fx.loc, now=now + 120 + 7 * 24 * 3600)
        self.assertTrue(r4["analyzed"])

    def test_maintenance_exp_optimize(self) -> None:
        conn = self.fx.exp("codex")
        t3.append_exp_token(conn, lang="ko", mode="normal", answer="가", frames_blob=make_blob(52))
        t3.maintenance_exp(conn)
        self.assertEqual(conn.execute("PRAGMA analysis_limit").fetchone()[0], 400)

    def test_explain_gate_all_hot_queries_zero_temp_btree_with_stats(self) -> None:
        blob = make_blob(53, 10)
        for answer in MULTI_ANSWERS:
            self.fx.add_official(answer, blob)
        exp_conn = self.fx.exp("dotapp")
        t3.append_exp_token(exp_conn, lang="ko", mode="normal", answer="가", frames_blob=blob)
        enb.append_error(self.fx.loc, evidence_key="g1", predicted_label="쓸", corrected_label="슬",
                         frames_blob=blob, mode="normal")
        enb.append_error(self.fx.loc, evidence_key="g1b", predicted_label="푀", corrected_label="풰",
                         frames_blob=make_blob(53, 10, salt=1), mode="normal")
        enb.append_error(self.fx.loc, evidence_key="g1c", predicted_label="섬", corrected_label="썸",
                         frames_blob=make_blob(53, 10, salt=2), mode="normal")
        enb.append_local_observation(self.fx.loc, evidence_key="g2", lang="ko", mode="normal",
                                     frames_blob=blob, source="on_device_asr", asr_answer="슬")
        for i in range(4):
            self.fx.loc.execute(
                "INSERT INTO local_rank15_observation (label_cp,mode,rate_bucket,codes_hash,codes,"
                "source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,"
                "noise_condition) VALUES "
                "(44032,0,'1',?,?,'local',0.9,1,1,?,?,'LEGACY_LABELED','UNMEASURED')",
                (b"\x33" * 32, t3.pack_codes(make_codes(i, 4)), 100 + i, 100 + i),
            )
        self.fx.loc.execute("ANALYZE")
        self.fx.off.execute("ANALYZE")
        exp_conn.execute("ANALYZE")
        with self.fx.reader() as reader:
            plans = reader.explain_gate()
            self.assertGreaterEqual(len(plans), 16)
            for name, plan in plans.items():
                joined = " | ".join(plan).upper()
                self.assertNotIn("USE TEMP B-TREE", joined, f"{name}: {plan}")
            self.assertTrue(any("official_exact_answers" in " ".join(p) for p in plans.values()))
            self.assertTrue(any("idx_local_join_cover" in " ".join(p) for p in plans.values()))
            self.assertTrue(any("idx_error_pattern" in " ".join(p) for p in plans.values()))
            # failing control: an unindexed ORDER BY does show USE TEMP B-TREE
            control = reader.conn.execute(
                "EXPLAIN QUERY PLAN SELECT id FROM official.tokens ORDER BY answer_nfc DESC"
            ).fetchall()
            self.assertIn("USE TEMP B-TREE", " | ".join(str(r[3]) for r in control).upper())

    def test_label_top20_cover_index_matches_expected_order(self) -> None:
        rows = []
        for i in range(30):
            conf = round(0.5 + (i % 7) * 0.07, 4)
            obs = 1 + (i % 5)
            updated = 1000 + i
            codes_hash = bytes([i]) * 32
            rows.append((44032, 0, "1", codes_hash, t3.pack_codes(make_codes(i, 4)), "local", conf, obs, 1,
                         1000, updated, "LEGACY_LABELED", "UNMEASURED"))
        self.fx.loc.executemany(
            "INSERT INTO local_rank15_observation (label_cp,mode,rate_bucket,codes_hash,codes,source,"
            "confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            rows,
        )
        self.fx.loc.execute("ANALYZE")
        expected = sorted(rows, key=lambda r: (-r[6], -r[7], -r[10], r[3]))[:20]
        with self.fx.reader() as reader:
            sql = next(q["sql"] for q in reader.hot_queries() if q["name"] == "local_label_top20")
            got = reader.conn.execute(sql, (0, 44032, "1")).fetchall()
            plan = reader.conn.execute("EXPLAIN QUERY PLAN " + sql, (0, 44032, "1")).fetchall()
            plan_txt = " | ".join(str(r[3]) for r in plan)
            self.assertIn("idx_local_join_cover", plan_txt)
            self.assertNotIn("USE TEMP B-TREE", plan_txt.upper())
        got_tuples = [(r[0], r[1], r[2], bytes(r[3])) for r in got]
        exp_tuples = [(r[6], r[7], r[10], r[3]) for r in expected]
        self.assertEqual(got_tuples, exp_tuples)
        # legacy v2 schema (only idx_local_rank15_obs_lookup) really did need a temp B-tree
        legacy = sqlite3.connect(":memory:")
        legacy.execute(
            "CREATE TABLE o (mode INTEGER, label_cp INTEGER, rate_bucket TEXT, confidence REAL, "
            "obs_count INTEGER, updated_at INTEGER, codes_hash BLOB, source TEXT, confirmed INTEGER, evidence_kind TEXT)"
        )
        legacy.execute("CREATE INDEX idx_local_rank15_obs_lookup ON o(mode,label_cp,rate_bucket)")
        v2_plan = " | ".join(
            str(r[3]) for r in legacy.execute(
                "EXPLAIN QUERY PLAN SELECT confidence,obs_count,updated_at,codes_hash FROM o "
                "WHERE mode=? AND label_cp=? AND rate_bucket=? AND source='local' AND confirmed=1 "
                "AND obs_count>=1 AND evidence_kind='LEGACY_LABELED' "
                "ORDER BY confidence DESC, obs_count DESC, updated_at DESC, codes_hash ASC LIMIT 20",
                (0, 44032, "1"),
            ).fetchall()
        )
        self.assertIn("USE TEMP B-TREE", v2_plan.upper())
        legacy.close()

    def test_snapshot_retry_and_fail_closed(self) -> None:
        blob = make_blob(54)
        writer = t3.open_local_writer(self.fx.local)
        try:
            with self.fx.reader() as reader:
                calls = {"n": 0}

                def write_once() -> int:
                    calls["n"] += 1
                    if calls["n"] == 1:
                        enb.append_local_observation(
                            writer, evidence_key="snap-1", lang="ko", mode="normal",
                            frames_blob=blob, source="on_device_asr", asr_answer="가",
                        )
                        return -1
                    return calls["n"]

                result = reader.read_snapshot(write_once)
                self.assertEqual(result, 2)  # detected data_version change, retried once

                def write_always() -> int:
                    enb.append_local_observation(
                        writer, evidence_key=f"snap-loop-{time.time_ns()}", lang="ko", mode="normal",
                        frames_blob=make_blob(55), source="on_device_asr", asr_answer="나",
                    )
                    return 0

                with self.assertRaises(t3.SnapshotChangedError):
                    reader.read_snapshot(write_always)
        finally:
            writer.close()

    def test_wal_reader_sees_committed_writer_rows(self) -> None:
        blob = make_blob(56, 9)
        enb.append_local_observation(self.fx.loc, evidence_key="wal-1", lang="ko", mode="normal",
                                     frames_blob=blob, source="on_device_asr", asr_answer="가")
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual([r.answer for r in res.rows], ["가"])
            self.assertEqual(res.rows[0].tier, "local_asr")
        # new committed row becomes visible to the next snapshot
        enb.append_local_observation(self.fx.loc, evidence_key="wal-2", lang="ko", mode="normal",
                                     frames_blob=blob, source="on_device_asr", asr_answer="나")
        with self.fx.reader() as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(sorted(r.answer for r in res.rows), ["가", "나"])


class TestPoolMigrationAndNoArg(unittest.TestCase):
    def test_build_official_from_pool_v1_preserves_hash_and_multi_answer(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        d = pathlib.Path(tmp.name)
        pool = d / "main_pool.sqlite"
        conn = sqlite3.connect(str(pool))
        conn.executescript(
            "CREATE TABLE tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, sha256 TEXT NOT NULL UNIQUE, "
            "lang TEXT NOT NULL, label TEXT NOT NULL, codepoint INTEGER, mode TEXT NOT NULL, "
            "noise TEXT NOT NULL DEFAULT 'clean', speed TEXT, stretch_kind TEXT, source TEXT, "
            "synth_ver TEXT, round TEXT, tags TEXT NOT NULL DEFAULT '[]', frames_blob BLOB NOT NULL, "
            "created_at TEXT NOT NULL, origin TEXT, origin_row INTEGER, code_count INTEGER, "
            "frames_sha256 TEXT, pcm_sha256 TEXT, rate_requested REAL, rate_observed REAL, "
            "canonical_id INTEGER, extra TEXT);"
        )
        blob = make_blob(60, 8)
        fsha = hashlib.sha256(blob).hexdigest()
        for i, answer in enumerate(MULTI_ANSWERS):
            conn.execute(
                "INSERT INTO tokens (sha256,lang,label,codepoint,mode,noise,speed,stretch_kind,source,"
                "round,tags,frames_blob,created_at,origin,origin_row,code_count,frames_sha256) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (f"pool-sha-{i}", "ko", answer, ord(answer), "normal", "clean", "1", "none", "test",
                 "r6", '["무노이즈"]', blob, "2026-12-30T00:00:00Z", "WK15OBS2", i, 8, fsha),
            )
        conn.commit()
        conn.close()
        official = d / "official.sqlite"
        summary = t3.build_official_from_pool(pool, official)
        self.assertEqual(summary["rows"], 4)
        self.assertEqual(summary["hash_mismatch"], 0)
        self.assertEqual(summary["integrity"], "ok")
        oconn = sqlite3.connect(str(official))
        got = oconn.execute("SELECT sha256, label, verified_hits, row_kind, frames_sha256 FROM tokens ORDER BY id").fetchall()
        self.assertEqual([r[0] for r in got], [f"pool-sha-{i}" for i in range(4)])
        self.assertEqual([r[2] for r in got], [0, 0, 0, 0])
        self.assertEqual({r[3] for r in got}, {"legacy-observation"})
        self.assertEqual({r[4] for r in got}, {fsha})
        oconn.close()
        with t3.Tier3Reader(official) as reader:
            res = reader.search_exact("ko", "normal", blob)
            self.assertEqual(sorted(r.answer for r in res.rows), sorted(MULTI_ANSWERS))
            reader.explain_gate()

    def test_scripts_exit_zero_without_arguments(self) -> None:
        scripts = ["tier3_join.py", "error_notebook.py", "bench_tier3_join.py"]
        for name in scripts:
            proc = subprocess.run([sys.executable, str(HERE / name)], cwd=str(HERE),
                                  capture_output=True, text=True, timeout=60)
            self.assertEqual(proc.returncode, 0, f"{name} no-arg exit {proc.returncode}: {proc.stderr}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
