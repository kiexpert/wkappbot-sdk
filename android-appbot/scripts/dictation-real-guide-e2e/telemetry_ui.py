"""Optional fresh disposable emulator ONLY: ordinary token UI + ephemeral loopback.
Uses existing Guide fresh_ui/check_emulator/tap/scroll/adb functions. No screen
or raw UI artifacts while a temporary credential may be visible.
"""
import re,uuid,time,pathlib,subprocess
from numeric_telemetry import Blocked,Session
from renderer_profile import RENDERER,DENSITY,R1546,DENSITY_ROUTES,R1546_ROUTES,density_parts

NAME_PREFIX="wkGuideNumericQA"
PACKAGE="kr.kivilab.appbot"
MARKER="temporary-token-ui-sensitive"
# Fixed stage labels only; never derive a label from a UI tag, token name or exception.
UI_STAGES=frozenset(("not_started","advanced_open","mcp_switch","mcp_start_verify",
 "add_field","name_entry","add_button","new_token_copy","named_secret","forward",
 "return_guide","provision_complete","cleanup_open","cleanup_revoke",
 "cleanup_revoke_verify","cleanup_switch","cleanup_return","cleanup_transport",
 "cleanup_complete"))
def safe_ui_stage(value):
 return value if isinstance(value,str) and value in UI_STAGES else "unknown"

def tag(n):return n.get("resource-id","").rsplit("/",1)[-1]
def text(n):return n.get("text","")
def nodes_of(root):return list(root.iter("node"))
def tagged(nodes,name):return [n for n in nodes if tag(n)==name]
def only_app(nodes):
 return bool(nodes) and all(n.get("package")==PACKAGE and "fixture_" not in tag(n) for n in nodes)
def unique(nodes,name):
 hits=tagged(nodes,name)
 if len(hits)>1:raise Blocked("ambiguous_normal_control")
 return hits[0] if hits else None
def checked(control):
 v=[n.get("checked") for n in nodes_of(control) if n.get("checkable")=="true"]
 if len(v)!=1 or v[0] not in ("true","false"):raise Blocked("mcp_switch_state_unverified")
 return v[0]=="true"
def token_from_named_card(nodes,name):
 """Find smallest *unambiguous* token card ancestor; never choose first hex anywhere."""
 if not only_app(nodes) or re.fullmatch(NAME_PREFIX+r"[a-f0-9]{12}",name) is None:raise Blocked("token_ui_unverified")
 matches=[]
 for parent in nodes:
  ds=nodes_of(parent)
  if len(tagged(ds,"token_copy_"+name))!=1 or len(tagged(ds,"token_revoke_"+name))!=1:continue
  if sum(text(n)==name for n in ds)!=1:continue
  if sum("지금만 보여요." in text(n) for n in ds)!=1:continue
  # Reject broad root containing other token cards, even if only one secret is visible.
  if any(tag(n).startswith("token_copy_") and tag(n)!="token_copy_"+name for n in ds):continue
  secret=[text(n).strip() for n in ds if re.fullmatch(r"[a-f0-9]{48}",text(n).strip())]
  if len(secret)==1:matches.append((len(ds),secret[0]))
 if not matches:raise Blocked("named_temporary_secret_not_visible")
 smallest=min(z[0] for z in matches)
 candidates={value for size,value in matches if size==smallest}
 if len(candidates)!=1:raise Blocked("named_temporary_secret_ambiguous")
 return next(iter(candidates))

def loopback_listeners_only(raw,port):
 # Linux ss -ltn: state Recv-Q Send-Q Local-Address:Port Peer-Address:Port.
 # Require an observable IPv4 loopback listener (the client uses 127.0.0.1),
 # and reject any wildcard or nonloopback listener on this exact port.
 hosts=[]
 for line in raw.splitlines():
  cols=line.split()
  if not cols or cols[0]!="LISTEN":continue
  if len(cols)<5:return False
  local=cols[3]
  if ":" not in local:return False
  host,p=local.rsplit(":",1)
  if p==str(port):hosts.append(host[1:-1] if host.startswith("[") and host.endswith("]") else host)
 return "127.0.0.1" in hosts and all(x in ("127.0.0.1","::1") for x in hosts)

