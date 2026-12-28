"""Pure host regression tests. No physical or virtual device is accessed."""
import unittest,xml.etree.ElementTree as ET
from renderer_profile import *
from guide_e2e import active,returned_guide,onboarding_active_proof,capture_ready,has_required_grants

def n(parent,tag="",text="",enabled="true",package=PACKAGE):
 return ET.SubElement(parent,"node",{"resource-id":tag,"text":text,"enabled":enabled,"package":package})
def actual(state="마이크 활성 · 모델 준비됨",queue=NORMAL,stop=True,enabled="true",live=True,route="현재 입력: 모노"):
 root=ET.Element("node",{"package":PACKAGE})
 n(root,"appbot_guide_tab");n(root,text="고급 설정")
 card=n(root,"home_dictation_card");n(card,"dictation_guide_current_state",state)
 if queue is not None:n(card,"dictation_guide_queue_state",queue)
 if stop:
  b=n(card,"dictation_stop_capture",enabled=enabled);n(b,text="받아쓰기 중지")
 if live:
  p=n(card,"local_dictation_live_progress");n(p,"dictation_live_horizontal_body","(대기 중)…")
 if route is not None:n(card,"dictation_capture_route_status",route)
 return root,card,list(root.iter("node"))

def density(state="마이크 활성 · 모노(경로 없음) · 정상",**kwargs):
 root,card,_=actual(queue=None,route=None,**kwargs)
 current=tagged(list(card.iter("node")),"dictation_guide_current_state")[0]
 card.remove(current);header=n(card,"dictation_guide_header")
 n(header,"dictation_guide_current_state",state)
 return root,card,list(root.iter("node"))
class DensityProfileTest(unittest.TestCase):
 def test_exact_published_identity(self):
  key=next(iter(DENSITY_IDENTITIES))
  release=dict(zip(("source_commit","version_code","apk_sha256"),key));release.update(source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER)
  self.assertEqual(select_profile(release,release["apk_sha256"]),DENSITY)
  for wrong in (dict(release,version_code=1504),dict(release,apk_sha256="b"*64),dict(release,source_commit="a"*40)):
   with self.assertRaises(RuntimeError):select_profile(wrong)
 def test_combined_active_quiet_route_and_loss(self):
  root,card,nodes=density()
  self.assertTrue(renderer_ready(nodes,DENSITY));self.assertTrue(quiet_ready(nodes,DENSITY))
  self.assertFalse(renderer_ready(nodes,RENDERER));self.assertFalse(active(nodes,LEGACY))
  self.assertTrue(onboarding_active_proof(ET.tostring(root),DENSITY))
  self.assertTrue(capture_ready(nodes,True,True,DENSITY));self.assertFalse(capture_ready(nodes,True,False,DENSITY))
  self.assertEqual(renderer_route(nodes,DENSITY),"Guide 입력: 모노(경로 없음)")
  self.assertEqual(quality_sample(nodes,1,DENSITY)["queue"],NORMAL)
  for route in DENSITY_ROUTES:
   self.assertTrue(renderer_ready(density(state="마이크 활성 · "+route+" · 정상")[2],DENSITY))
  lag=density(state="마이크 활성 · 모노 · 처리 중")[2]
  self.assertTrue(renderer_ready(lag,DENSITY));self.assertFalse(quiet_ready(lag,DENSITY));self.assertEqual(queue_state(lag,DENSITY),BEHIND)
  loss=density(state="마이크 활성 · 모노 · 입력 누락")[2]
  self.assertFalse(renderer_ready(loss,DENSITY));self.assertEqual(quality_sample(loss,1,DENSITY)["queue"],LOST)
 def test_reject_stale_ambiguous_unknown_foreign(self):
  for state in ("마이크 비활성","마이크 비활성 · 입력 누락","마이크 중단 · 입력 접근 거부","마이크 활성 · 경로 미확정 · 정상","마이크 활성 · 스테레오 확인 중 · 정상","마이크 활성 · fake · 정상","받아쓰기 중지 중 · 모노 · 정상","마이크 활성 · 모노","마이크 활성 · 모노 · fake"):
   self.assertFalse(renderer_ready(density(state=state)[2],DENSITY))
  for kwargs in ({"stop":False},{"enabled":"false"},{"live":False}):self.assertFalse(renderer_ready(density(**kwargs)[2],DENSITY))
  for tag,text,pkg in (("dictation_guide_header","",PACKAGE),("dictation_guide_current_state","마이크 활성 · 모노 · 정상",PACKAGE),("fixture_ui","",PACKAGE),("","", "foreign.app"),("dictation_cancel_preparation","준비 취소",PACKAGE)):
   root,card,_=density();n(card,tag,text,package=pkg)
   self.assertFalse(renderer_ready(list(root.iter("node")),DENSITY))
  root,card,_=density(state="마이크 활성 · 모노 · 입력 누락")
  n(card,"dictation_guide_queue_state",NORMAL)
  self.assertFalse(renderer_ready(list(root.iter("node")),DENSITY))

