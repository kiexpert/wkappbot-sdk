"""Verify exact experimental APK review assets, including AAPT2 gzip materialization."""
import gzip
import hashlib
import json
import sqlite3
import sys
import tempfile
import zipfile
from pathlib import Path

PREFIX = "assets/dictation-candidates/"
WORD_SOURCE = "public-word-review-v1.sqlite.gz"
WORD_ASSET = "public-word-review-v1.sqlite"
RANK15_SHA = "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff"
WORD_GZIP_SHA = "1d3f1e8b725f6e878dc8cff69e61c08d6552e847c6b06406d6dfe05131d96d37"
OBS_SHA = "0445d4f3c9ca7f9148669ab5c510abc640ed21f8ebdc4de117b5157e8c337bff"
OBS_MANIFEST_SHA = "c26d1ae84d29a6cf8404ae4f70ce7c5ebebfc54848db0b09aec24306dc0d5501"
OBS_ASSET = "rank15-observations-v1.bin"
OBS_MANIFEST = "rank15-observations-v1.json"
WORD_SHA = "42538c98fe7e70a29bdaee5b7f403b8f3913ee81d551b07f341e97ba64322923"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify_sqlite(raw):
    with tempfile.TemporaryDirectory() as d:
        path = Path(d) / WORD_ASSET
        path.write_bytes(raw)
        db = sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)
        try:
            db.execute("pragma query_only=on")
            assert db.execute("pragma integrity_check").fetchone() == ("ok",)
            assert not db.execute("pragma foreign_key_check").fetchall()
            assert db.execute("pragma user_version").fetchone() == (1,)
            assert db.execute("select count(*),sum(auto_accept),sum(human_confirmed) from reference").fetchone() == (1352, 0, 0)
            assert db.execute("select count(*),sum(canonical_user_label) from label").fetchone() == (49, 0)
            assert db.execute("select count(*) from approved_trend16_review").fetchone() == (96,)
            assert db.execute("select count(*) from experimental_word_review").fetchone() == (1352,)
            assert db.execute("select count(*) from ambiguity_group where auto_mapping<>0").fetchone() == (0,)
            assert db.execute("select value from metadata where key='auto_accept'").fetchone() == ("0",)
        finally:
            db.close()