class DisposableUI:
 """Host-side state machine. Requires already proven single disposable emulator."""
 def __init__(self,serial,out,ui,adb,tap,scroll,check_emulator,profile=RENDERER):
  # Reperform ordinary emulator gate before any setup step.
  check_emulator(serial)
  self.profile=profile;self.serial=serial;self.out=pathlib.Path(out);self.ui=ui;self.adb=adb;self.tap=tap;self.scroll=scroll
  self.name=NAME_PREFIX+uuid.uuid4().hex[:12]
  self.created=False;self.port=None;self.client=None;self.safe=False;self.mcp_changed=False
  self.revoke_tapped=False;self.revocation_verified=False
  self.marker=self.out/MARKER
  self.stage="not_started";self.cleanup_stage="not_started";self.cleanup_failure_stage="not_started"
 def snapshot(self):
  try:n,_=self.ui(self.serial)
  except Exception:raise Blocked("ordinary_ui_snapshot_unavailable") from None
  if not only_app(n):raise Blocked("ordinary_ui_not_unobscured")
  return n
 def find(self,name,down=True,limit=18):
  # Each direction is bounded. Match exact ordinary enabled tag in fresh own UI.
  # Do not return a stale object after scrolling, or log the dynamic tag.
  for direction in (down,not down):
   for i in range(limit+1):
    n=self.snapshot();hit=unique(n,name)
    if hit is not None:
     if hit.get("enabled")!="true":raise Blocked("ordinary_control_disabled")
     return hit
    if i<limit:self.scroll(self.serial,direction);time.sleep(.4)
  raise Blocked("ordinary_control_not_visible")
 def wait_mcp_switch(self,wanted,attempts=20):
  # The normal service may need time to start/stop. Observe two independent
  # fresh ordinary UI readings, never issue another tap during the wait.
  consecutive=0
  for _ in range(attempts):
   ctrl=unique(self.snapshot(),"home_mcp_switch")
   if ctrl is not None and checked(ctrl)==wanted:
    consecutive+=1
    if consecutive==2:return
   else:consecutive=0
   time.sleep(.5)
  raise Blocked("ordinary_mcp_start_unverified" if wanted else "ordinary_mcp_restore_unconfirmed")
 def open_advanced(self):
  b=self.find("home_advanced_toggle",down=False)
  labels=[text(x) for x in nodes_of(b)]
  if any("고급 설정 접기" in x for x in labels):return
  if "고급 설정" not in labels:raise Blocked("advanced_toggle_unverified")
  self.tap(self.serial,b);time.sleep(.6)
  b=self.find("home_advanced_toggle",down=False)
  if not any("고급 설정 접기" in text(x) for x in nodes_of(b)):
   raise Blocked("advanced_open_unconfirmed")
 def ensure_guide(self):
  n=self.snapshot();back=unique(n,"dictation_records_back")
  if back is not None:
   self.tap(self.serial,back);time.sleep(.6)
  if unique(self.snapshot(),"appbot_guide_tab") is None:raise Blocked("ordinary_guide_missing")
 def close_advanced(self):
  b=self.find("home_advanced_toggle",down=False)
  if any("고급 설정 접기" in text(x) for x in nodes_of(b)):self.tap(self.serial,b);time.sleep(.6)
  elif not any(text(x)=="고급 설정" for x in nodes_of(b)):raise Blocked("advanced_toggle_unverified")
  # A dispatched tap may fail or the panel may remain open; prove fresh collapse.
  b=self.find("home_advanced_toggle",down=False)
  labels=[text(x) for x in nodes_of(b)]
  if "고급 설정" not in labels or any("고급 설정 접기" in x for x in labels):
   raise Blocked("advanced_close_unconfirmed")
  # Scroll to actual Guide card, then positively prove no secret-bearing UI.
  self.find("home_dictation_card",down=False)
  n=self.snapshot()
  if (unique(n,"appbot_guide_tab") is None or unique(n,"home_dictation_card") is None or
      any("고급 설정 접기" in text(x) or tag(x).startswith("token_") or re.fullmatch(r"[a-f0-9]{48}",text(x).strip()) for x in n)):
   raise Blocked("credential_scene_not_cleared")
  self.safe=True
 def disconnect_forward(self):
  # Remove only the single explicitly allocated test forward. If removal
  # cannot be confirmed, keep its port for another cleanup attempt.
  if self.port is None:return
  port=self.port
  self.adb(self.serial,"forward","--remove",f"tcp:{port}")
  expected=f"{self.serial} tcp:{port} tcp:8765"
  if any(x.strip()==expected for x in self.adb(self.serial,"forward","--list").splitlines()):
   raise Blocked("forward_removal_unconfirmed")
  self.port=None
 def _forward(self):
  raw=self.adb(self.serial,"forward","tcp:0","tcp:8765").strip()
  if not re.fullmatch(r"[0-9]{4,5}",raw):raise Blocked("loopback_forward_not_allocated")
  self.port=int(raw)
  try:
   entries=self.adb(self.serial,"forward","--list").splitlines()
   expected=f"{self.serial} tcp:{self.port} tcp:8765"
   if sum(x.strip()==expected for x in entries)!=1:raise Blocked("forward_provenance_unverified")
   # read-only host listener proof, no network discovery or wildcard listener.
   sockets=subprocess.check_output(["ss","-ltn"],text=True,timeout=5)
   if not loopback_listeners_only(sockets,self.port):raise Blocked("forward_not_exclusively_loopback")
  except Exception:
   try:self.disconnect_forward()
   except Exception:raise Blocked("forward_unsafe_removal_unconfirmed") from None
   raise Blocked("forward_loopback_unverified_and_removed") from None
 def provision(self):
  # Marker MUST be respected by host failure screenshot handler before any
  # token-scene navigation, including unknown errors or process interruption.
  self.marker.touch(exist_ok=False)
  try:
   self.stage="advanced_open";self.open_advanced()
   self.stage="mcp_switch";control=self.find("home_mcp_switch",down=True)
   if not checked(control):
    self.mcp_changed=True;self.tap(self.serial,control);time.sleep(.6)
    self.stage="mcp_start_verify"
    self.wait_mcp_switch(True)
   self.stage="add_field";field=self.find("settings_add_token_field",down=True)
   self.stage="name_entry";self.tap(self.serial,field)
   # This string is only the synthetic display NAME, not a secret.
   self.adb(self.serial,"shell","input","text",self.name)
   n=self.snapshot();entered=unique(n,"settings_add_token_field")
   if entered is None or self.name not in " ".join(text(x) for x in nodes_of(entered)):raise Blocked("token_name_not_confirmed")
   self.stage="add_button";add=unique(n,"settings_add_token_button")
   if add is None or add.get("enabled")!="true":raise Blocked("add_token_button_unverified")
   self.created=True;self.tap(self.serial,add);time.sleep(.6)
   self.stage="new_token_copy";self.find("token_copy_"+self.name,down=False)
   self.stage="named_secret";token=token_from_named_card(self.snapshot(),self.name)
   self.stage="forward";self._forward()
   self.client=Session(self.port,token,modern=(self.profile==R1546));del token
   self.stage="return_guide";self.close_advanced()
   self.marker.unlink()
   self.stage="provision_complete"
   return self.client
  except Blocked:raise
  except Exception:raise Blocked("ordinary_token_setup_failed") from None
 def stop_capture(self):
  # Only the ordinary visible test Guide Stop. No offsets or hidden commands.
  self.ensure_guide()
  n=self.snapshot();state=unique(n,"dictation_guide_current_state")
  if state is None:raise Blocked("stop_current_lifecycle_unverified")
  labels=" ".join(text(x) for x in nodes_of(state)).strip()
  def lifecycle(nodes,label):
   if self.profile in (DENSITY,R1546):
    parts=density_parts(nodes)
    valid_routes=R1546_ROUTES if self.profile==R1546 else DENSITY_ROUTES
    if parts and parts[0]=="마이크 활성" and parts[1] in valid_routes and parts[2] in ("정상","처리 중","입력 누락"):return "active"
    if label in ("마이크 비활성","마이크 비활성 · 입력 누락"):return "off"
    return None
   return {"마이크 활성 · 모델 준비됨":"active","마이크 비활성":"off"}.get(label)
  phase=lifecycle(n,labels)
  if phase=="active":
   stop=self.find("dictation_stop_capture",down=False)
   if " ".join(text(x) for x in nodes_of(stop)).strip()!="속삭속기 중지":raise Blocked("stop_control_unverified")
   self.tap(self.serial,stop)
  elif phase!="off":raise Blocked("stop_current_lifecycle_unverified")
  for _ in range(20):
   n=self.snapshot();state=unique(n,"dictation_guide_current_state")
   if state is not None and lifecycle(n," ".join(text(x) for x in nodes_of(state)).strip())=="off":
    if not tagged(n,"local_dictation_live_preview") and not tagged(n,"local_dictation_live_progress"):
     if self.profile==R1546 and any(tag(x).startswith(("dictation_live_utterance_","dictation_live_lane_")) for x in n):
      time.sleep(.5);continue
     return
   time.sleep(.5)
  raise Blocked("normal_stop_not_observed")
 def cleanup(self,verify_session=True,close_session=True):
  # Caller MUST stop/join poller before requesting any Session operation.
  # After a transport interruption, revoke through normal UI even when
  # authenticated 401 cannot be observed. Report BLOCKED, not verified.
  error=None
  if self.marker.exists() or self.created or self.mcp_changed:
   self.marker.touch(exist_ok=True);self.safe=False
   try:
    if self.created:
     self.cleanup_stage="cleanup_open";self.ensure_guide();self.open_advanced()
     self.cleanup_stage="cleanup_revoke";revoke=self.find("token_revoke_"+self.name,down=True)
     self.tap(self.serial,revoke);self.revoke_tapped=True;self.created=False;time.sleep(.6)
     self.cleanup_stage="cleanup_revoke_verify"
     if verify_session and self.client is not None and self.port is not None:
      try:self.revocation_verified=self.client.verify_revoked()
      except Exception:self.revocation_verified=False
     if not self.revocation_verified:
      error="temporary_token_revocation_unconfirmed";self.cleanup_failure_stage=self.cleanup_stage
    if self.mcp_changed:
     self.cleanup_stage="cleanup_switch";self.open_advanced()
     ctrl=self.find("home_mcp_switch",down=False)
     if checked(ctrl):self.tap(self.serial,ctrl);time.sleep(.5)
     # Restore the exact ordinary switch only after a freshly visible false.
     # A failed UI tap/uncertain state must not be claimed as cleanup.
     self.wait_mcp_switch(False)
     self.mcp_changed=False
   except Exception:
    error="ordinary_token_cleanup_unconfirmed";self.cleanup_failure_stage=self.cleanup_stage
   finally:
    self.cleanup_stage="cleanup_return"
    try:self.close_advanced()
    except Exception:
     self.safe=False;self.cleanup_failure_stage=self.cleanup_stage
    if self.mcp_changed or self.created or (self.revoke_tapped and not self.revocation_verified):self.safe=False
    # Retain marker on uncertainty; normal Guide must not continue through it.
    # The marker stays until transport and credential cleanup both finish.
  if close_session and self.client is not None:
   try:self.client.close()
   except Exception:error="session_close_unconfirmed";self.cleanup_failure_stage="cleanup_transport"
  if self.port is not None:
   try:self.disconnect_forward()
   except Exception:error="forward_removal_unconfirmed";self.cleanup_failure_stage="cleanup_transport"
  if self.port is not None or error:
   self.safe=False
   self.marker.touch(exist_ok=True)
   if not error: self.cleanup_failure_stage="cleanup_transport"
  if not self.safe:raise Blocked(error or "credential_scene_not_cleared")
  self.marker.unlink(missing_ok=True)
  self.cleanup_stage="cleanup_complete"
