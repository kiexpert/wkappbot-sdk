import unittest,xml.etree.ElementTree as E
from unittest.mock import patch,MagicMock
from telemetry_ui import *
def node(parent,tag="",txt="",pkg=PACKAGE,**attrs):
 return E.SubElement(parent,"node",{"resource-id":tag,"text":txt,"package":pkg,"enabled":"true",**attrs})
def card(parent,name,secret):
 c=node(parent)
 node(c,txt=name);node(c,txt=secret);node(c,txt="지금만 보여요. 복사해 두세요.")
 node(c,"token_copy_"+name);node(c,"token_revoke_"+name)
 return c
class TestTokenScene(unittest.TestCase):
 def test_exact_own_card_not_unrelated_secret(self):
  root=E.Element("node",{"package":PACKAGE})
  name=NAME_PREFIX+"a"*12
  card(root,"기본","b"*48);card(root,name,"c"*48)
  self.assertEqual(token_from_named_card(nodes_of(root),name),"c"*48)
 def test_ambiguous_or_foreign_or_missing_secret_fails(self):
  root=E.Element("node",{"package":PACKAGE});name=NAME_PREFIX+"a"*12
  c=card(root,name,"c"*48);node(c,txt="d"*48)
  with self.assertRaises(Blocked):token_from_named_card(nodes_of(root),name)
  root=E.Element("node",{"package":PACKAGE});card(root,name,"c"*48);node(root,pkg="other.app")
  with self.assertRaises(Blocked):token_from_named_card(nodes_of(root),name)
  root=E.Element("node",{"package":PACKAGE});card(root,name,"hidden")
  with self.assertRaises(Blocked):token_from_named_card(nodes_of(root),name)
 def test_switch_state_never_guessed(self):
  root=E.Element("node",{"package":PACKAGE});n=node(root,checkable="true",checked="false")
  self.assertFalse(checked(root));n.set("checked","true");self.assertTrue(checked(root))
  node(root,checkable="true",checked="false")
  with self.assertRaises(Blocked):checked(root)
 def test_exact_listener_only_ipv4_ipv6_loopback(self):
  good="State Recv-Q Send-Q Local Address:Port Peer Address:Port"+chr(10)+"LISTEN 0 10 127.0.0.1:23456 0.0.0.0:*"+chr(10)+"LISTEN 0 10 [::1]:23456 [::]:*"
  self.assertTrue(loopback_listeners_only(good,23456))
  for local in ("0.0.0.0:23456","*:23456","[::]:23456","192.168.1.1:23456","127.0.0.2:23456"):
   self.assertFalse(loopback_listeners_only(good+chr(10)+"LISTEN 0 10 "+local+" 0.0.0.0:*",23456))
  self.assertFalse(loopback_listeners_only("",23456))
  self.assertFalse(loopback_listeners_only("LISTEN unexpected",23456))
  self.assertFalse(loopback_listeners_only("LISTEN 0 10 [::1]:23456 [::]:*",23456))
 def test_unsafe_forward_is_removed_before_use(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.port=None
  u.adb=MagicMock(side_effect=["23456","emulator-5554 tcp:23456 tcp:8765"+chr(10),"",""])
  with patch("telemetry_ui.subprocess.check_output",return_value="LISTEN 0 10 0.0.0.0:23456 0.0.0.0:*"):
   with self.assertRaisesRegex(Blocked,"unverified_and_removed"):u._forward()
  u.adb.assert_any_call("emulator-5554","forward","--remove","tcp:23456")
  self.assertIsNone(u.port)
 def test_density_stop_uses_actual_stop_even_after_latched_loss(self):
  from test_renderer_profile import density
  active=density(state="마이크 활성 · 모노(경로 없음) · 입력 누락")[2]
  off=density(state="마이크 비활성 · 입력 누락",stop=False,live=False)[2]
  u=DisposableUI.__new__(DisposableUI);u.profile=DENSITY;u.serial="emulator-5554"
  u.ensure_guide=MagicMock();u.snapshot=MagicMock(side_effect=[active,off]);u.tap=MagicMock()
  stop=unique(active,"dictation_stop_capture");u.find=MagicMock(return_value=stop)
  with patch("telemetry_ui.time.sleep"):u.stop_capture()
  u.tap.assert_called_once_with(u.serial,stop)
  u=DisposableUI.__new__(DisposableUI);u.profile=DENSITY;u.serial="emulator-5554"
  u.ensure_guide=MagicMock();u.snapshot=MagicMock(return_value=density(state="마이크 활성 · fake · 정상")[2]);u.tap=MagicMock()
  with self.assertRaisesRegex(Blocked,"lifecycle_unverified"):u.stop_capture()
  u.tap.assert_not_called()
 def test_cleanup_requires_fresh_mcp_switch_off_and_preserves_marker(self):
  def trial(restored):
   u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.created=False;u.port=None;u.client=None
   u.safe=True;u.mcp_changed=True;u.marker=MagicMock();u.revoke_tapped=False;u.revocation_verified=False
   u.open_advanced=MagicMock();u.tap=MagicMock()
   a=E.Element("node",{"package":PACKAGE,"resource-id":"home_mcp_switch","enabled":"true"})
   node(a,checked="true",checkable="true")
   b=E.Element("node",{"package":PACKAGE,"resource-id":"home_mcp_switch","enabled":"true"})
   node(b,checked="false" if restored else "true",checkable="true")
   u.find=MagicMock(return_value=a);u.snapshot=MagicMock(return_value=[b])
   def safe_return():u.safe=True
   u.close_advanced=MagicMock(side_effect=safe_return)
   with patch("telemetry_ui.time.sleep"):
    if restored:u.cleanup()
    else:
     with self.assertRaisesRegex(Blocked,"ordinary_token_cleanup_unconfirmed"):u.cleanup()
   self.assertEqual(u.find.call_count,1);u.tap.assert_called_once_with(u.serial,a)
   self.assertEqual(u.mcp_changed,not restored);self.assertEqual(u.safe,restored)
   if restored:u.marker.unlink.assert_called_once_with(missing_ok=True)
   else:u.marker.unlink.assert_not_called()
  trial(True);trial(False)
 def test_timeout_cleanup_revokes_ui_without_session_call(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.name=NAME_PREFIX+"a"*12
  u.created=True;u.port=None;u.client=MagicMock();u.safe=True;u.mcp_changed=False
  u.revoke_tapped=False;u.revocation_verified=False;u.marker=MagicMock()
  u.ensure_guide=MagicMock();u.open_advanced=MagicMock();u.tap=MagicMock()
  u.find=MagicMock(return_value="exact revoke")
  def close():u.safe=True
  u.close_advanced=MagicMock(side_effect=close)
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"revocation_unconfirmed"):u.cleanup(verify_session=False,close_session=False)
  u.find.assert_called_once_with("token_revoke_"+u.name,down=True)
  u.tap.assert_called_once_with(u.serial,"exact revoke")
  u.client.verify_revoked.assert_not_called();u.client.close.assert_not_called()
  self.assertTrue(u.revoke_tapped);self.assertFalse(u.revocation_verified)
  u.marker.unlink.assert_not_called()
  self.assertFalse(u.safe)
 def test_stage_allowlist_never_emits_dynamic_tag_or_secret(self):
  self.assertEqual(safe_ui_stage("new_token_copy"),"new_token_copy")
  for value in (NAME_PREFIX+"a"*12,"b"*48,"token_copy_"+NAME_PREFIX+"c"*12,None,[]):
   self.assertEqual(safe_ui_stage(value),"unknown")
 def test_find_bounded_both_directions_fresh_snapshots(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.scroll=MagicMock()
  hit=E.Element("node",{"package":PACKAGE,"resource-id":"target","enabled":"true"})
  u.snapshot=MagicMock(side_effect=[[],[],[],[hit]])
  with patch("telemetry_ui.time.sleep"):self.assertIs(u.find("target",down=True,limit=1),hit)
  self.assertEqual([args.args[1] for args in u.scroll.call_args_list],[True,False])
  u.snapshot=MagicMock(return_value=[]);u.scroll.reset_mock()
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"^ordinary_control_not_visible$"):u.find("token_copy_"+NAME_PREFIX+"a"*12,limit=2)
  self.assertEqual([args.args[1] for args in u.scroll.call_args_list],[True,True,False,False])
 def test_advanced_requires_fresh_expanded_label(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.tap=MagicMock()
  b=E.Element("node",{"package":PACKAGE,"text":"고급 설정","enabled":"true"})
  u.find=MagicMock(return_value=b)
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"advanced_open_unconfirmed"):u.open_advanced()
  self.assertEqual(u.find.call_count,2)
 def test_missing_add_field_produces_exact_static_stage(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.marker=MagicMock()
  u.open_advanced=MagicMock()
  switch=E.Element("node",{"package":PACKAGE,"checkable":"true","checked":"true"})
  u.find=MagicMock(side_effect=[switch,Blocked("ordinary_control_not_visible")])
  with self.assertRaisesRegex(Blocked,"ordinary_control_not_visible"):u.provision()
  self.assertEqual(safe_ui_stage(u.stage),"add_field")
  u.marker.unlink.assert_not_called()
 def test_post_dispatch_switch_timeout_retains_cleanup_obligation(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.marker=MagicMock()
  u.open_advanced=MagicMock();u.mcp_changed=False
  u.created=False;u.port=None;u.client=None;u.revoke_tapped=False;u.revocation_verified=False
  u.safe=True
  off=E.Element("node",{"package":PACKAGE,"checkable":"true","checked":"false"})
  on=E.Element("node",{"package":PACKAGE,"resource-id":"home_mcp_switch","checkable":"true","checked":"true"})
  u.find=MagicMock(side_effect=[off,on]);u.snapshot=MagicMock(return_value=[on]);u.tap=MagicMock(side_effect=[TimeoutError("post-dispatch"),None])
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"ordinary_token_setup_failed"):u.provision()
   self.assertTrue(u.mcp_changed);u.marker.unlink.assert_not_called()
   def safe_return():u.safe=True
   u.close_advanced=MagicMock(side_effect=safe_return)
   with self.assertRaisesRegex(Blocked,"ordinary_token_cleanup_unconfirmed"):u.cleanup()
  self.assertTrue(u.mcp_changed);self.assertFalse(u.safe)
  u.marker.unlink.assert_not_called()
 def test_advanced_failed_collapse_never_claims_safe(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.tap=MagicMock()
  u.safe=False
  b=E.Element("node",{"package":PACKAGE,"text":"고급 설정 접기","enabled":"true"})
  u.find=MagicMock(return_value=b)
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"advanced_close_unconfirmed"):u.close_advanced()
  self.assertFalse(u.safe);self.assertEqual(u.find.call_count,2)
 def test_r1546_stop_rejects_remaining_utterance_or_lane(self):
  from test_renderer_profile import density
  active=density(state="마이크 활성 · 모노(경로 없음) · 입력 누락")[2]
  off=density(state="마이크 비활성 · 입력 누락",stop=False,live=False)[2]
  for name in ("dictation_live_utterance_1","dictation_live_lane_center"):
   stale=list(off)+[E.Element("node",{"package":PACKAGE,"resource-id":name})]
   u=DisposableUI.__new__(DisposableUI);u.profile=R1546;u.serial="emulator-5554"
   u.ensure_guide=MagicMock();u.snapshot=MagicMock(side_effect=[active]+[stale]*20)
   u.tap=MagicMock();stop=unique(active,"dictation_stop_capture");u.find=MagicMock(return_value=stop)
   with patch("telemetry_ui.time.sleep"):
    with self.assertRaisesRegex(Blocked,"normal_stop_not_observed"):u.stop_capture()
   u.tap.assert_called_once_with(u.serial,stop)
  u=DisposableUI.__new__(DisposableUI);u.profile=R1546;u.serial="emulator-5554"
  u.ensure_guide=MagicMock();u.snapshot=MagicMock(side_effect=[active,off])
  u.tap=MagicMock();u.find=MagicMock(return_value=stop)
  with patch("telemetry_ui.time.sleep"):u.stop_capture()
  u.tap.assert_called_once_with(u.serial,stop)
 def test_mcp_wait_requires_two_fresh_reads_without_repeated_tap(self):
  u=DisposableUI.__new__(DisposableUI);u.serial="emulator-5554";u.tap=MagicMock()
  def control(v):
   e=E.Element("node",{"package":PACKAGE,"resource-id":"home_mcp_switch","checkable":"true","checked":v})
   return [e]
  u.snapshot=MagicMock(side_effect=[control("false"),control("true"),control("false"),control("true"),control("true")])
  with patch("telemetry_ui.time.sleep"):u.wait_mcp_switch(True,5)
  self.assertEqual(u.snapshot.call_count,5);u.tap.assert_not_called()
  u.snapshot=MagicMock(return_value=control("false"))
  with patch("telemetry_ui.time.sleep"):
   with self.assertRaisesRegex(Blocked,"ordinary_mcp_start_unverified"):u.wait_mcp_switch(True,3)
  u.tap.assert_not_called()
if __name__=="__main__":unittest.main()
