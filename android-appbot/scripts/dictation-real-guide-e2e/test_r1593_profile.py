"""Source-level XML fixtures only. Never execute an APK, identify a speaker, or simulate a passed device."""
import unittest,xml.etree.ElementTree as ET
from renderer_profile import R1593,R1593_KEY,R1593_PROOF,SIGNER,select_profile,quality_sample,renderer_ready,quiet_ready
from latest_utterance_observation import observe_multi
from normal_onboarding import stream_model_control
from telemetry_dispatch import numeric_mode,streaming_mode
from test_telemetry_dispatch import env
from test_stream_model_ready import screen
from elementary_cases import authorize_case
from elementary_guide import lexical_from_utterance

def add(parent,tag,text="",**extra):
    attrs={"resource-id":tag,"text":text,"package":"kr.kivilab.appbot",**extra}
    return ET.SubElement(parent,"node",attrs) if parent is not None else ET.Element("node",attrs)

def proof():
    source,version,apk=R1593_KEY
    return dict(R1593_PROOF,source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER,
        source_commit=source,version_code=version,apk_sha256=apk)

def make_screen():
    root=add(None,"home_dictation_card")
    h=add(root,"dictation_guide_header")
    add(h,"dictation_guide_current_state","마이크 활성 · 모노 · 정상")
    add(h,"dictation_stop_capture","속삭속기 중지",enabled="true")
    return root,add(None,"appbot_guide_tab")

def row(root,ordinal,text,speaker="화자 확인 중",kind="preview",lanes=False):
    w=add(root,"dictation_live_utterance_"+str(ordinal)) if ordinal is not None else root
    r=add(w,"local_dictation_live_"+kind)
    add(r,"local_dictation_live_speaker_label",speaker+" : ")
    b=add(r,"dictation_live_horizontal_body",text if not lanes else "")
    if lanes:add(b,"dictation_live_lane_center",text)
    return r

class LatestProfile(unittest.TestCase):
    def test_exact_candidate_all_fields_and_separate_optional(self):
        self.assertEqual(select_profile(proof()),R1593)
        for k,v in proof().items():
            bad=dict(proof(),**{k:"wrong"})
            with self.assertRaises(RuntimeError):select_profile(bad)
        self.assertEqual(streaming_mode(env(STREAM_MODEL_REQUESTED="true"),proof()),1)
        with self.assertRaises(ValueError):numeric_mode(env(NUMERIC_TELEMETRY_REQUESTED="true"),proof())
        with self.assertRaises(ValueError):authorize_case({},proof(),select_profile,(R1593,))

    def test_multiple_source_wrappers_not_assigned_identity(self):
        root,guide=make_screen()
        row(root,3,"가나 (교정중...)",speaker="화자 1",lanes=True)
        row(root,5,"다라",speaker="화자 확인 중",lanes=True)
        row(root,None,"(대기 중)…",speaker="언논",kind="progress")
        n=[guide,*root.iter("node")]
        self.assertTrue(renderer_ready(n,R1593))
        self.assertFalse(quiet_ready(n,R1593))
        u=quality_sample(n,10,R1593)["utterance"]
        self.assertEqual(u["ordinals"],[3,5])
        self.assertIsNone(u["ordinal"])
        self.assertEqual(lexical_from_utterance(u),["가나","다라"])
        self.assertEqual(quality_sample(n,10,R1593)["preview_bodies"],["가나","다라"])

    def test_neutral_raw_code_and_ambiguous_identity_fail(self):
        root,guide=make_screen();row(root,3,"(=FQ)",lanes=True)
        u=observe_multi(list(root.iter("node")))
        self.assertEqual(lexical_from_utterance(u),[])
        row(root,3,"가",lanes=True)
        self.assertEqual(observe_multi(list(root.iter("node")))["kind"],"ambiguous")
        root,guide=make_screen();row(root,None,"fake",kind="preview")
        self.assertEqual(observe_multi(list(root.iter("node")))["kind"],"ambiguous")
        root,guide=make_screen();row(root,None,"(대기 중)…",speaker="언논",kind="progress")
        self.assertTrue(quiet_ready([guide,*root.iter("node")],R1593))

    def test_new_genuine_model_labels_never_reuse_old(self):
        for text,state in (("실시간 단어·화자 모델 받기 (약 161MB)","download"),
            ("화자 구분 모델 받기 (약 29MB)","download"),("화자 구분 모델 받는 중 64%","downloading"),
            ("실시간 단어·화자 모델 준비됨","files_ready"),("실시간 단어 모델 준비됨","unavailable")):
            self.assertEqual(stream_model_control(screen(text),R1593)[0],state)
        self.assertEqual(stream_model_control(screen("실시간 단어·화자 모델 준비됨",duplicate=True),R1593)[0],"unavailable")
if __name__=="__main__":unittest.main()
