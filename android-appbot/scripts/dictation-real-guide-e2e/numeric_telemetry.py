"""QA-only local authenticated numeric status. Never save/print bearer, session, skill content or raw status.
A normal temporary test token obtained from an isolated signed AVD UI is required.
No debug receiver/preferences, gate bypass, proxy, public tunnel, or raw PCM.
"""
import http.client,json,re,time,threading,pathlib,socket
from contextlib import contextmanager
from dataclasses import dataclass

QUEUE_FIELDS=("queued_ms","peak_queued_ms","capacity_frames","dropped_frames","dropped_samples",
              "route_discarded_samples","platform_estimated_lost_samples")
STAGES=("plain_asr","lexical_asr","acoustic_hint","vad","archive","live_preview")
STAGE_FIELDS=("count","last_ms","last_audio_ms","max_ms","max_audio_ms","total_wall_ms","total_audio_ms","total_wall_us")
PRESSURE={"keeping_up","behind","lost"}
VARIANTS={"not_loaded","baseline","dotprod"}
PHASES={"off","starting","active","stopping"}
SKILL_ID=re.compile(r"[A-Za-z0-9._-]{1,120}")
INTENT=("skill","search","signed","Guide","dictation","numeric","queue","diagnostics")
RELEVANT="appbot-android-dictation-signed-guide-qa"
class Blocked(RuntimeError):
 """Only fixed sanitised category may be written to evidence."""
 def __init__(self,category):super().__init__(category)

def counter(value,fields):
 if not isinstance(value,dict):raise Blocked("numeric_schema_invalid")
 result={}
 for key in fields:
  number=value.get(key)
  if type(number) is not int or number<0 or number>(2**63-1):raise Blocked("numeric_schema_invalid")
  result[key]=number
 return result

def project_status(raw):
 """Allowlisted numeric counters/enums only, distinct unknown queue and explicit zero."""
 if not isinstance(raw,dict) or raw.get("ok") is not True or raw.get("schema")!=1:raise Blocked("status_schema_invalid")
 phase=raw.get("phase");variant=raw.get("native_variant")
 if phase not in PHASES or variant not in VARIANTS:raise Blocked("status_enum_invalid")
 if "capture_queue" not in raw:raise Blocked("capture_queue_missing")
 out={"phase":phase,"native_variant":variant,"capture_queue":None}
 q=raw["capture_queue"]
 if q is None:return out
 if phase!="active":raise Blocked("capture_queue_outside_active")
 result=counter(q,QUEUE_FIELDS)
 pressure=q.get("current_pressure");loss=q.get("historical_loss")
 if pressure not in PRESSURE or type(loss) is not bool:raise Blocked("queue_state_invalid")
 result.update(current_pressure=pressure,historical_loss=loss)
 timing=q.get("worker_timing")
 if timing is None:result["worker_timing"]=None
 elif isinstance(timing,dict):result["worker_timing"]={k:counter(timing.get(k),STAGE_FIELDS) for k in STAGES}
 else:raise Blocked("timing_schema_invalid")
 out["capture_queue"]=result
 return out

def refusal_missing(text):
 # Exact documented release gate response. Only names in this bounded list
 # may be read, never execute arbitrary returned instructions.
 m=re.fullmatch(r"REFUSED\[skills-lock\]: This action did NOT run: this session has not read the required skills \(list version [A-Za-z0-9._-]{1,120}\)\. No read and no gateway receipt has arrived for: (.+?)\. Read each with wkappbot_cli args \"skill read <id>\" \(the phone or the gateway answers it\), then retry; the ones already received are kept\.",text,re.S)
 if not m:return None
 ids=m.group(1).split(", ")
 if not 0<len(ids)<=32 or len(set(ids))!=len(ids) or not all(SKILL_ID.fullmatch(x) for x in ids):raise Blocked("required_skills_invalid")
 return ids

def modern_refusal(text):
 # Exact r1546 McpActionGate grammar. The repeated first ID is corroboration,
 # not a command to execute. Construct only our own bounded read argv.
 m=re.fullmatch(r'REFUSED\[skills-lock\]: This action did NOT run: this session has not read the required skills \(list version ([A-Za-z0-9._-]{1,120})\)\. No read and no gateway receipt has arrived for: (.+?)\. Read each with wkappbot_cli \{"args":\["skill","read","([A-Za-z0-9._-]{1,120})"\],"budget":200000\} \(the phone or the gateway answers it; a read cut by the output budget does not count\), then retry; the ones already received are kept\.',text,re.S)
 if not m:return None
 version,ids,first=m.groups()
 ids=ids.split(", ")
 if not 0<len(ids)<=32 or len(set(ids))!=len(ids) or not all(SKILL_ID.fullmatch(x) and x not in (".","..") for x in ids) or ids[0]!=first:
  raise Blocked("required_skills_invalid")
 return version,ids

