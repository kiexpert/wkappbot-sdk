"""Only for fresh disposable AVD. Normal UI acceptance, no direct grants or state edits."""
import argparse,re,subprocess,time,xml.etree.ElementTree as ET
from guide_e2e import check_emulator,adb,PACKAGE,tap
def ui(s):
 adb(s,"shell","uiautomator","dump","/sdcard/wk-guide-onboarding.xml")
 return list(ET.fromstring(adb(s,"exec-out","cat","/sdcard/wk-guide-onboarding.xml",binary=True)).iter("node"))
def tag(n):return n.get("resource-id","").rsplit("/",1)[-1]
def one(nodes,pred):
 hits=[n for n in nodes if pred(n) and n.get("enabled")=="true"]
 if len(hits)>1:raise RuntimeError("Ambiguous normal UI control")
 return hits[0] if hits else None
def own(n):return n.get("package")==PACKAGE
def main():
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);a=p.parse_args();s=a.serial;check_emulator(s)
 adb(s,"shell","am","start","-W","-n",PACKAGE+"/.MainActivity")
 deadline=time.monotonic()+240
 pressed_start=False
 while time.monotonic()<deadline:
  try:n=ui(s)
  except (subprocess.SubprocessError,ET.ParseError):time.sleep(1);continue
  owntext=" ".join(x.get("text","") for x in n if own(x))
  if ("받아쓰는 중" in owntext or "마이크 활성" in owntext) and any(own(x) and tag(x)=="home_dictation_card" for x in n):print("Actual normal capture active");return
  if any(x.get("package","").endswith("permissioncontroller") for x in n):
   texts=" ".join(x.get("text","") for x in n).lower()
   # Only grant the normal notification or microphone requests from this test app.
   if not any(x in texts for x in ("appbot","앱봇")):raise RuntimeError("Unexpected permission requester")
   if any(x in texts for x in ("notification","알림")):
    b=one(n,lambda x:x.get("package","").endswith("permissioncontroller") and tag(x)=="permission_allow_button")
   elif pressed_start and any(x in texts for x in ("microphone","record audio","마이크","오디오")):
    b=one(n,lambda x:x.get("package","").endswith("permissioncontroller") and tag(x)=="permission_allow_foreground_only_button")
   else:raise RuntimeError("Unexpected permission prompt")
   if b is None:raise RuntimeError("Expected permission button not found")
   tap(s,b);time.sleep(1);continue
  b=one(n,lambda x:own(x) and tag(x)=="consent_continue_button")
  if b is not None:tap(s,b);time.sleep(1);continue
  b=one(n,lambda x:own(x) and x.get("text")=="자동 받아쓰기 켜기")
  if b is not None and not pressed_start:pressed_start=True;tap(s,b);time.sleep(1);continue
  if any(x in owntext for x in ("모델을 받지 못했어요","받아쓰기를 시작하지 못했어요","마이크 또는 모델 준비에 실패했어요")):raise RuntimeError("Native model/capture preparation failed")
  # First setup may open Android permission settings. Do not change unrelated permissions.
  # Fail with explicit required UI handoff rather than blindly navigate arbitrary settings.
  if any(x.get("package")=="com.android.settings" for x in n) and not any(own(x) for x in n):
   adb(s,"shell","input","keyevent","BACK");time.sleep(1);continue
  time.sleep(1)
 raise RuntimeError("Normal onboarding never reached active capture; no fake state")
if __name__=="__main__":main()
