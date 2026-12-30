"""Offline path and integrity fixtures: no model, media, or network."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from tech_align_paths import options,sha_file,verify_file,write_new,verify_rank_core

class PathsTest(unittest.TestCase):
    def test_noargs(self):
        with patch("sys.argv",["align.py"]):
            self.assertIsNone(options())

    def test_missing_args(self):
        with patch("sys.argv",["align.py","--run"]):
            with self.assertRaises(SystemExit):options()

    def test_digest(self):
        with tempfile.TemporaryDirectory() as t:
            f=Path(t)/"fixture";f.write_bytes(b"numeric")
            self.assertEqual(verify_file(f,sha_file(f)),f)
            with self.assertRaises(ValueError):verify_file(f,"0"*64)

    def test_new_receipt(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"new.json";write_new(p,{"value":2})
            self.assertEqual(json.loads(p.read_text()),{"value":2})
            self.assertEqual(list(Path(t).iterdir()),[p])

    def test_existing_preserved(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"old.json";p.write_bytes(b"keep")
            with self.assertRaises(ValueError):write_new(p,{"value":3})
            self.assertEqual(p.read_bytes(),b"keep")

    def test_link_failure_cleans_own_temp(self):
        with tempfile.TemporaryDirectory() as t:
            with patch("tech_align_paths.os.link",side_effect=OSError("unsupported")):
                with self.assertRaises(OSError):write_new(Path(t)/"new.json",{})
            self.assertEqual(list(Path(t).iterdir()),[])

    def test_rank_core_pin(self):
        root=Path(__file__).resolve().parent
        for name in ("human-tech-aligned-hint-20261230","human-tech-diverse-v2-20261230"):
            self.assertEqual(verify_rank_core(root/name),root/name/"rank15_core.py")
        with tempfile.TemporaryDirectory() as t:
            p=Path(t);(p/"rank15_core.py").write_text("not the pinned core")
            with self.assertRaises(ValueError):verify_rank_core(p)

    def test_default_rank_directory(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t);(p/"rank15_core.py").touch()
            with patch("sys.argv",["align.py","--run","--input-dir",t,"--output",str(p/"new.json")]):
                self.assertEqual(options(default_rank_core_dir=p).rank_core_dir,p)

    def test_distinct_explicit_paths(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t);(p/"rank15_core.py").touch();o=p/"run.json"
            with patch("sys.argv",["align.py","--run","--input-dir",t,"--rank-core-dir",t,"--output",str(o)]):
                self.assertEqual(options().output,o)
            self.assertFalse(o.exists())

if __name__=="__main__":unittest.main()