def verify(apk, source_dir):
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        expected_source = {"rank15-public-syllables-v2.json", "rank15-public-syllables-v2.bin",
                           "public-word-review-v1.json", "review-bundle-index-v1.json", WORD_SOURCE, OBS_ASSET, OBS_MANIFEST}
        assert {p.name for p in source_dir.iterdir() if p.is_file()} == expected_source
        # Observed on actual #1331 AAPT2 build: .gz source is inflated and suffix stripped.
        expected_apk = (expected_source - {WORD_SOURCE}) | {WORD_ASSET}
        actual = {n.removeprefix(PREFIX) for n in names if n.startswith(PREFIX) and not n.endswith("/")}
        assert actual == expected_apk, (actual, expected_apk)
        for filename in expected_apk:
            name = PREFIX + filename
            assert names.count(name) == 1, name
            if filename != WORD_ASSET:
                assert z.read(name) == (source_dir / filename).read_bytes(), name
        rank = json.loads(z.read(PREFIX + "rank15-public-syllables-v2.json"))
        rank_bytes = z.read(PREFIX + "rank15-public-syllables-v2.bin")
        assert rank["scope"] == "SYNTHETIC_CANDIDATE_ONLY" and rank["auto_accept"] == 0
        assert (rank["labels"], rank["observations"]) == (619, 4770)
        assert len(rank_bytes) == rank["size"] == 299504 and sha(rank_bytes) == rank["sha256"] == RANK15_SHA
        print("PASS: exact 619-label/4770-rank synthetic review-only APK asset")
        index = json.loads(z.read(PREFIX + "review-bundle-index-v1.json"))
        assert index["schema"] == "experimental-dictation-review-bundle-v1"
        assert not index["runtime_default_changed"] and index["auto_accept"] == 0
        sections = index["sections"]
        assert len(sections) == 3 and {s["id"] for s in sections} == {"rank15-syllable-v2", "public-word-review-v1", "rank15-observations-v1"}
        assert {(s["labels"], s["references"]) for s in sections} == {(619, 4770), (49, 1352), (413, 798)}
        assert {s[k] for s in sections for k in ("asset", "manifest")} == expected_apk - {"review-bundle-index-v1.json"}
        assert next(s for s in sections if s["id"] == "public-word-review-v1")["source_asset"] == WORD_SOURCE
        obs = json.loads(z.read(PREFIX + OBS_MANIFEST))
        obs_bytes = z.read(PREFIX + OBS_ASSET)
        assert len(obs_bytes) == obs["size"] == 130044 and sha(obs_bytes) == obs["sha256"] == OBS_SHA
        assert obs_bytes[:12] == b"WK15OBS1" + bytes.fromhex("e2032604")
        assert obs["schema"] == "WK15OBS1" and obs["scope"] == "SYNTHETIC_AND_PUBLIC_HUMAN_REVIEW_ARCHIVE_ONLY"
        assert (obs["labels"], obs["observations"], obs["unique_code_objects"]) == (413, 1062, 994)
        assert (obs["training_gallery_links"], obs["archive_only_links"]) == (798, 264)
        assert all(obs[n] == 0 for n in ("auto_accept", "raw_audio_rows", "private_user_rows"))
        section = next(s for s in sections if s["id"] == "rank15-observations-v1")
        assert (section["archival_observations"], section["total_observations"]) == (264, 1062)
        assert obs["pinned_original_rank_bank_sha256"] == RANK15_SHA
        assert obs["source_models"] == ["eSpeak-NG npm1.0.2 GPL-3.0-or-later",
                                       "Wikimedia Commons HappyMidnight CC BY-SA 4.0; human filename labels"]
        assert obs["generator_archive_sha256"] == "01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05"
        assert obs["source_observation_counts"] == [962, 100]
        assert sha(z.read(PREFIX + OBS_MANIFEST)) == OBS_MANIFEST_SHA
        assert (obs["human_labels"], obs["human_reference_candidates"], obs["human_speed_diagnostics"]) == (20, 60, 40)
        assert obs["human_canonical_mappings"] == 0 and obs["human_derivative_license"] == "CC BY-SA 4.0"
        assert len(obs["human_rows"]) == 100 and all(r["canonical_id"] == 0 for r in obs["human_rows"])
        assert (section["legacy_observations"], section["human_reference_candidates"], section["human_speed_diagnostics"]) == (962, 60, 40)
        print("PASS: exact 962 synthetic + 100 public human review archive, split, attribution and digests")
        word = json.loads(z.read(PREFIX + "public-word-review-v1.json"))
        compressed = (source_dir / WORD_SOURCE).read_bytes()
        assert len(compressed) == 3463680 and sha(compressed) == WORD_GZIP_SHA
        raw = gzip.decompress(compressed)
        assert len(raw) == word["asset_bytes"] == 7159808 and sha(raw) == word["asset_sha256"] == WORD_SHA
        gzip_manifest = word["lossless_transport_variants"]["gzip"]
        assert gzip_manifest == {"file": WORD_SOURCE, "bytes": len(compressed), "sha256": WORD_GZIP_SHA, "decompress_sha256": WORD_SHA}
        assert word["runtime_asset_expected_path"] == PREFIX + WORD_ASSET
        assert z.read(PREFIX + WORD_ASSET) == raw
        assert (word["labels"], word["references"]) == (49, 1352)
        assert all(word[n] == 0 for n in ("auto_accept", "holdout_rows", "raw_audio_rows", "canonical_user_data_rows"))
        assert word["default_recognition_changed"] is False
        verify_sqlite(raw)
        print("PASS: exact source gzip and materialized APK SQLite (49 labels/1352 refs), schema/integrity/FK verified")


def self_test():
    """No arguments: check the committed assets in an APK-shaped zip, then prove that a damaged copy is refused."""
    source_dir = Path(__file__).resolve().parents[2] / "android-appbot/app/src/main" / PREFIX
    files = {p.name: p.read_bytes() for p in source_dir.iterdir() if p.is_file()}
    files[WORD_ASSET] = gzip.decompress(files.pop(WORD_SOURCE))
    with tempfile.TemporaryDirectory() as d:
        def pack(name, damaged=None):
            path = Path(d) / name
            with zipfile.ZipFile(path, "w") as z:
                for asset, data in files.items():
                    z.writestr(PREFIX + asset, data[:-1] + bytes([data[-1] ^ 1]) if asset == damaged else data)
            return path

        verify(pack("good.zip"), source_dir)
        for asset in (OBS_ASSET, WORD_ASSET):
            try:
                verify(pack("bad.zip", asset), source_dir)
            except AssertionError:
                print(f"PASS: a damaged {asset} is refused")
            else:
                raise SystemExit(f"FAIL: a damaged {asset} was accepted")


if __name__ == "__main__":
    if len(sys.argv) == 1:
        self_test()
        sys.exit(0)
    assert len(sys.argv) == 3, "usage: verify_apk.py APK EXACT_SOURCE_ASSET_DIR"
    verify(Path(sys.argv[1]), Path(sys.argv[2]))
