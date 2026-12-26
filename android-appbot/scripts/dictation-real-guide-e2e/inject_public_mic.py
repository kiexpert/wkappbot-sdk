"""Host-only injection into one disposable, authenticated Android emulator microphone.
No app hooks, no prepared transcript, no phone access. Use SDK-provided gRPC stubs.
"""
import argparse,hashlib,json,os,pathlib,re,subprocess,sys,time,wave
# No arguments is the self-test: it brings its own stand-in transport, so it needs no gRPC and no device.
if __name__=="__main__" and len(sys.argv)==1:
 import types
 class _Rpc(Exception):
  def __init__(self,code):self._code=code
  def code(self):return self._code
 _codes=types.SimpleNamespace(UNAVAILABLE="UNAVAILABLE",UNAUTHENTICATED="UNAUTHENTICATED",PERMISSION_DENIED="PERMISSION_DENIED")
 _record=lambda **k:types.SimpleNamespace(**k)
 _record.Mono=_record.AUD_FMT_S16=_record.MODE_UNSPECIFIED=0
 for _name,_members in (("grpc",{"RpcError":_Rpc,"StatusCode":_codes}),("google",{}),("google.protobuf",{}),
   ("google.protobuf.empty_pb2",{"Empty":object}),("emulator_controller_pb2",{"AudioFormat":_record,"AudioPacket":lambda **k:k}),
   ("emulator_controller_pb2_grpc",{"EmulatorControllerStub":None})):
  sys.modules[_name]=types.ModuleType(_name);sys.modules[_name].__dict__.update(_members)
import grpc
from emulator_controller_pb2 import AudioFormat,AudioPacket
from emulator_controller_pb2_grpc import EmulatorControllerStub
from google.protobuf.empty_pb2 import Empty
from find_discovery import matching,PORT
PHRASES=(
 ("en-us","The morning train arrives at the central station. Please keep your ticket ready."),
 ("ko","오늘 회의에서 서비스 상태와 배포 권한을 확인합니다."),
 ("ko","지금 버스가 중앙역에 도착합니다. 승차권을 준비해 주세요."),
)
def adb(serial,*args):
 return subprocess.check_output(["adb","-s",serial,*args],text=True,timeout=20)
def validate_emulator(serial):
 if not re.fullmatch(r"emulator-\d+",serial):raise RuntimeError("Refusing non-emulator serial")
 devices=subprocess.check_output(["adb","devices"],text=True,timeout=20)
 listed=[x.split() for x in devices.splitlines()[1:] if x.strip()]
 if listed!=[[serial,"device"]]:raise RuntimeError("Require exactly one disposable emulator, no other ADB targets")
 if adb(serial,"shell","getprop","ro.kernel.qemu").strip()!="1":raise RuntimeError("Not a confirmed virtual device")
 if "arm64-v8a" not in adb(serial,"shell","getprop","ro.product.cpu.abilist").strip().split(","):
  raise RuntimeError("Actual production ARM64 engine admission is unavailable")
def get_client(discovery,serial):
 props=matching(discovery,serial)
 if not props:raise RuntimeError("Authenticated discovery mismatch; no fallback")
 port=int(PORT)
 token=props["grpc.token"]
 metadata=(("authorization","Bearer "+token),)
 for ip in ("[::1]","127.0.0.1"):
  channel=grpc.insecure_channel(ip+":"+str(port))
  stub=EmulatorControllerStub(channel)
  try:
   status=stub.getStatus(Empty(),metadata=metadata,timeout=10)
  except grpc.RpcError as e:
   channel.close()
   if e.code()!=grpc.StatusCode.UNAVAILABLE:raise RuntimeError(f"Authenticated gRPC status rejected: {e.code().name}") from None
   continue
  if not status.booted:channel.close();raise RuntimeError("Emulator not booted")
  # The restricted port must reject credential-free status access.
  try:
   stub.getStatus(Empty(),timeout=5)
  except grpc.RpcError as e:
   if e.code() not in (grpc.StatusCode.UNAUTHENTICATED,grpc.StatusCode.PERMISSION_DENIED):
    channel.close();raise RuntimeError(f"gRPC anonymous check inconclusive: {e.code().name}") from None
  else:
   channel.close();raise RuntimeError("Unexpected anonymous gRPC status access")
  return channel,stub,metadata
 raise RuntimeError("Authenticated loopback gRPC endpoint unavailable")