def complete_modern_skill_text(body):
 # The server itself compares the full pre/post-budget content and credits
 # only an unchanged response. We additionally reject locally observable
 # truncation markers and over-budget/empty first text. Successful ordinary
 # same-session status remains mandatory; absence of a marker alone is no proof.
 return bool(body.strip()) and len(body.encode("utf-8"))<=200000 and not any(
  marker in body for marker in ("[budget: kept "," items dropped]","_dropped_keys","…[+")) and not re.search(r"…\[\d+ chars\]",body)

class Session:
 def __init__(self,port,token,modern=False):
  if type(port) is not int or not 1024<=port<=65535 or not isinstance(token,str) or re.fullmatch(r"[a-f0-9]{48}",token) is None:
   raise Blocked("local_temporary_token_invalid")
  self.port=port;self._token=token;self._session=None;self._id=0;self._modern=modern is True
  self.skills_read=0;self.bootstrapped=False
  self._transport_lock=threading.Lock();self._active_conn=None;self._interrupted=False
 def _post(self,method,params=None,notification=False,initial=False,revoked=False):
  if self._token is None:raise Blocked("session_closed")
  if not initial and self._session is None:raise Blocked("session_not_minted")
  self._id+=1
  body={"jsonrpc":"2.0","method":method}
  if not notification:body["id"]=self._id
  if params is not None:body["params"]=params
  headers={"Authorization":"Bearer "+self._token,"Accept":"application/json","Content-Type":"application/json","Connection":"close"}
  if self._session is not None:headers["Mcp-Session-Id"]=self._session
  # HTTPConnection never follows redirects or uses environment proxies.
  c=http.client.HTTPConnection("127.0.0.1",self.port,timeout=10)
  with self._transport_lock:
   if self._interrupted:raise Blocked("mcp_transport_interrupted")
   if self._active_conn is not None:raise Blocked("concurrent_mcp_session")
   self._active_conn=c
  try:
   c.request("POST","/mcp",json.dumps(body,separators=(",",":")).encode(),headers)
   r=c.getresponse()
   # McpServer.kt emits Mcp-Session-Id only on initialize. Subsequent
   # omission is therefore expected; any present header must match exactly.
   session_headers=[v for k,v in r.getheaders() if k.lower()=="mcp-session-id"]
   if len(session_headers)>1 or any(not isinstance(v,str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,128}",v) for v in session_headers):
    raise Blocked("mcp_session_header_invalid")
   if not initial or revoked:
    if session_headers and session_headers!=[self._session]:raise Blocked("mcp_session_changed")
   if revoked:return r.status==401
   if notification:
    if r.status!=202:raise Blocked("mcp_notification_rejected")
    return None
   if r.status!=200:raise Blocked("mcp_http_"+str(r.status) if r.status in (401,403,404,503) else "mcp_http_rejected")
   if initial:
    if len(session_headers)!=1:raise Blocked("mcp_session_missing")
    if self._session is not None:raise Blocked("mcp_session_already_minted")
    self._session=session_headers[0]
   payload=r.read(8*1024*1024+1)
   if len(payload)>8*1024*1024:raise Blocked("mcp_reply_too_large")
   decoded=json.loads(payload)
   if decoded.get("jsonrpc")!="2.0" or decoded.get("id")!=self._id or "error" in decoded:raise Blocked("mcp_rpc_rejected")
   result=decoded.get("result")
   if not isinstance(result,dict):raise Blocked("mcp_result_invalid")
   return result
  except Blocked:raise
  except (OSError,ValueError,TypeError,AttributeError,http.client.HTTPException):raise Blocked("mcp_transport_or_parse") from None
  finally:
   try:c.close()
   finally:
    with self._transport_lock:
     if self._active_conn is c:self._active_conn=None
 def interrupt_transport(self):
  # Only shutdown transport, never send a request or mutate the session while
  # the poller owns it. Mark interrupted so a late-starting call fails closed.
  with self._transport_lock:
   self._interrupted=True
   c=self._active_conn
   if c is not None:
    sock=getattr(c,"sock",None)
    if sock is not None:
     try:sock.shutdown(socket.SHUT_RDWR)
     except OSError:pass
    try:c.close()
    except OSError:pass
 def initialize(self):
  self._post("initialize",{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"signed-guide-qa-numeric","version":"1"}},initial=True)
  self._post("notifications/initialized",notification=True)
 def _call(self,argv):
  # No arbitrary commands, no execute/agent dispatch. Only required skill
  # reads, the actual named intent search and foreground dictation/status.
  if tuple(argv) not in (INTENT,("dictation","status")) and not (len(argv)==3 and tuple(argv[:2])==("skill","read") and SKILL_ID.fullmatch(argv[2])):
   raise Blocked("unexpected_telemetry_command")
  args={"args":list(argv)}
  if self._modern and tuple(argv[:2])==("skill","read"):args["budget"]=200000
  r=self._post("tools/call",{"name":"wkappbot_cli","arguments":args})
  c=r.get("content")
  if not isinstance(c,list) or not c or not isinstance(c[0],dict) or c[0].get("type")!="text" or not isinstance(c[0].get("text"),str):
   raise Blocked("mcp_content_invalid")
  return r.get("isError",False) is True,c[0]["text"]
 def read(self,id):
  bad,body=self._call(("skill","read",id))
  if bad or not body.strip():raise Blocked("skill_read_refused")
  if self._modern and not complete_modern_skill_text(body):raise Blocked("skill_read_truncated_or_unverified")
  # Complete response requested and received, not a projected quote. The
  # server itself validates/credits the exact read; do not fabricate receipt.
  self.skills_read+=1
 def admit(self):
  self.initialize()
  # Exact real intent search. Missing catalog/skill result remains blocked.
  bad,body=self._call(INTENT)
  if bad or not re.search(r"(?<![A-Za-z0-9._-])"+re.escape(RELEVANT)+r"(?![A-Za-z0-9._-])",body):raise Blocked("relevant_skill_search_not_proven")
  self.read(RELEVANT)
  seen=set();version=None
  for _ in range(4):
   bad,body=self._call(("dictation","status"))
   if not bad:
    try:sample=project_status(json.loads(body))
    except (ValueError,TypeError):raise Blocked("status_json_invalid") from None
    self.bootstrapped=True;return sample
   if self._modern:
    parsed=modern_refusal(body)
    if parsed is None:raise Blocked("required_catalog_or_harness_refused")
    current_version,missing=parsed
    if version is not None and current_version!=version:raise Blocked("required_skills_version_changed")
    version=current_version
   else:
    missing=refusal_missing(body)
    if missing is None:raise Blocked("required_catalog_or_harness_refused")
   if any(k in seen for k in missing):raise Blocked("required_skill_receipt_unverified")
   seen.update(missing)
   for skill in missing:self.read(skill)
  raise Blocked("required_skill_admission_unconfirmed")
 def read_status(self):
  if not self.bootstrapped:raise Blocked("status_not_admitted")
  bad,body=self._call(("dictation","status"))
  if bad:raise Blocked("status_later_refused")
  try:return project_status(json.loads(body))
  except (ValueError,TypeError):raise Blocked("status_json_invalid") from None
 def verify_revoked(self):
  return self._post("tools/call",{"name":"wkappbot_cli","arguments":{"args":["dictation","status"]}},initial=True,revoked=True)
 def close(self):
  with self._transport_lock:
   if self._active_conn is not None:raise Blocked("mcp_session_still_owned_by_poller")
   self._token=None;self._session=None;self.bootstrapped=False;self._interrupted=True

