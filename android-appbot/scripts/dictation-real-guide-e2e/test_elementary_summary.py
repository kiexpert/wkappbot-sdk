import copy
import hashlib
import unittest
from elementary_cases import CASES,recipe,score,synthesize
from elementary_summary import summarize

def fake_reports():
    # Stand-in records only to verify summary refuses incomplete/mixed results.
    out=[]
    for name in CASES:
        def render(v,s,p,t):
            seed=hashlib.sha256(f"{name}/{v}/{s}/{p}/{t}".encode()).digest()
            return seed*200
        raw,meta=synthesize(name,render,lambda raw,rate:raw[:max(640,2*round(len(raw)/2/float(rate)))])
        text=recipe(name)["text"]
        row="익명 : "+text+"."
        cand={"artifact_id":1,"build_run_id":2,"source_commit":"a"*40,"version_code":3,"apk_sha256":"b"*64}
        out.append({"case":name,"complete":True,"strict_pass":True,"signed_candidate":cand,
            "apk_sha256":"b"*64,"profile":"exact-test-only","optional_model_files_ready":False,
            "compact_rows_newest_first":[row],"history_rows":[row],"history_non_scrollable":True,
            "history_navigation":False,"archive_complete_observable":True,
            "archive_score":score(text,text+"."),
            "cases":[{"case":"silence","silence_pass":True,"settled_rows":[],
                "pcm_events":[{"case":"silence","event":e,"monotonic_ns":i+1}
                    for i,e in enumerate(("synthesis_start","synthesis_end","stream_start","stream_end"))],
                "observations":[{"ns":3,"utterance_kind":"quiet","ordinal":None,
                    "lexical_bodies":[],"visible_rows":[]}]},
                {"case":name,"complete":True,"first_lexical_observed_ms":0.000001,
                "observations":[{"ns":11,"utterance_kind":"preview","ordinal":1,
                    "lexical_bodies":[text[:2]],"visible_rows":[]}],
                "lexical_during_stream":True,"correct_lexical_during_stream":True,"pcm_events":[{"event":"synthesis_start","case":name},
                    {"event":"synthesis_end","case":name,"sample_rate":16000,"samples":len(raw)//2,
                     "pcm_sha256":hashlib.sha256(raw).hexdigest(),"elementary_recipe":meta},
                    {"event":"stream_start","case":name,"monotonic_ns":10},{"event":"stream_end","case":name,"monotonic_ns":12}]}]})
    return out

class ElementarySummaryTest(unittest.TestCase):
    def test_complete_same_candidate_suite(self):
        res=summarize(fake_reports())
        self.assertTrue(res["controlled_realtime_pass"])
        self.assertEqual(res["complete_archive_case_count"],6)
        self.assertEqual(res["holdout_recipe_digest_overlap"],0)

    def test_partial_duplicate_mixed_invalid_refused(self):
        reports=fake_reports()
        for bad in (reports[:-1],reports[:-1]+reports[:1]):
            with self.assertRaises(ValueError):summarize(bad)
        for modify in (
            lambda x:x["signed_candidate"].update(version_code=99),
            lambda x:x.update(optional_model_files_ready=True),
            lambda x:x.update(archive_complete_observable=False),
            lambda x:x["archive_score"].update(edited=17),
            lambda x:x.update(strict_pass=False),
            lambda x:x["cases"][0].update(silence_pass=False),
            lambda x:x["cases"][0]["observations"][0].update(ordinal=2),
            lambda x:x["cases"][1].pop("observations"),
            lambda x:x["cases"][1]["observations"][0].update(lexical_bodies=["=FQ"]),
            lambda x:x["cases"][1].update(first_lexical_observed_ms=99)):
            bad=copy.deepcopy(reports);modify(bad[-1])
            with self.assertRaises(ValueError):summarize(bad)

    def test_identical_heldout_digest_no_graduation(self):
        reports=fake_reports()
        known=reports[0]["cases"][1]["pcm_events"][1]["elementary_recipe"]["segments"][0]["source_sha256"]
        heldout=next(r for r in reports if r["case"].endswith("holdout"))
        heldout["cases"][1]["pcm_events"][1]["elementary_recipe"]["segments"][0]["source_sha256"]=known
        result=summarize(reports)
        self.assertFalse(result["controlled_sequence_pass"])
        self.assertGreater(result["holdout_recipe_digest_overlap"],0)
if __name__=="__main__":unittest.main()
