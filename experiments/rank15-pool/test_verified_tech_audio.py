"""Offline mutation tests for the rehydration contract; no media or network."""
import copy
import errno
from unittest.mock import patch
import tempfile
import unittest
from pathlib import Path
from verified_tech_audio import by_id, digest, ensure_audio, preflight, run

RAW = b"fLaC"+"non-audio fixture".encode()
URL = "https://datasets-server.huggingface.co/assets/fixture/--/rev/--/default/train/42/a"
D = {"revision":"rev"}
X = {"row_idx":42,"row":{"id":"id","speaker_id":"s","text":"fixture","audio":[{"src":URL}]},"terms":["fixture"]}
P = {"row_idx":42,"source_id_sha":digest(b"id"),"source_group_sha":digest(b"zeroth-source-group:s"),
     "transcript_sha":digest(b"fixture"),"eligible_terms":["fixture"]}
E = {"row_idx":42,"bytes":len(RAW),"source_sha":digest(RAW)}
ROW = (42,URL,len(RAW),digest(RAW))

class GuardTest(unittest.TestCase):
    def test_good_preflight(self):
        self.assertEqual(preflight(D,[P],[E],[X]),[ROW])

    def test_duplicate(self):
        with self.assertRaises(ValueError):by_id([P,P])

    def test_missing(self):
        with self.assertRaises(ValueError):preflight(D,[P],[],[X])

    def test_identity(self):
        x=copy.deepcopy(X);x["row"]["id"]="different"
        with self.assertRaises(ValueError):preflight(D,[P],[E],[x])

    def test_url(self):
        x=copy.deepcopy(X);x["row"]["audio"][0]["src"]=URL.replace("datasets-server.huggingface.co","example.com")
        with self.assertRaises(ValueError):preflight(D,[P],[E],[x])

    def test_corrupt_download_never_written(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)
            with self.assertRaises(ValueError):ensure_audio(p,ROW,lambda *_:b"fLaC"+b"x"*(len(RAW)-4))
            self.assertEqual(list(p.iterdir()),[])

    def test_valid_download_and_cache(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)
            self.assertEqual(ensure_audio(p,ROW,lambda *_:RAW),"verified")
            self.assertEqual(ensure_audio(p,ROW,lambda *_:self.fail("cache called download")),"cached")
            self.assertEqual((p/"audio-42.flac").read_bytes(),RAW)

    def test_corrupt_cache_preserved_and_no_download(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t);f=p/"audio-42.flac";f.write_bytes(b"wrong")
            with self.assertRaises(ValueError):ensure_audio(p,ROW,lambda *_:self.fail("download on bad cache"))
            self.assertEqual(f.read_bytes(),b"wrong")

    def test_wrong_known_design_stops_before_private_read(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t);folder=p/"korean-tech-train-20261230";folder.mkdir()
            (folder/"design.json").write_text("{}",encoding="utf-8")
            with self.assertRaisesRegex(ValueError,"committed receipt pin mismatch"):
                run(folder,p/"cache",p/"private-does-not-exist")
            self.assertFalse((p/"cache").exists())

    def test_unsupported_hardlink_fails_closed(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)
            with patch("verified_tech_audio.os.link",side_effect=OSError(errno.EOPNOTSUPP,"unsupported")):
                with self.assertRaisesRegex(ValueError,"atomic hard-link support"):
                    ensure_audio(p,ROW,lambda *_:RAW)
            self.assertEqual(list(p.iterdir()),[])

    def test_absent_revision_receipts(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)
            with self.assertRaisesRegex(ValueError,"no committed acquisition receipt"):run(p/"korean-tech-train-v3-20261230",p/"cache",p/"private")
            self.assertFalse((p/"cache").exists())

if __name__=="__main__":
    unittest.main()