class RendererProfileTest(unittest.TestCase):
 def test_exact_version_identity_not_newer_number_or_wrong_digest(self):
  for key in LEGACY_IDENTITIES:
   p=dict(zip(("source_commit","version_code","apk_sha256"),key));p.update(source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER)
   self.assertEqual(select_profile(p,p["apk_sha256"]),LEGACY)
   with self.assertRaises(RuntimeError):select_profile(p,"0"*64)
   with self.assertRaises(RuntimeError):select_profile(dict(p,version_code=1500))
   with self.assertRaises(RuntimeError):select_profile(dict(p,expected_signer_sha256="0"*64))
  # Only the exact officially published signed r1499 is admitted; source-only PR head never selects renderer.
  self.assertEqual(len(RENDERER_IDENTITIES),1)
  key=next(iter(RENDERER_IDENTITIES))
  release=dict(zip(("source_commit","version_code","apk_sha256"),key));release.update(source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER)
  self.assertEqual(select_profile(release,release["apk_sha256"]),RENDERER)
  for wrong in (dict(release,version_code=1500),dict(release,apk_sha256="b"*64),dict(release,source_commit="a"*40)):
   with self.assertRaises(RuntimeError):select_profile(wrong)
  p={"source_commit":"34fadf2a0986175cd7514aa64751e6e769f9b3ad","version_code":9999,"apk_sha256":"a"*64,
     "source_repository":"kiexpert/wkappbot-sdk","expected_signer_sha256":SIGNER}
  with self.assertRaises(RuntimeError):select_profile(p)
 def test_current_active_stop_is_not_stopped(self):
  root,card,nodes=actual()
  self.assertTrue(renderer_ready(nodes));self.assertTrue(quiet_ready(nodes))
  self.assertTrue(onboarding_active_proof(ET.tostring(root),RENDERER))
  self.assertTrue(capture_ready(nodes,True,True,RENDERER))
  self.assertFalse(capture_ready(nodes,False,True,RENDERER))
  self.assertFalse(capture_ready(nodes,True,False,RENDERER))
  self.assertFalse(returned_guide(nodes,LEGACY))
  self.assertFalse(active(nodes,LEGACY))
  self.assertTrue(renderer_ready(actual(queue=BEHIND)[2]))
  self.assertFalse(quiet_ready(actual(queue=BEHIND)[2]))
 def test_bad_closed_state_or_cancel_stop(self):
  for state in ("마이크 비활성","마이크와 모델 준비 중","받아쓰기 중지 중","받아쓰는 중 · 자동 음향 분석"):
   root,card,_=actual(state=state);n(card,"dictation_status_event","받아쓰는 중 · 자동 음향 분석")
   self.assertFalse(renderer_ready(list(root.iter("node"))))
  for kwargs in ({"stop":False},{"enabled":"false"},{"live":False},{"queue":LOST},{"queue":None}):
   self.assertFalse(renderer_ready(actual(**kwargs)[2]))
  for tag,text in (("dictation_cancel_preparation","준비 취소"),("dictation_stop_capture","받아쓰기 중지"),("","자동 받아쓰기 켜기"),("","받아쓰기 다시 시작")):
   root,card,_=actual();n(card,tag,text)
   self.assertFalse(renderer_ready(list(root.iter("node"))))
  root,card,_=actual();n(root,text="고급 설정 접기")
  self.assertFalse(renderer_ready(list(root.iter("node"))))
 def test_raw_overlay_fixture_and_missing_route(self):
  for tag,pkg in (("fixture_debug",PACKAGE),("", "other.app")):
   root,card,_=actual();n(root,tag,package=pkg)
   self.assertFalse(renderer_ready(list(root.iter("node"))))
   with self.assertRaises(RuntimeError):onboarding_active_proof(ET.tostring(root),RENDERER)
  for route in (None,"현재 입력: 경로 미확정","현재 입력: 스테레오 요청 · 경로 확인 중","현재 입력: 시스템 마이크 접근 거부 · 입력 종료","현재 입력: 스테레오 실패 후 모노 입력도 열지 못함 · 입력 종료","현재 입력: fake · 모노 복귀"):
   self.assertIsNone(renderer_route(actual(route=route)[2]));self.assertFalse(quiet_ready(actual(route=route)[2]))
  self.assertEqual(renderer_route(actual(route="현재 입력: 독립 채널 매핑 확인 불가 · 모노 복귀")[2]),"현재 입력: 독립 채널 매핑 확인 불가 · 모노 복귀")
  root,card,_=actual();n(card,"dictation_capture_route_status","현재 입력: 모노")
  self.assertIsNone(renderer_route(list(root.iter("node"))))
 def test_preview_distinguishes_raw_tokens_archives_and_idle(self):
  root,card,_=actual();row=n(card,"dictation_sentence_row","서비스")
  progress=tagged(list(card.iter("node")),"local_dictation_live_progress")[0]
  self.assertTrue(quality_sample(list(root.iter("node")),1)["idle"])
  card.remove(progress);p=n(card,"local_dictation_live_progress");n(p,"dictation_live_horizontal_body","=ABCD")
  q=quality_sample(list(root.iter("node")),2)
  self.assertTrue(q["nonidle"]);self.assertEqual(q["preview_bodies"],[]);self.assertEqual(q["route"],"현재 입력: 모노")
  card.remove(p);p=n(card,"local_dictation_live_preview");n(p,"local_dictation_live_speaker_label","서비스")
  n(p,"dictation_live_horizontal_body","=train")
  q=quality_sample(list(root.iter("node")),3)
  self.assertFalse(any(expected_word(b,("train","서비스")) for b in q["preview_bodies"]))
  p.find("node[@resource-id='dictation_live_horizontal_body']").set("text","서비스를 확인")
  q=quality_sample(list(root.iter("node")),4)
  self.assertTrue(any(expected_word(b,("서비스",)) for b in q["preview_bodies"]))
  self.assertFalse(quiet_ready(list(root.iter("node"))))
 def test_advisory_timing_and_coverage_distinct(self):
  def q(t,body="",idle=False):return {"ns":t*10**9,"idle":idle,"nonidle":not idle,"preview_bodies":[body] if body else [],"queue":NORMAL}
  s=[q(0,"서비스"),q(1,idle=True),q(2,"=train"),q(3,"서비스를 확인"),q(5,"서비스")]
  v=quality_verdict(s,10**9,4*10**9,6*10**9,("서비스",))
  self.assertEqual(v["in_stream_samples"],3)
  self.assertTrue(v["expected_word_during_stream"])
  self.assertTrue(v["expected_word_before_final"])
  self.assertEqual(v["first_expected_word_from_stream_start_ms"],2000)
  self.assertTrue(v["first_word_goal_2s_met"])
  self.assertTrue(v["final_goal_5s_met"])
  s[1]["route"]="현재 입력: 모노";s[2]["route"]="현재 입력: 독립 채널 매핑 확인 불가 · 모노 복귀"
  self.assertTrue(quality_verdict(s,10**9,4*10**9,6*10**9,("서비스",))["route_changed"])
  self.assertFalse(quality_verdict([q(1,idle=True),q(8,"서비스")],10**9,4*10**9,6*10**9,("서비스",))["expected_word_before_final"])
  v=quality_verdict([],10**9,4*10**9,None,("서비스",))
  self.assertEqual(v["idle_verdict"],"unobserved");self.assertIsNone(v["first_word_goal_2s_met"])
  v=quality_verdict([q(2,idle=True)],10**9,4*10**9,10*10**9,("서비스",))
  self.assertEqual(v["idle_verdict"],"idle_only_in_observed_stream_samples");self.assertFalse(v["final_goal_5s_met"])
  self.assertFalse(quality_verdict([q(5,"서비스")],10**9,4*10**9,8*10**9,("서비스",))["expected_word_during_stream"])
if __name__=="__main__":unittest.main()
