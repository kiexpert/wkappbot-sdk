"""Explicit optional host QA diagnostic. Ordinary Guide continues on safe BLOCKED.
No token in argv, environment or output. Existing signed artifact validation is mandatory.
"""
import sys,argparse,pathlib,json,time,hashlib
import guide_e2e as guide
import normal_onboarding as onboarding
from numeric_telemetry import Blocked,NumericPoller
from telemetry_ui import DisposableUI,safe_ui_stage
class Diagnostic:
 def __init__(self,serial,out,profile):
  self.out=out;self.status={"scope":"disposable signed emulator numeric only","result":"NOT_RUN"}
  self.ui=DisposableUI(serial,out,guide.fresh_ui,guide.adb,guide.tap,guide.scroll,guide.check_emulator,profile)
  self.client=None;self.poller=None;self.last_stage="pre_capture"
 def record(self):
  (self.out/"numeric-telemetry-summary.json").write_text(json.dumps(self.status,indent=2))
 def prepare(self):
  try:
   self.client=self.ui.provision()
   initial=self.client.admit()
   self.status.update(result="ADMITTED",bootstrap_numeric=initial,complete_skill_reads=self.client.skills_read)
   self.poller=NumericPoller(self.client,self.out/"numeric-telemetry.jsonl")
   self.poller.start();time.sleep(2)
  except Blocked as e:
   self.status.update(result="BLOCKED",category=str(e),ui_stage=safe_ui_stage(self.ui.stage))
   try:self.ui.cleanup()
   except Exception:
    self.status["cleanup"]="BLOCKED"
    self.status["cleanup_ui_stage"]=safe_ui_stage(self.ui.cleanup_failure_stage)
    if not self.ui.safe:self.record();raise RuntimeError("Credential UI not safely cleared; do not capture") from None
   self.poller=None
  self.record()
 def mark(self,stage):
  self.last_stage=stage
  if self.poller is not None:self.poller.mark(stage)
 def finish(self):
  poller_joined=True;transport_interrupted=False
  if self.poller is not None:
   if self.last_stage!="loss":self.mark("recovery")
   time.sleep(5)
   try:self.poller.close()
   except Exception as e:
    self.status.update(result="BLOCKED",category=str(e) if isinstance(e,Blocked) else "poller_shutdown_unconfirmed");transport_interrupted=True
    # Do not call Session while the worker owns it. Remove exact forward
    # immediately, interrupt only its socket, then join again. Even if
    # removal/join fail, the independent ordinary UI revocation still runs.
    try:self.ui.disconnect_forward();self.status["forward_interrupt"]="removed"
    except Exception:self.status["forward_interrupt"]="BLOCKED"
    try:poller_joined=self.poller.interrupt_and_join()
    except Exception:poller_joined=False
    self.status["poller_joined"]=poller_joined
   self.status["samples"]=self.poller.samples
   if not transport_interrupted:
    self.status["result"]="BLOCKED" if self.poller.blocked or self.poller.samples==0 else "OBSERVED"
    if self.poller.blocked:self.status["category"]=self.poller.blocked
    else:
     try:
      self.ui.stop_capture();stopped=self.client.read_status()
      if stopped["phase"]!="off" or stopped["capture_queue"] is not None:raise Blocked("capture_queue_after_stop_not_null")
      self.status["after_stop"]=stopped
     except Exception as e:self.status.update(stop_diagnostic="BLOCKED",stop_category=str(e) if isinstance(e,Blocked) else "normal_stop_unconfirmed")
  if self.ui.created or self.ui.marker.exists() or self.ui.mcp_changed or self.ui.port is not None or transport_interrupted:
   try:
    self.ui.cleanup(verify_session=poller_joined and not transport_interrupted,close_session=poller_joined)
    self.status["cleanup"]="revoked_and_forward_removed" if self.ui.revocation_verified else "BLOCKED"
   except Exception:
    self.status["cleanup"]="BLOCKED"
    self.status["cleanup_ui_stage"]=safe_ui_stage(self.ui.cleanup_failure_stage)
   self.status["revoke_tapped"]=self.ui.revoke_tapped
   self.status["revocation_401_verified"]=self.ui.revocation_verified
   if not self.ui.safe:self.record();raise RuntimeError("Credential UI not safely cleared; do not capture") from None
  self.record()
def main():
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--discovery",required=True)
 p.add_argument("--output",type=pathlib.Path,required=True);p.add_argument("--apk-sha256",required=True);a=p.parse_args()
 guide.check_emulator(a.serial)
 # Defense in depth: installed bytes must match the exact verified signed candidate before ordinary screen/token setup.
 path=guide.adb(a.serial,"shell","pm","path",guide.PACKAGE).strip()
 if not path.startswith("package:") or "\n" in path:raise RuntimeError("Require single signed release APK")
 data=guide.adb(a.serial,"exec-out","cat",path[len("package:"):],binary=True,timeout=120)
 if hashlib.sha256(data).hexdigest()!=a.apk_sha256:raise RuntimeError("Installed signed APK mismatch")
 del data
 from telemetry_dispatch import authorized_profile
 from renderer_profile import from_evidence
 proof=json.loads((a.output/"signed-candidate-provenance.json").read_text())
 profile=authorized_profile(proof)
 if profile!=from_evidence(a.output,a.apk_sha256):raise RuntimeError("Numeric telemetry exact profile mismatch")
 d=Diagnostic(a.serial,a.output,profile);args=sys.argv[:]
 try:
  sys.argv=[args[0],"--serial",a.serial,"--evidence",str(a.output/"onboarding")]
  onboarding.main(d)
  with (a.output/"state.txt").open("a") as f:f.write("Actual Guide active; optional numeric poll state separate\n")
  sys.argv=[args[0],"--serial",a.serial,"--discovery",a.discovery,"--output",str(a.output/"guide"),"--apk-sha256",a.apk_sha256]
  guide.main(d)
 finally:
  sys.argv=args
  d.finish()
def self_test():
 # Generic Windows script harness invokes changed Python files with no args.
 # Exercise only mocks/pure host logic; actual emulator requires all explicit flags.
 import unittest
 sys.modules.setdefault("telemetry_runner",sys.modules[__name__])
 suite=unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromName(name) for name in
  ("test_numeric_telemetry","test_telemetry_ui","test_telemetry_cleanup"))
 result=unittest.TextTestRunner(verbosity=2).run(suite)
 return 0 if result.wasSuccessful() else 1
if __name__=="__main__":
 if len(sys.argv)==1:sys.exit(self_test())
 main()