def pcm(voice,text):
 wav=subprocess.check_output(["espeak-ng","--stdout","-v",voice,"-s","150",text],timeout=30)
 return subprocess.run(["ffmpeg","-nostdin","-v","error","-i","pipe:0","-ac","1","-ar","16000","-f","s16le","pipe:1"],input=wav,stdout=subprocess.PIPE,check=True,timeout=30).stdout
def frames(raw):
 format=AudioFormat(samplingRate=16000,channels=AudioFormat.Mono,format=AudioFormat.AUD_FMT_S16,mode=AudioFormat.MODE_UNSPECIFIED)
 t0=time.monotonic();epoch=time.time_ns()//1000
 for off in range(0,len(raw),640):
  due=t0+off/32000
  delay=due-time.monotonic()
  if delay>0:time.sleep(delay)
  yield AudioPacket(format=format,timestamp=epoch+off*1000000//32000,audio=raw[off:off+640])
def load_table_rows(path):
 rows=json.loads(pathlib.Path(path).read_text(encoding="utf-8"))
 if not isinstance(rows,list) or not rows or any(not isinstance(r,dict) or set(r)!={"id","text"} for r in rows):raise RuntimeError("Table rows must be a non-empty list of exactly id and text")
 return rows
def event(name,**fields):
 print(json.dumps({"event":name,"monotonic_ns":time.monotonic_ns(),**fields}),flush=True)
def run_table(stub,meta,a):
 """One injectAudio stream per row, synthetic Korean voice; table_row_start and table_row events bracket each."""
 for row in load_table_rows(a.rows):
  raw=bytes(32000)+pcm("ko",row["text"])+bytes(64000)
  start=time.monotonic_ns();event("table_row_start",id=row["id"],samples=len(raw)//2)
  try:stub.injectAudio(frames(raw),metadata=meta,timeout=len(raw)/32000+25)
  except grpc.RpcError as e:
   event("stream_failure",case="table",id=row["id"],grpc_status=e.code().name)
   raise
  event("table_row",id=row["id"],start_ns=start,end_ns=time.monotonic_ns())
  time.sleep(a.gap)
def wav_pcm(path):
 with wave.open(str(path),"rb") as f:
  if (f.getnchannels(),f.getsampwidth(),f.getframerate())!=(1,2,16000):raise RuntimeError("Fixture wav must be mono 16 kHz PCM16")
  return f.readframes(f.getnframes())
def main():
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--discovery",type=pathlib.Path,required=True);p.add_argument("--case",choices=("preflight","silence","english","korean1","korean2","table","wav"),required=True);p.add_argument("--rows",type=pathlib.Path);p.add_argument("--gap",type=float,default=2.0);p.add_argument("--wav",type=pathlib.Path);a=p.parse_args()
 validate_emulator(a.serial)
 ch,stub,meta=get_client(a.discovery,a.serial)
 try:
  if a.case=="preflight":
   print("Authenticated loopback status verified; anonymous rejected",flush=True);return
  if a.case=="table":run_table(stub,meta,a);return
  t_synth_start=time.monotonic_ns()
  print(json.dumps({"event":"synthesis_start","case":a.case,"monotonic_ns":t_synth_start}),flush=True)
  if a.case=="silence":raw=bytes(32000*5)
  elif a.case=="wav":raw=bytes(32000)+wav_pcm(a.wav)+bytes(64000)
  else:
   voice,text=PHRASES[{"english":0,"korean1":1,"korean2":2}[a.case]]
   raw=bytes(32000)+pcm(voice,text)+bytes(64000)
  assert len(raw)%2==0 and 32000<=len(raw)<=32000*30
  print(json.dumps({"event":"synthesis_end","case":a.case,"monotonic_ns":time.monotonic_ns(),
                    "samples":len(raw)//2,"sample_rate":16000,"pcm_sha256":hashlib.sha256(raw).hexdigest()}),flush=True)
  print(json.dumps({"event":"stream_start","case":a.case,"monotonic_ns":time.monotonic_ns()}),flush=True)
  try:stub.injectAudio(frames(raw),metadata=meta,timeout=len(raw)/32000+25)
  except grpc.RpcError as e:
   print(json.dumps({"event":"stream_failure","case":a.case,"monotonic_ns":time.monotonic_ns(),"grpc_status":e.code().name}),flush=True)
   raise RuntimeError(f"Authenticated microphone RPC failed: {e.code().name}") from None
  print(json.dumps({"event":"stream_end","case":a.case,"monotonic_ns":time.monotonic_ns()}),flush=True)
 finally:ch.close()
def self_test():
 """Discovery, the authenticated-loopback checks and PCM framing against a stand-in server."""
 import tempfile,types
 closed=[]
 def server(anonymous_allowed,booted=True):
  class Stub:
   def __init__(self,channel):pass
   def getStatus(self,_,metadata=None,timeout=None):
    if metadata is None and not anonymous_allowed:raise grpc.RpcError(grpc.StatusCode.UNAUTHENTICATED)
    return types.SimpleNamespace(booted=booted)
  globals()["EmulatorControllerStub"]=Stub
  grpc.insecure_channel=lambda address:types.SimpleNamespace(close=lambda:closed.append(address))
 bad=rows=0
 def row(name,call,want):
  nonlocal bad,rows
  try:call();got=""
  except RuntimeError as e:got=str(e)
  rows+=1;ok=got==want if not want else want in got;bad+=not ok
  print(("ok   " if ok else "FAIL ")+name+("" if ok else ": "+got))
 with tempfile.TemporaryDirectory() as d:
  ini=pathlib.Path(d)/"pid_1.ini";ini.write_text("port.serial=5554\ngrpc.port="+PORT+"\ngrpc.token=synthetic-fixture-only\n")
  if not hasattr(os,"getuid"):os.getuid=lambda:0
  row("a non-emulator serial is refused",lambda:validate_emulator("R3CN70PHYSICAL"),"Refusing non-emulator serial")
  server(False);row("authenticated endpoint that rejects anonymous is accepted",lambda:get_client(ini,"emulator-5554"),"")
  row("another emulator's discovery file is refused",lambda:get_client(ini,"emulator-5556"),"discovery mismatch")
  server(True);row("an endpoint that answers anonymous is refused",lambda:get_client(ini,"emulator-5554"),"Unexpected anonymous")
  server(False,booted=False);row("an emulator that has not booted is refused",lambda:get_client(ini,"emulator-5554"),"not booted")
 with tempfile.TemporaryDirectory() as d:
  f=pathlib.Path(d)/"rows.json";f.write_text('[{"id":"c01v01","text":"a"}]')
  row("a table of id and text rows loads",lambda:load_table_rows(f),"")
  f.write_text('[{"id":"c01v01"}]')
  row("a table row without text is refused",lambda:load_table_rows(f),"exactly id and text")
 sizes=[len(p["audio"]) for p in frames(bytes(1500))]
 rows+=1;bad+=sizes!=[640,640,220];print(("ok   " if sizes==[640,640,220] else "FAIL ")+"PCM is sent in 640-byte frames")
 print(f"RESULT {rows-bad}/{rows}")
 return 1 if bad else 0
if __name__=="__main__":
 if len(sys.argv)==1:sys.exit(self_test())
 main()
