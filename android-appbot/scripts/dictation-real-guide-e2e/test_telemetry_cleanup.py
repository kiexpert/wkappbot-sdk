"""Host-only mock of cleanup failure ordering; no device, transport or token."""
import unittest
from unittest.mock import MagicMock,patch
from telemetry_runner import Diagnostic
from numeric_telemetry import Blocked
class CleanupTest(unittest.TestCase):
 def make(self,joined):
  d=Diagnostic.__new__(Diagnostic);d.ui=MagicMock();d.client=MagicMock();d.poller=MagicMock()
  d.record=MagicMock();d.status={};d.last_stage="loss"
  d.poller.close.side_effect=Blocked("poller_not_stopped")
  d.poller.interrupt_and_join.return_value=joined;d.poller.samples=3;d.poller.blocked=None
  d.ui.created=True;d.ui.safe=True;d.ui.revoke_tapped=True;d.ui.revocation_verified=False
  d.ui.cleanup.side_effect=Blocked("temporary_token_revocation_unconfirmed")
  d.order=[]
  d.ui.disconnect_forward.side_effect=lambda:d.order.append("remove")
  d.poller.interrupt_and_join.side_effect=lambda:(d.order.append("interrupt_join") or joined)
  def cleanup(**kwargs):
   d.order.append("revoke");raise Blocked("temporary_token_revocation_unconfirmed")
  d.ui.cleanup.side_effect=cleanup
  return d
 def test_timeout_always_removes_and_revokes_without_session_race(self):
  for joined in (True,False):
   d=self.make(joined)
   with patch("telemetry_runner.time.sleep"):d.finish()
   self.assertEqual(d.order,["remove","interrupt_join","revoke"])
   d.ui.cleanup.assert_called_once_with(verify_session=False,close_session=joined)
   d.client.read_status.assert_not_called();d.ui.stop_capture.assert_not_called()
   self.assertEqual(d.status["result"],"BLOCKED")
   self.assertEqual(d.status["cleanup"],"BLOCKED")
   self.assertFalse(d.status["revocation_401_verified"])
   d.record.assert_called_once()
 def test_failed_removal_still_interrupts_and_attempts_clean_revocation(self):
  d=self.make(False);d.ui.disconnect_forward.side_effect=Blocked("forward_removal_unconfirmed")
  with patch("telemetry_runner.time.sleep"):d.finish()
  d.poller.interrupt_and_join.assert_called_once();d.ui.cleanup.assert_called_once_with(verify_session=False,close_session=False)
  self.assertEqual(d.status["forward_interrupt"],"BLOCKED")
 def test_unsafe_scene_never_declared_pass_and_marker_retained_by_ui(self):
  d=self.make(False);d.ui.safe=False
  with patch("telemetry_runner.time.sleep"):
   with self.assertRaisesRegex(RuntimeError,"not safely cleared"):d.finish()
  self.assertEqual(d.status["cleanup"],"BLOCKED")
  d.record.assert_called_once()
if __name__=="__main__":unittest.main()
