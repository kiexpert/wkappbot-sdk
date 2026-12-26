"""Exact r1469 observed status labels; only pure predicate regression, not app QA."""
import unittest,xml.etree.ElementTree as ET
from guide_e2e import active,returned_guide

def snapshot(status,live=True,card=True,expanded=False,start=False):
 root=ET.Element("node")
 ET.SubElement(root,"node",{"resource-id":"appbot_guide_tab"})
 ET.SubElement(root,"node",{"text":"고급 설정 접기" if expanded else "고급 설정"})
 if card:
  c=ET.SubElement(root,"node",{"resource-id":"home_dictation_card"})
  if live:ET.SubElement(c,"node",{"resource-id":"local_dictation_live_progress","text":"(대기 중)…"})
  ET.SubElement(c,"node",{"resource-id":"dictation_status_event","text":status})
  if start:ET.SubElement(c,"node",{"text":"자동 받아쓰기 켜기"})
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
if __name__=="__main__":unittest.main()
