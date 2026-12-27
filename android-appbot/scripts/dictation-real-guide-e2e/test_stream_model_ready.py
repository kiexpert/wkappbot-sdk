"""Host-only fixtures; no model files downloaded, no AVD or actual consent."""
import json,tempfile,unittest,xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch,MagicMock
from normal_onboarding import stream_model_control,prepare_stream_model,STREAM_BUTTON,STREAM_READY,PACKAGE,R1546
from telemetry_dispatch import EXACT_R1546,streaming_mode
from renderer_profile import SIGNER,DENSITY
from test_telemetry_dispatch import env
APK="fbc49edbf65ff0a0439e92e14ce9a2992f97f913fb3f417e7ffb99e92c1aa324"
def proof():
 return dict(EXACT_R1546,source_repository="kiexpert/wkappbot-sdk",expected_signer_sha256=SIGNER,
  source_commit="39af0c138c15fdd79ab954791a0ca27d39cafc79",version_code=1546,apk_sha256=APK)
def screen(label,foreign=False,duplicate=False,clickable=True):
 root=ET.Element("node",{"package":PACKAGE,"resource-id":"home_dictation_card"})
 guide=ET.Element("node",{"package":PACKAGE,"resource-id":"appbot_guide_tab"})
 parent=ET.SubElement(root,"node",{"package":PACKAGE,"enabled":"true","clickable":"true" if clickable else "false"})
 ET.SubElement(parent,"node",{"package":PACKAGE,"text":label,"enabled":"true"})
 if duplicate:ET.SubElement(parent,"node",{"package":PACKAGE,"text":label,"enabled":"true"})
 n=[guide,*root.iter("node")]
 if foreign:n.append(ET.Element("node",{"package":"foreign.app"}))
 return n
