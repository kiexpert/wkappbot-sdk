"""Exact r1469 observed status labels; only pure predicate regression, not app QA."""
import pathlib,tempfile,unittest,xml.etree.ElementTree as ET
from unittest.mock import patch
from guide_e2e import active,returned_guide,onboarding_active_proof,capture_ready,has_required_grants,wait_capture_ready,own_nodes,fresh_ui,PACKAGE

def snapshot(status,live=True,card=True,expanded=False,start=False):
 root=ET.Element("node")
 ET.SubElement(root,"node",{"resource-id":"appbot_guide_tab"})
 ET.SubElement(root,"node",{"text":"고급 설정 접기" if expanded else "고급 설정"})
 if card:
  c=ET.SubElement(root,"node",{"resource-id":"home_dictation_card"})
  if live:ET.SubElement(c,"node",{"resource-id":"local_dictation_live_progress","text":"(대기 중)…"})
  ET.SubElement(c,"node",{"resource-id":"dictation_status_event","text":status})
  if start:ET.SubElement(c,"node",{"text":"자동 받아쓰기 켜기"})
 for n in root.iter("node"):n.set("package",PACKAGE)
 return list(root.iter("node"))

class GuideStateTest(unittest.TestCase):
 def test_strict_initial(self):
  self.assertTrue(active(snapshot("받아쓰는 중 · 자동 음향 분석")))
  self.assertFalse(active(snapshot("받아쓰기가 밀리고 있어요.")))
 def test_live_lag_after_active_route(self):
  self.assertTrue(returned_guide(snapshot("받아쓰기가 밀리고 있어요.")))
  self.assertTrue(returned_guide(snapshot("받아쓰는 중 · 자동 음향 분석")))
 def test_no_stale_or_stopped(self):
  self.assertFalse(returned_guide(snapshot("받아쓰기가 밀리고 있어요.",live=False)))
  self.assertFalse(returned_guide(snapshot("받아쓰기가 밀리고 있어요.",start=True)))
  self.assertFalse(returned_guide(snapshot("받아쓰기가 밀리고 있어요.",card=False)))
  self.assertFalse(returned_guide(snapshot("받아쓰기가 밀리고 있어요.",expanded=True)))
  self.assertFalse(returned_guide(snapshot("받아쓰기 중지됨")))
 def test_prior_active_required_and_allowed_lag(self):
  active_nodes=snapshot("받아쓰는 중 · 자동 음향 분석")
  proof=ET.tostring(active_nodes[0])
  self.assertTrue(onboarding_active_proof(proof))
  lag=snapshot("받아쓰기가 밀리고 있어요.")
  self.assertTrue(capture_ready(lag,True,True))
  self.assertFalse(capture_ready(lag,False,True))
  self.assertFalse(capture_ready(lag,True,False))
  with self.assertRaises(RuntimeError):onboarding_active_proof(ET.tostring(lag[0]))
  with self.assertRaises(RuntimeError):onboarding_active_proof(ET.tostring(snapshot("받아쓰는 중 · 자동 음향 분석",live=False)[0]))
 def test_stale_finished_unrelated_fixture_rejected(self):
  for nodes in (snapshot("받아쓰기가 밀리고 있어요.",live=False),snapshot("받아쓰기 중지됨"),
                snapshot("받아쓰기가 밀리고 있어요.",start=True),snapshot("받아쓰기가 밀리고 있어요.",card=False),
                snapshot("받아쓰기가 밀리고 있어요.",expanded=True)):
   self.assertFalse(capture_ready(nodes,True,True))
  nodes=snapshot("받아쓰기가 밀리고 있어요.")
  for n in nodes:n.set("package","unrelated.app")
  self.assertFalse(capture_ready(nodes,True,True))
  with self.assertRaises(RuntimeError):onboarding_active_proof(ET.tostring(nodes[0]))
  nodes=snapshot("받아쓰는 중 · 자동 음향 분석")
  nodes[0].set("resource-id","fixture_debug")
  self.assertFalse(capture_ready(nodes,True,True))
  with self.assertRaises(RuntimeError):onboarding_active_proof(ET.tostring(nodes[0]))
 def test_mixed_foreign_overlay_raw_rejected(self):
  nodes=snapshot("받아쓰는 중 · 자동 음향 분석")
  foreign=ET.SubElement(nodes[0],"node",{"package":"other.app"})
  raw=ET.tostring(nodes[0])
  with self.assertRaises(AssertionError):own_nodes(raw)
  with self.assertRaises(RuntimeError):onboarding_active_proof(raw)
  self.assertFalse(capture_ready(nodes+[foreign],True,True))
 def test_fresh_dump_requires_exact_marker_unique_path_and_rejects_stale(self):
  valid=ET.tostring(snapshot("받아쓰는 중 · 자동 음향 분석")[0])
  paths=[]
  def response(serial,*args,**kwargs):
   if args[:3]==("shell","uiautomator","dump"):
    paths.append(args[-1])
    return "UI hierchary dumped to: "+args[-1] if len(paths)==1 else "ERROR: could not get idle state."
   if args[:2]==("exec-out","cat"):return valid
   if args[:3]==("shell","rm","-f"):return ""
   raise AssertionError(args)
  with patch("guide_e2e.adb",side_effect=response) as call:
   self.assertTrue(fresh_ui("emulator-5554")[0])
   with self.assertRaisesRegex(AssertionError,"report success"):fresh_ui("emulator-5554")
   self.assertNotEqual(paths[0],paths[1])
   self.assertEqual(sum(x.args[1:3]==("exec-out","cat") for x in call.call_args_list),1)
 def test_read_only_grant_state_rejects_revoke_missing_duplicate(self):
  ok="    android.permission.POST_NOTIFICATIONS: granted=true, flags=[ USER_SET ]\n    android.permission.RECORD_AUDIO: granted=true, flags=[ USER_SET ]\n"
  self.assertTrue(has_required_grants(ok))
  self.assertFalse(has_required_grants(ok.replace("RECORD_AUDIO: granted=true","RECORD_AUDIO: granted=false")))
  self.assertFalse(has_required_grants(ok.splitlines()[0]))
  self.assertFalse(has_required_grants(ok+ok))
 def test_two_consecutive_current_snapshots_and_revocation(self):
  with tempfile.TemporaryDirectory() as td:
   d=pathlib.Path(td);(d/"onboarding").mkdir();(d/"guide").mkdir()
   (d/"onboarding"/"04-actual-active.xml").write_bytes(ET.tostring(snapshot("받아쓰는 중 · 자동 음향 분석")[0]))
   valid=snapshot("받아쓰기가 밀리고 있어요.");stale=snapshot("받아쓰기가 밀리고 있어요.",live=False)
   def pair(nodes):return nodes,ET.tostring(nodes[0])
   ok="android.permission.POST_NOTIFICATIONS: granted=true, flags=[]\nandroid.permission.RECORD_AUDIO: granted=true, flags=[]"
   with patch("guide_e2e.dump",side_effect=[pair(valid),pair(stale),pair(valid),pair(valid)]) as read,patch("guide_e2e.adb",return_value=ok),patch("guide_e2e.time.sleep"),patch("guide_e2e.save") as save:
    wait_capture_ready("emulator-5554",d/"guide",5)
    self.assertEqual(read.call_count,4);save.assert_called_once()
   with patch("guide_e2e.dump",side_effect=[pair(valid),pair(valid)]),patch("guide_e2e.adb",side_effect=[ok,ok.replace("RECORD_AUDIO: granted=true","RECORD_AUDIO: granted=false")]),patch("guide_e2e.time.sleep"),patch("guide_e2e.save") as save:
    with self.assertRaisesRegex(RuntimeError,"revoked"):wait_capture_ready("emulator-5554",d/"guide",5)
    save.assert_not_called()
if __name__=="__main__":unittest.main()
