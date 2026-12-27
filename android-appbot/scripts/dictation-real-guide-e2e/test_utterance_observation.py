"""Source-only XML regressions. Actual signed emulator evidence is still required."""
import base64
import unittest
import xml.etree.ElementTree as ET

from renderer_profile import (VAD,DENSITY,PACKAGE,SIGNER,select_profile,renderer_ready,
    quiet_ready,quality_sample,expected_word)
from utterance_observation import acoustic,observe,verdict,body_evidence,added_archive_rows,PREFIX


def n(parent,tag="",text="",**attrs):
    return ET.SubElement(parent,"node",{"resource-id":tag,"text":text,"package":PACKAGE,**attrs})


def guide(kind="quiet",ordinal=None,body="",speaker="언논 1 : ",status="마이크 활성 · 모노(경로 없음) · 정상"):
    root=ET.Element("hierarchy")
    n(root,"appbot_guide_tab","가이드")
    card=n(root,"home_dictation_card")
    header=n(card,"dictation_guide_header")
    n(header,"dictation_guide_current_state",status)
    n(header,"dictation_stop_capture","받아쓰기 중지",enabled="true")
    if kind!="quiet":
        parent=n(card,PREFIX+str(ordinal)) if ordinal is not None else card
        row=n(parent,"local_dictation_live_preview" if kind=="preview" else "local_dictation_live_progress")
        n(row,"local_dictation_live_speaker_label",speaker)
        n(row,"dictation_live_horizontal_body",body)
    return root,card


def sample(ns,kind="quiet",ordinal=None,body=""):
    root,_=guide(kind,ordinal,body)
    return quality_sample(list(root.iter("node")),ns,VAD)


def proof(samples,prior=None,require_next=False,silence=False,new_rows=("익명 : 회의",)):
    return verdict(samples,10,70,None if silence else 80,("회의",),expected_word,
        prior,require_next,silence,new_rows)