class StreamModelReady(unittest.TestCase):
 def test_default_false_and_exact_only(self):
  self.assertEqual(streaming_mode({},{}),0)
  self.assertEqual(streaming_mode(env(STREAM_MODEL_REQUESTED="false"),{}),0)
  self.assertEqual(streaming_mode(env(STREAM_MODEL_REQUESTED="true"),proof()),1)
  for k,v in (("version_code",1503),("artifact_id",1),("apk_sha256","0"*64)):
   with self.assertRaises((RuntimeError,ValueError)):streaming_mode(env(STREAM_MODEL_REQUESTED="true"),dict(proof(),**{k:v}))
  with self.assertRaises(ValueError):streaming_mode(env(STREAM_MODEL_REQUESTED="true",GITHUB_EVENT_NAME="pull_request"),proof())
 def test_exact_own_visible_button_ready_and_ambiguity(self):
  for text,state in ((STREAM_BUTTON,"download"),(STREAM_READY,"files_ready"),("실시간 단어 모델 받는 중 100%","downloading"),("실시간 단어 모델 받는 중 101%","unavailable")):
   self.assertEqual(stream_model_control(screen(text))[0],state)
  self.assertEqual(stream_model_control(screen(STREAM_BUTTON,foreign=True))[0],"unavailable")
  self.assertEqual(stream_model_control(screen(STREAM_BUTTON,duplicate=True))[0],"unavailable")
  self.assertEqual(stream_model_control(screen(STREAM_BUTTON,clickable=False))[0],"unavailable")
 def test_one_normal_tap_two_fresh_ready_reads_and_no_fake_loaded(self):
  with tempfile.TemporaryDirectory() as tmp:
   out=Path(tmp);e=out/"onboarding";e.mkdir();(out/"signed-candidate-provenance.json").write_text(json.dumps(proof()))
   states=[screen(STREAM_BUTTON),screen(STREAM_BUTTON),screen("실시간 단어 모델 받는 중 32%"),screen(STREAM_READY),screen(STREAM_READY)]
   with patch("normal_onboarding.adb",side_effect=["package:/test/base.apk",b"fake test bytes"]),patch("normal_onboarding.hashlib.sha256") as sha,patch("normal_onboarding.ui",side_effect=[(n,b"<x/>") for n in states]),patch("normal_onboarding.tap") as tap,patch("normal_onboarding.save"),patch("normal_onboarding.time.sleep"):
    sha.return_value.hexdigest.return_value=APK;prepare_stream_model("emulator-5554",e,R1546)
    tap.assert_called_once()
   result=json.loads((out/"stream-model-readiness.json").read_text())
   self.assertEqual(result["result"],"READY_FILES_ONLY")
   self.assertIn("NOT_OBSERVABLE",result["native_loaded"])
 def test_wrong_profile_and_installed_mismatch_no_tap(self):
  with tempfile.TemporaryDirectory() as tmp:
   out=Path(tmp);e=out/"onboarding";e.mkdir();(out/"signed-candidate-provenance.json").write_text(json.dumps(proof()))
   with patch("normal_onboarding.adb") as adb,patch("normal_onboarding.tap") as tap:
    with self.assertRaises(RuntimeError):prepare_stream_model("emulator-5554",e,DENSITY)
    adb.assert_not_called();tap.assert_not_called()
   with patch("normal_onboarding.adb",side_effect=["package:/test/base.apk",b"wrong"]),patch("normal_onboarding.tap") as tap:
    with self.assertRaisesRegex(RuntimeError,"Installed signed APK mismatch"):prepare_stream_model("emulator-5554",e,R1546)
    tap.assert_not_called()
 def test_foreign_overlay_never_scroll_or_tap(self):
  with tempfile.TemporaryDirectory() as tmp:
   out=Path(tmp);e=out/"onboarding";e.mkdir();(out/"signed-candidate-provenance.json").write_text(json.dumps(proof()))
   with patch("normal_onboarding.adb",side_effect=["package:/test/base.apk",b"fake"]),patch("normal_onboarding.hashlib.sha256") as sha,patch("normal_onboarding.ui",return_value=(screen(STREAM_BUTTON,foreign=True),b"<x/>")),patch("normal_onboarding.tap") as tap,patch("normal_onboarding.scroll") as scroll:
    sha.return_value.hexdigest.return_value=APK
    with self.assertRaisesRegex(RuntimeError,"unobscured own Guide"):prepare_stream_model("emulator-5554",e,R1546)
    tap.assert_not_called();scroll.assert_not_called()
 def test_already_active_or_stop_control_never_scroll_or_tap(self):
  for label,attrs in ((STREAM_BUTTON,{"resource-id":"dictation_guide_current_state","text":"마이크 활성 · 스테레오 확인 중 · 손실 발생"}),(STREAM_READY,{"resource-id":"dictation_stop_capture","enabled":"false"})):
   with self.subTest(label=label),tempfile.TemporaryDirectory() as tmp:
    out=Path(tmp);e=out/"onboarding";e.mkdir();(out/"signed-candidate-provenance.json").write_text(json.dumps(proof()))
    nodes=screen(label);new=ET.SubElement(nodes[1],"node",dict(attrs,package=PACKAGE));nodes.append(new)
    with patch("normal_onboarding.adb",side_effect=["package:/test/base.apk",b"fake"]),patch("normal_onboarding.hashlib.sha256") as sha,patch("normal_onboarding.ui",return_value=(nodes,b"<x/>")),patch("normal_onboarding.tap") as tap,patch("normal_onboarding.scroll") as scroll:
     sha.return_value.hexdigest.return_value=APK
     with self.assertRaisesRegex(RuntimeError,"capture to be off"):prepare_stream_model("emulator-5554",e,R1546)
     tap.assert_not_called();scroll.assert_not_called()
    outcome=json.loads((out/"stream-model-readiness.json").read_text())
    self.assertEqual((outcome["result"],outcome["stage"]),("NOT_OBSERVABLE","capture_already_active"))
if __name__=="__main__":unittest.main()
