"""Source-only exact r1546 actual streaming layout regression, no emulator claim."""
import unittest
from renderer_profile import (R1546,VAD,DENSITY,PACKAGE,SIGNER,select_profile,renderer_ready,
    quiet_ready,quality_sample,expected_word,renderer_route)
from utterance_observation import observe,verdict
from test_utterance_observation import guide,n

def lane_guide(lanes,ordinal=2,status="마이크 활성 · 모노(경로 없음) · 정상"):
    root,card=guide("preview",ordinal,"",status=status)
    body=next(x for x in card.iter("node") if x.get("resource-id")=="dictation_live_horizontal_body")
    for lane,body_text in lanes:
        n(body,"dictation_live_lane_"+lane,body_text)
    return root,card

def sample(ns,kind="quiet",ordinal=None,body="",lanes=None):
    root,_=lane_guide(lanes,ordinal) if lanes is not None else guide(kind,ordinal,body)
    return quality_sample(list(root.iter("node")),ns,R1546)

class SignedStreamProfileTest(unittest.TestCase):
    def test_exact_identity_only(self):
        p={"source_repository":"kiexpert/wkappbot-sdk","expected_signer_sha256":SIGNER,
           "source_commit":"39af0c138c15fdd79ab954791a0ca27d39cafc79","version_code":1546,
           "apk_sha256":"fbc49edbf65ff0a0439e92e14ce9a2992f97f913fb3f417e7ffb99e92c1aa324"}
        self.assertEqual(select_profile(p,p["apk_sha256"]),R1546)
        for key,val in (("source_commit","f"*40),("version_code",1547),("apk_sha256","f"*64),("expected_signer_sha256","f"*64)):
            with self.subTest(key=key),self.assertRaises(RuntimeError):select_profile(dict(p,**{key:val}))
    def test_compact_ready_route_exact_same_and_quiet(self):
        root,_=guide();nodes=list(root.iter("node"))
        self.assertTrue(quiet_ready(nodes,R1546))
        self.assertEqual(renderer_route(nodes,R1546),"Guide 입력: 모노(경로 없음)")
        for route in ("스테레오 확인 중","채널 확인 중·인식0번","입력 접근 거부"):
            root,_=guide(status="마이크 활성 · "+route+" · 정상")
            self.assertFalse(renderer_ready(list(root.iter("node")),R1546))
    def test_actual_lanes_same_parent_and_no_fake_acoustic_tail(self):
        root,card=lane_guide([("center","… 회의 서비스")])
        u=observe(list(card.iter("node")),allow_lanes=True)
        self.assertEqual(u,{"kind":"preview","ordinal":2,"text":"회의 서비스","codes":[],"lanes":{"center":"회의 서비스"}})
        self.assertNotIn("lanes",observe(list(card.iter("node")))) # r1510 untouched, no lane claim.
        root,_=lane_guide([("left","회"),("right","의")])
        s=quality_sample(list(root.iter("node")),20,R1546)
        self.assertEqual(s["preview_bodies"],["회","의"])
    def test_lane_ambiguity_fails_closed(self):
        for ls in ([("fake","회의")],[("center","회의"),("center","서비스")],[("left","=Aw")],[("center","(인식 중)")]):
            with self.subTest(lanes=ls):
                _,card=lane_guide(ls)
                self.assertEqual(observe(list(card.iter("node")),allow_lanes=True)["kind"],"ambiguous")
        _,card=lane_guide([("center","회의")]);body=next(x for x in card.iter("node") if x.get("resource-id")=="dictation_live_horizontal_body")
        body.set("text","flat")
        self.assertEqual(observe(list(card.iter("node")),allow_lanes=True)["kind"],"ambiguous")
        _,card=lane_guide([("center","회의")]);n(card,"dictation_live_lane_right","서비스")
        self.assertEqual(observe(list(card.iter("node")),allow_lanes=True)["kind"],"ambiguous")
        _,card=lane_guide([("center","회의")],ordinal=None)
        self.assertEqual(observe(list(card.iter("node")),allow_lanes=True)["kind"],"ambiguous")
    def test_one_acoustic_tail_follows_the_newest_word_and_is_not_a_word(self):
        _,card=lane_guide([("left","회의"),("right","서비스 =Aw")])
        u=observe(list(card.iter("node")),allow_lanes=True)
        self.assertEqual(u["lanes"],{"left":"회의","right":"서비스"});self.assertEqual(u["text"],"회의 서비스")
        for ls in ([("left","회의 =Aw"),("right","서비스 =Aw")],[("center","회의 =invalid")],[("center","=Aw 회의")]):
            with self.subTest(lanes=ls):
                _,card=lane_guide(ls)
                self.assertEqual(observe(list(card.iter("node")),allow_lanes=True)["kind"],"ambiguous")
    def proof(self,samples):
        return verdict(samples,10,70,80,("회의",),expected_word,1,True,False,("언논 1 : 회의 서비스",),require_lanes=True)
    def test_actual_streaming_lexical_revisions_and_retirement(self):
        prior=[sample(20,"progress",2,"=Aw"),sample(30,"progress",2,"=AwM")]
        stream=[sample(40,ordinal=2,lanes=[("center","회의")]),
                sample(60,ordinal=2,lanes=[("center","회의 서비스")]),sample(85)]
        self.assertTrue(self.proof(prior+stream)["pass"])
        moved=[sample(40,ordinal=2,lanes=[("left","회의")]),
               sample(60,ordinal=2,lanes=[("right","회의")]),sample(85)]
        self.assertFalse(self.proof(prior+moved)["criteria"]["streaming_lane_word_revisions"])
        fallback=[sample(40,"preview",2,"회의 =Aw"),sample(60,"preview",2,"회의 서비스 =AwM"),sample(85)]
        self.assertFalse(self.proof(prior+fallback)["criteria"]["streaming_lane_word_revisions"])
        self.assertFalse(self.proof(prior[:1]+stream)["criteria"]["acoustic_code_revisions"])
        self.assertFalse(self.proof(prior+stream[:-1]+[sample(65),stream[1],sample(85)])["criteria"]["ordinal_no_reappearance"])
if __name__=="__main__":unittest.main()