class VADObservationTest(unittest.TestCase):
    def test_exact_signed_identity_only(self):
        p={"source_repository":"kiexpert/wkappbot-sdk","expected_signer_sha256":SIGNER,
           "source_commit":"dfe3d9e1a2722b2c5f995234d9929419ca005c12","version_code":1510,
           "apk_sha256":"9443d8cdfc346735b6d912ee1e80ac8691d1b03fdf704103dc1309895066d056"}
        self.assertEqual(select_profile(p,p["apk_sha256"]),VAD)
        for key,value in (("source_commit","a"*40),("version_code",1511),("apk_sha256","a"*64),("expected_signer_sha256","a"*64)):
            with self.subTest(key=key),self.assertRaises(RuntimeError):select_profile(dict(p,**{key:value}))

    def test_quiet_settle_exact_profile_only_and_neutral_has_no_ordinal(self):
        root,_=guide()
        nodes=list(root.iter("node"))
        self.assertTrue(renderer_ready(nodes,VAD));self.assertTrue(quiet_ready(nodes,VAD))
        self.assertFalse(renderer_ready(nodes,DENSITY));self.assertFalse(quiet_ready(nodes,DENSITY))
        got=sample(20,"progress",None,"미확정 음향 · =Aw")["utterance"]
        self.assertEqual(got,{"kind":"neutral","ordinal":None,"text":"","codes":[["▃"]]})
        root,_=guide("progress",None,"미확정 음향 · =Aw")
        self.assertFalse(quiet_ready(list(root.iter("node")),VAD))
        root,_=guide(status="마이크 활성 · 모노(경로 없음) · 입력 누락")
        self.assertFalse(renderer_ready(list(root.iter("node")),VAD))

    def test_actual_ancestor_required_no_detached_or_ambiguous_or_opaque_speaker(self):
        for ordinal in ("0","-1","01","abc",str(1<<63)):
            with self.subTest(ordinal=ordinal):
                root,_=guide("progress",ordinal,"=Aw")
                self.assertEqual(quality_sample(list(root.iter("node")),20,VAD)["utterance"]["kind"],"ambiguous")
        root,card=guide("preview",1,"회의",speaker="화자 7 :")
        self.assertFalse(renderer_ready(list(root.iter("node")),VAD))
        root,card=guide("progress",1,"=Aw")
        wrapper=next(x for x in card if x.get("resource-id")==PREFIX+"1")
        row=list(wrapper)[0];wrapper.remove(row);card.append(row)
        self.assertEqual(observe(list(card.iter("node")))["kind"],"ambiguous")
        root,card=guide("progress",1,"=Aw");n(card,PREFIX+"2")
        self.assertEqual(observe(list(card.iter("node")))["kind"],"ambiguous")
        self.assertEqual(sample(20,"preview",None,"회의")["utterance"]["kind"],"ambiguous")

    def test_canonical_code_decode_not_fake_words_or_timing(self):
        self.assertEqual(acoustic("Aw"),"▃")
        self.assertIsNone(acoustic("Aw=="));self.assertIsNone(acoustic("Zm9v"));self.assertIsNone(acoustic("A"))
        code=base64.urlsafe_b64encode(bytes((241,0x33,0x34))).decode().rstrip("=")
        self.assertEqual(acoustic(code),"▃▃▃▄")
        for body in ("(인식 중) · 추정 박자 100ms · 회의 =Aw",
                     "(음향 수집 중 · 인식 중) · 추정 박자 220ms · 회의 =BA",
                     "회의 =invalid"):
            self.assertEqual(body_evidence(body,True)[0],"회의")
        self.assertEqual(body_evidence("(인식 중) · =Aw",True)[0],"")

    def successful(self,ordinal=2):
        return [sample(15,"progress",None,"미확정 음향 · =Aw"),
            sample(20,"progress",ordinal,"(음향 수집 중) · =Aw"),
            sample(30,"progress",ordinal,"=AwM"),
            sample(40,"preview",ordinal,"(인식 중) · 회의 =AwM"),
            sample(60,"preview",ordinal,"회의 서비스 =AwM"),sample(85)]

    def test_distinct_real_same_ordinal_progress_word_and_retirement(self):
        result=proof(self.successful(),prior=1,require_next=True)
        self.assertTrue(result["pass"],result)
        self.assertEqual(result["ordinals"],[2]);self.assertEqual(result["distinct_preview_texts"],["회의","회의 서비스"])
        self.assertEqual(result["canonical_code_revisions"],2)
        self.assertIn("temporal",result["archive_link"])

    def test_status_code_change_is_not_word_revision_and_missing_or_stale_fail(self):
        samples=self.successful()
        samples[4]=sample(60,"preview",2,"(음향 검토 중) · 추정 박자 180ms · 회의 =BA")
        self.assertFalse(proof(samples)["criteria"]["distinct_recognized_hypotheses"])
        self.assertFalse(proof(self.successful()[3:])["criteria"]["vad_progress_before_preview"])
        self.assertFalse(proof(self.successful(),prior=2,require_next=True)["criteria"]["next_utterance_ordinal"])
        self.assertFalse(proof(self.successful(),prior=None,require_next=True)["criteria"]["next_utterance_ordinal"])
        self.assertFalse(proof(self.successful()[:-1])["criteria"]["ordinal_retired_after_final"])
        self.assertFalse(proof(self.successful()+[sample(90,"preview",2,"회의")])["criteria"]["ordinal_retired_after_final"])
        self.assertFalse(proof(self.successful(),new_rows=("중복","중복"))["criteria"]["nonduplicate_new_archive_rows"])

    def test_reappearance_after_any_observed_gap_before_final_fails_continuity(self):
        for gap in (sample(35),sample(35,"progress",None,"미확정 음향 · =Aw"),
                    sample(35,"progress",3,"=Aw")):
            with self.subTest(gap=gap["utterance"]["kind"]):
                samples=self.successful()
                samples.insert(3,gap)
                self.assertFalse(proof(samples)["criteria"]["ordinal_no_reappearance"])

    def test_archive_delta_preserves_multiplicity_not_membership(self):
        self.assertEqual(added_archive_rows(["old"],["old","old","new"]),["old","new"])
        actual=added_archive_rows(["old"],["old","old","old"])
        self.assertEqual(actual,["old","old"])
        self.assertFalse(proof(self.successful(),new_rows=actual)["criteria"]["nonduplicate_new_archive_rows"])

    def test_silence_observed_without_ordinal_and_no_observation_is_not_pass(self):
        self.assertTrue(proof([sample(20),sample(50)],silence=True)["pass"])
        self.assertFalse(proof([],silence=True)["pass"])
        self.assertFalse(proof([sample(20,"progress",1,"=Aw")],silence=True)["pass"])


if __name__=="__main__":
    unittest.main()
