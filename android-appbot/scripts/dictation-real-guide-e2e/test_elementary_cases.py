import unittest
from elementary_cases import (ALPHABET,HOLDOUT,CASES,WORKFLOW,authorize_case,complete_archive,
    final_text,recipe,score,synthesize,validate_recipe_manifest)

class ElementaryCasesTest(unittest.TestCase):
    def test_frozen_alphabet_holdout(self):
        self.assertEqual(len(ALPHABET),14)
        self.assertEqual(set(ALPHABET),set(HOLDOUT))
        self.assertNotEqual(ALPHABET,HOLDOUT)
        self.assertEqual(len(CASES),6)
        for case in CASES:
            r=recipe(case)
            self.assertEqual(len(r["units"]),len(r["rates"]))
            self.assertEqual(len(r["gaps_ms"]),len(r["units"])-1)
            if case.endswith("holdout"):
                self.assertEqual((r["speed"],r["pitch"]),(173,67))
                self.assertEqual(r["text"],HOLDOUT)
            elif case.endswith("irregular"):
                self.assertGreater(len(set(r["rates"])),4)
            if "whisper" in case:
                self.assertEqual(r["voice"],"ko+whisper")
                self.assertIn("not natural human whisper",r["scope"])

    def test_case_audio_recipe_retains_bounds_and_lineage(self):
        calls=[]
        def render(voice,speed,pitch,text):
            calls.append((voice,speed,pitch,text))
            return b"\x01\x00"*3200
        def tempo(raw,rate):
            return raw[:max(640,2*round(len(raw)/2/float(rate)))]
        raw,meta=synthesize("cv-whisper-variant-holdout",render,tempo)
        self.assertEqual("".join(c[-1] for c in calls),HOLDOUT)
        self.assertEqual({c[:3] for c in calls},{("ko+whisper",173,67)})
        self.assertEqual(len(meta["segments"]),14)
        self.assertEqual(sum(x["samples"] for x in meta["segments"])+
            16*sum(meta["gaps_ms"])+48000,len(raw)//2)
        self.assertEqual(raw[:32000],bytes(32000))
        self.assertEqual(raw[-64000:],bytes(64000))
        self.assertTrue(all(x["source_sha256"] and x["pcm_sha256"] for x in meta["segments"]))
        self.assertEqual(validate_recipe_manifest("cv-whisper-variant-holdout",
            {"samples":len(raw)//2,"elementary_recipe":meta}),meta)
        meta["segments"][3]["start_sample"]+=1
        with self.assertRaises(RuntimeError):
            validate_recipe_manifest("cv-whisper-variant-holdout",{"samples":len(raw)//2,"elementary_recipe":meta})

    def test_no_silent_invalid_input(self):
        with self.assertRaises(RuntimeError):
            synthesize("cv-normal-connected",lambda *a:bytes(6400),lambda raw,rate:raw)
        with self.assertRaises(RuntimeError):
            synthesize("cv-normal-connected",lambda *a:b"\x01\x00"*3200,lambda raw,rate:b"")

    def test_sequence_score_does_not_accept_partial_or_extra(self):
        self.assertTrue(score(ALPHABET, " ".join(ALPHABET)+".")["exact_sequence"])
        self.assertFalse(score(ALPHABET,ALPHABET[:-1])["exact_sequence"])
        self.assertEqual(score(ALPHABET,ALPHABET[:-1])["edits"],1)
        self.assertEqual(score(ALPHABET,ALPHABET+ALPHABET)["edits"],14)
        self.assertEqual(score(ALPHABET,"")["cer"],1)
        self.assertFalse(score(ALPHABET,ALPHABET.replace("가","카"))["exact_sequence"])
        self.assertTrue(score("가","가")["exact_sequence"])

    def test_conservative_archive_evidence(self):
        c=["익명 : 사하.","익명 : 가나다.","익명 : 가나다."]
        self.assertTrue(complete_archive(c,list(reversed(c)),True,False))
        self.assertFalse(complete_archive(c,c,True,False))
        self.assertFalse(complete_archive(c,c,False,False))
        self.assertFalse(complete_archive(c,list(reversed(c)),True,True))
        self.assertFalse(complete_archive(["가"]*9,["가"]*9,True,False))
        self.assertFalse(complete_archive([],[],True,False))
        self.assertFalse(complete_archive(["익명 : … 가나"],["익명 : … 가나"],True,False))
        self.assertEqual(final_text("익명 : … 가나다. ⓘ"),"가나다.")
        self.assertEqual(final_text("안녕하세요: 가나다."),"안녕하세요: 가나다.")

    def test_dispatch_admission_exact_and_no_default_mutation(self):
        env={"ELEMENTARY_CASE":"cv-normal-connected","GITHUB_EVENT_NAME":"workflow_dispatch",
             "GITHUB_REPOSITORY":"kiexpert/wkappbot-sdk","GITHUB_REF":"refs/heads/main",
             "GITHUB_WORKFLOW_REF":WORKFLOW,"SAME_RUN":"false"}
        def select(proof):
            if proof!={"signed":True}:raise RuntimeError("unknown exact profile")
            return "v"
        self.assertEqual(authorize_case({},None,select,()),"none")
        self.assertEqual(authorize_case(env,{"signed":True},select,("v",)),"cv-normal-connected")
        for key,value in (("GITHUB_EVENT_NAME","pull_request"),("GITHUB_REF","refs/heads/other"),
                          ("GITHUB_REPOSITORY","other/repo"),("GITHUB_WORKFLOW_REF","other"),
                          ("SAME_RUN","true"),("NUMERIC_TELEMETRY_REQUESTED","true"),
                          ("ELEMENTARY_CASE","my_audio")):
            with self.subTest(key=key),self.assertRaises(ValueError):
                authorize_case({**env,key:value},{"signed":True},select,("v",))
        with self.assertRaises(RuntimeError):
            authorize_case(env,{"signed":False},select,("v",))
        with self.assertRaises(ValueError):
            authorize_case(env,{"signed":True},select,())

if __name__=="__main__":
    unittest.main()
