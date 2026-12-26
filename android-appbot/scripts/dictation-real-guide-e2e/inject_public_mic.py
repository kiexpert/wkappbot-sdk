"""Host-only injection into one disposable, authenticated Android emulator microphone.
No app hooks, no prepared transcript, no phone access. Use SDK-provided gRPC stubs.
"""
import argparse,hashlib,json,os,pathlib,re,subprocess,time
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
def main():
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--discovery",type=pathlib.Path,required=True);p.add_argument("--case",choices=("preflight","silence","english","korean1","korean2"),required=True);a=p.parse_args()
 validate_emulator(a.serial)
 ch,stub,meta=get_client(a.discovery,a.serial)
 try:
  if a.case=="preflight":
   print("Authenticated loopback status verified; anonymous rejected",flush=True);return
  t_synth_start=time.monotonic_ns()
  print(json.dumps({"event":"synthesis_start","case":a.case,"monotonic_ns":t_synth_start}),flush=True)
  if a.case=="silence":raw=bytes(32000*5)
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
if __name__=="__main__":main()