class NumericPoller:
 """Single serial read-only worker. Never pile up late requests. Numeric JSONL only."""
 def __init__(self,client,path,period=.5):
  self.client=client;self.path=pathlib.Path(path);self.period=period;self.stop=threading.Event()
  self.stage="pre_capture";self.lock=threading.Lock();self.thread=None;self.samples=0;self.blocked=None
 def mark(self,stage):
  if stage not in ("pre_capture","startup","quiet","silence","korean1","korean2","english","recovery","loss","stop"):raise ValueError("unknown diagnostic stage")
  with self.lock:self.stage=stage
 def start(self):
  if self.thread is not None:raise RuntimeError("poller already started")
  self.thread=threading.Thread(target=self._guarded_run,name="signed-guide-numeric",daemon=True);self.thread.start()
 def _guarded_run(self):
  try:self._run()
  except Exception:self.blocked="numeric_poll_evidence_unavailable"
 def _run(self):
  with self.path.open("x") as f:
   while not self.stop.is_set():
    ns=time.monotonic_ns()
    with self.lock:stage=self.stage
    try:row=self.client.read_status()
    except Blocked as e:
     self.blocked=str(e);f.write(json.dumps({"ns":ns,"stage":stage,"result":"BLOCKED","category":self.blocked})+"\n");f.flush();return
    done=time.monotonic_ns();data={"ns":ns,"completed_ns":done,"stage":stage,"duration_ms":(done-ns)/1e6,"status":row}
    f.write(json.dumps(data,separators=(",",":"))+"\n");f.flush();self.samples+=1
    self.stop.wait(max(0,self.period-(done-ns)/1e9))
 def close(self):
  self.stop.set()
  if self.thread is not None:
   self.thread.join(12)
   if self.thread.is_alive():raise Blocked("poller_not_stopped")

 def interrupt_and_join(self,seconds=12):
  self.stop.set();self.client.interrupt_transport()
  if self.thread is not None:self.thread.join(seconds)
  return self.thread is None or not self.thread.is_alive()
