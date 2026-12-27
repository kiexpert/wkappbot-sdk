"""Mocked runner wiring checks only; never contact a device or claim signed QA."""
import contextlib
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from elementary_cases import ALPHABET
import elementary_guide as runner
from renderer_profile import R1546

class ElementaryGuideTest(unittest.TestCase):
    def run_case(self, text=ALPHABET, scrollable=False, live=True, profile=R1546,
                 history=None, enabled=True):
        payload=b"synthetic-not-an-apk"
        digest=hashlib.sha256(payload).hexdigest()
        with tempfile.TemporaryDirectory() as d, contextlib.ExitStack() as stack:
            out=Path(d)/"guide"
            (Path(d)/"signed-candidate-provenance.json").write_text(json.dumps(
                dict(artifact_id=1,build_run_id=2,source_commit="a"*40,version_code=3,apk_sha256=digest)))
            stack.enter_context(patch.object(sys,"argv",["runner","--serial","emulator-5554",
                "--discovery",d+"/disc","--output",str(out),"--apk-sha256",digest,
                "--case","cv-normal-connected"]))
            stack.enter_context(patch.dict(os.environ,{"WK_GUIDE_ELEMENTARY_CASE":
                "cv-normal-connected" if enabled else "none","WK_GUIDE_STREAM_MODEL":"0"}))
            stack.enter_context(patch.object(runner,"check_emulator",lambda s:None))
            stack.enter_context(patch.object(runner,"from_evidence",lambda *a:profile))
            stack.enter_context(patch.object(runner,"adb",lambda s,*args,**k:
                "package:/synthetic.apk" if args[:2]==("shell","pm") else payload))
            stack.enter_context(patch.object(runner,"wait_capture_ready",lambda *a:([],b"")))
            stack.enter_context(patch.object(runner,"ensure_quiet_renderer",lambda *a,**k:None))
            rows=["익명 : "+text+"."] if text else []
            def stream(a,p,case,result,previous):
                result["cases"].append({"case":case,"lexical_during_stream":live,"correct_lexical_during_stream":live})
                return [] if case=="silence" else rows
            mock_stream=stack.enter_context(patch.object(runner,"stream_case",side_effect=stream))
            stack.enter_context(patch.object(runner,"ordinary_stop",lambda *a:rows))
            stack.enter_context(patch.object(runner,"records",lambda *a:
                (list(reversed(rows)) if history is None else history,not scrollable,False)))
            error=None
            try:runner.main()
            except RuntimeError as e:error=str(e)
            result=json.loads((out/"result.json").read_text())
            return result,error,mock_stream.call_count

    def test_raw_only_preview_not_lexical(self):
        self.assertEqual(runner.lexical_from_utterance({"kind":"preview","ordinal":1,"text":""}),[])
        self.assertEqual(runner.lexical_from_utterance({"kind":"preview","ordinal":1,"text":"=FQ"}),[])
        self.assertEqual(runner.lexical_from_utterance({"kind":"preview","ordinal":1,"text":"가나"}),["가나"])

    def test_complete_sequence_and_live_gates_distinct(self):
        result,error,n=self.run_case()
        self.assertIsNone(error)
        self.assertEqual(n,2)
        self.assertTrue(result["strict_pass"])
        self.assertTrue(result["recognition_pass"])
        self.assertTrue(result["archive_complete_observable"])
        self.assertEqual(result["archive_score"]["cer"],0)
        result,error,n=self.run_case(live=False)
        self.assertIsNotNone(error)
        self.assertTrue(result["recognition_pass"])
        self.assertFalse(result["strict_pass"])

    def test_advisory_exact_not_a_graduation(self):
        result,error,n=self.run_case(scrollable=True)
        self.assertIsNotNone(error)
        self.assertTrue(result["archive_score"]["exact_sequence"])
        self.assertFalse(result["archive_complete_observable"])
        self.assertFalse(result["strict_pass"])
        result,error,n=self.run_case(history=["different"])
        self.assertIsNotNone(error)
        self.assertFalse(result["strict_pass"])

    def test_missing_or_extra_units_fail(self):
        for text in ("",ALPHABET[:-1],ALPHABET+ALPHABET):
            with self.subTest(text=text):
                result,error,n=self.run_case(text=text)
                self.assertIsNotNone(error)
                self.assertFalse(result["archive_score"]["exact_sequence"])
                self.assertFalse(result["strict_pass"])

    def test_unapproved_case_or_profile_never_inject(self):
        for args in ({"enabled":False},{"profile":"unknown"}):
            with self.subTest(args=args):
                result,error,n=self.run_case(**args)
                self.assertIsNotNone(error)
                self.assertEqual(n,0)
                self.assertFalse(result["strict_pass"])

if __name__=="__main__":
    unittest.main()
