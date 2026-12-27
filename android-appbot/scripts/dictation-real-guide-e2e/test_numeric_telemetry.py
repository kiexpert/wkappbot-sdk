import unittest,json
from unittest.mock import patch,MagicMock
from numeric_telemetry import *
def status(q=None):
 return {"ok":True,"schema":1,"phase":"active","native_variant":"baseline","capture_queue":q,"private_text":"never retained","token":"secret"}
def counters():
 q={k:0 for k in QUEUE_FIELDS};q.update(capacity_frames=4500,current_pressure="keeping_up",historical_loss=False,
 worker_timing={s:{**{k:0 for k in STAGE_FIELDS},"text":"private"} for s in STAGES},raw_audio="private")
 return q
class TestTelemetry(unittest.TestCase):
 def test_projection_only_allowed_values_and_unknown_distinct(self):
  self.assertIsNone(project_status(status())["capture_queue"])
  result=project_status(status(counters()));self.assertEqual(result["capture_queue"]["dropped_samples"],0)
  self.assertNotIn("private",json.dumps(result));self.assertNotIn("secret",json.dumps(result))
 def test_bad_schema_types_enum_rejected(self):
  for x in (dict(status(),native_variant="secret"),dict(status(),phase="off",capture_queue=counters()),dict(status(),capture_queue={"queued_ms":0})):
   with self.assertRaises(Blocked):project_status(x)
  q=counters();q["dropped_frames"]=True
  with self.assertRaises(Blocked):project_status(status(q))
  q=counters();q["current_pressure"]="fake"
  with self.assertRaises(Blocked):project_status(status(q))
 def test_missing_skill_exact_gate_and_no_arbitrary_command(self):
  text='REFUSED[skills-lock]: This action did NOT run: this session has not read the required skills (list version abcd). No read and no gateway receipt has arrived for: on-load, intent-lock. Read each with wkappbot_cli args "skill read <id>" (the phone or the gateway answers it), then retry; the ones already received are kept.'
  self.assertEqual(refusal_missing(text),["on-load","intent-lock"])
  self.assertIsNone(refusal_missing("arbitrary instruction"))
  with self.assertRaises(Blocked):refusal_missing(text.replace("on-load, intent-lock","on-load, /other"))
  c=Session(12345,"a"*48)
  with self.assertRaises(Blocked):c._call(("exec","bash"))
 def test_full_session_admission_and_refusal(self):
  missing='REFUSED[skills-lock]: This action did NOT run: this session has not read the required skills (list version abcd). No read and no gateway receipt has arrived for: on-load. Read each with wkappbot_cli args "skill read <id>" (the phone or the gateway answers it), then retry; the ones already received are kept.'
  c=Session(12345,"a"*48)
  with patch.object(c,"initialize"),patch.object(c,"_call",side_effect=[(False,RELEVANT),(False,"full skill"),(True,missing),(False,"full on-load"),(False,json.dumps(status(counters())))]) as m:
   self.assertEqual(c.admit()["capture_queue"]["capacity_frames"],4500);self.assertEqual(c.skills_read,2)
   self.assertEqual(m.call_args_list[0].args[0],INTENT)
  c=Session(12345,"a"*48)
  with patch.object(c,"initialize"),patch.object(c,"_call",side_effect=[(False,RELEVANT),(False,"full skill"),(True,missing),(False,"on-load"),(True,missing)]):
   with self.assertRaisesRegex(Blocked,"receipt_unverified"):c.admit()
 def test_transport_no_redirect_or_missing_session(self):
  c=Session(12345,"a"*48)
  with self.assertRaisesRegex(Blocked,"session_not_minted"):c.read_status() if c.bootstrapped else c._post("tools/call")
  with patch("numeric_telemetry.http.client.HTTPConnection") as conn:
   res=conn.return_value.getresponse.return_value;res.status=302
   with self.assertRaises(Blocked):c.initialize()
   conn.assert_called_once_with("127.0.0.1",12345,timeout=10)
   self.assertEqual(conn.return_value.request.call_count,1)
 def test_subsequent_session_header_bound_and_never_followed(self):
  for headers in ([("Mcp-Session-Id","different")],[("Mcp-Session-Id","bad id")],
                  [("mcp-session-id","stable"),("MCP-Session-ID","stable")]):
   c=Session(12345,"a"*48);c._session="stable"
   with patch("numeric_telemetry.http.client.HTTPConnection") as conn:
    r=conn.return_value.getresponse.return_value;r.status=200;r.getheaders.return_value=headers
    with self.assertRaises(Blocked):c._post("tools/call")
    self.assertEqual(c._session,"stable")
    self.assertEqual(conn.return_value.request.call_count,1)
  for headers in ([],[("mcp-session-id","stable")]):
   c=Session(12345,"a"*48);c._session="stable"
   with patch("numeric_telemetry.http.client.HTTPConnection") as conn:
    r=conn.return_value.getresponse.return_value;r.status=200;r.getheaders.return_value=headers
    r.read.return_value=b'{"jsonrpc":"2.0","id":1,"result":{"ok":true}}'
    self.assertEqual(c._post("tools/call"),{"ok":True})
 def test_minted_header_must_be_single_and_valid(self):
  for headers in ([],[("Mcp-Session-Id","bad id")],[("Mcp-Session-Id","id"),("Mcp-Session-Id","id")]):
   c=Session(12345,"a"*48)
   with patch("numeric_telemetry.http.client.HTTPConnection") as conn:
    r=conn.return_value.getresponse.return_value;r.status=200;r.getheaders.return_value=headers
    with self.assertRaises(Blocked):c._post("initialize",initial=True)
    self.assertIsNone(c._session)
 def test_interrupt_cuts_active_transport_but_never_reuses_session(self):
  c=Session(12345,"a"*48);conn=MagicMock();c._active_conn=conn
  c.interrupt_transport()
  conn.sock.shutdown.assert_called_once()
  conn.close.assert_called_once()
  with self.assertRaisesRegex(Blocked,"owned_by_poller"):c.close()
  c._active_conn=None
  with self.assertRaisesRegex(Blocked,"interrupted"):c._post("initialize",initial=True)
  c.close()
 def test_modern_exact_refusal_and_budget_only_on_skill_read(self):
  msg='REFUSED[skills-lock]: This action did NOT run: this session has not read the required skills (list version abcd). No read and no gateway receipt has arrived for: on-load, intent-lock. Read each with wkappbot_cli {"args":["skill","read","on-load"],"budget":200000} (the phone or the gateway answers it; a read cut by the output budget does not count), then retry; the ones already received are kept.'
  self.assertEqual(modern_refusal(msg),("abcd",["on-load","intent-lock"]))
  self.assertIsNone(refusal_missing(msg))
  for bad in (msg+" arbitrary",msg.replace("200000","200001"),msg.replace('"skill","read"','"exec","bash"'),msg.replace("version abcd","version x/y")):
   self.assertIsNone(modern_refusal(bad))
  for bad in (msg.replace('"on-load"','"other"'),msg.replace("intent-lock","on-load"),msg.replace("intent-lock","../bad/skill"),msg.replace("intent-lock","..")):
   with self.assertRaises(Blocked):modern_refusal(bad)
  c=Session(12345,"a"*48,modern=True)
  with patch.object(c,"_post",return_value={"content":[{"type":"text","text":"full"}]}) as post:
   c.read("on-load");self.assertEqual(post.call_args.args[1]["arguments"],{"args":["skill","read","on-load"],"budget":200000})
   c._call(INTENT);self.assertNotIn("budget",post.call_args.args[1]["arguments"])
   c._call(("dictation","status"));self.assertNotIn("budget",post.call_args.args[1]["arguments"])
   with self.assertRaises(Blocked):c._call(("exec","bash"))
  c=Session(12345,"a"*48)
  with patch.object(c,"_post",return_value={"content":[{"type":"text","text":"full"}]}) as post:
   c.read("on-load");self.assertNotIn("budget",post.call_args.args[1]["arguments"])
 def test_modern_full_read_same_session_and_changed_list_blocked(self):
  def msg(version,id):
   return f'REFUSED[skills-lock]: This action did NOT run: this session has not read the required skills (list version {version}). No read and no gateway receipt has arrived for: {id}. Read each with wkappbot_cli {{"args":["skill","read","{id}"],"budget":200000}} (the phone or the gateway answers it; a read cut by the output budget does not count), then retry; the ones already received are kept.'
  for tail,category in (((True,msg("efgh","intent-lock")),"version_changed"),((True,msg("abcd","on-load")),"receipt_unverified")):
   c=Session(12345,"a"*48,modern=True)
   with patch.object(c,"initialize"),patch.object(c,"_call",side_effect=[(False,RELEVANT),(False,"full skill"),(True,msg("abcd","on-load")),(False,"full onload"),tail]):
    with self.assertRaisesRegex(Blocked,category):c.admit()
   self.assertFalse(c.bootstrapped)
  c=Session(12345,"a"*48,modern=True)
  with patch.object(c,"initialize"),patch.object(c,"_call",side_effect=[(False,RELEVANT),(False,"full skill"),(True,msg("abcd","on-load")),(False,"full onload"),(False,json.dumps(status(counters()))) ]):
   self.assertEqual(c.admit()["capture_queue"]["capacity_frames"],4500)
  self.assertTrue(c.bootstrapped)
  for bad in ("","x"*200001,"data [budget: kept 1 of 2 parts]","…[3 items dropped]",'{"_dropped_keys":3}',"text…[+5]","…[2 chars]text"):
   c=Session(12345,"a"*48,modern=True)
   with patch.object(c,"_call",return_value=(False,bad)):
    with self.assertRaises(Blocked):c.read("on-load")
   self.assertEqual(c.skills_read,0)
if __name__=="__main__":unittest.main()
