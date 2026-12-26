"""Fresh disposable AVD only; ordinary AppBot consent and OS notification/mic UI."""
import argparse,pathlib,re,subprocess,time,xml.etree.ElementTree as ET
from renderer_profile import from_evidence,LEGACY
from guide_e2e import check_emulator,adb,PACKAGE,tap,scroll,save,fresh_ui,active,returned_guide

def ui(s):
 return fresh_ui(s)
def tag(n):return n.get("resource-id","").rsplit("/",1)[-1]
def one(nodes,pred):
 hits=[n for n in nodes if pred(n) and n.get("enabled")=="true"]
 if len(hits)>1:raise RuntimeError("Ambiguous normal UI control")
 return hits[0] if hits else None
def own(n):return n.get("package")==PACKAGE
def permission_controller(n):return n.get("package","") in ("com.android.permissioncontroller","com.google.android.permissioncontroller")
def grant(s,name):
 # Read-only system evidence. Never grant via ADB or edit private app data.
 data=adb(s,"shell","dumpsys","package",PACKAGE)
 return bool(re.search(r"android\.permission\."+name+r": granted=true(?:[,\s]|$)",data))

def main(telemetry=None):
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--evidence",type=pathlib.Path,required=True);a=p.parse_args();s=a.serial;check_emulator(s)
 profile=from_evidence(a.evidence.parent)
 a.evidence.mkdir(parents=True,exist_ok=True)
 adb(s,"shell","am","start","-W","-n",PACKAGE+"/.MainActivity")
 deadline=time.monotonic()+180
 pressed_start=False;notification_clicked=False;notification_confirmed=False;notification_clicked_at=0
 notification_scrolls=0;start_scrolls=0;telemetry_prepared=False
 while time.monotonic()<deadline:
  try:n,raw=ui(s)
  except (subprocess.SubprocessError,ET.ParseError,AssertionError):time.sleep(1);continue
  owntext=" ".join(x.get("text","") for x in n if own(x))
  if all(own(x) and "fixture_" not in x.get("resource-id","") for x in n) and active(n,profile) and returned_guide(n,profile):
   if not (grant(s,"POST_NOTIFICATIONS") and grant(s,"RECORD_AUDIO")):raise RuntimeError("Active state without required OS grants")
   save(a.evidence,"04-actual-active",raw,s);print("Actual normal capture active",flush=True);return
  if any(permission_controller(x) for x in n):
   texts=" ".join(x.get("text","") for x in n if permission_controller(x)).lower()
   if not any(x in texts for x in ("appbot","앱봇")):raise RuntimeError("Unexpected permission requester")
   if any(x in texts for x in ("notification","알림")):
    b=one(n,lambda x:permission_controller(x) and tag(x)=="permission_allow_button")
    stage="01-notification-os-consent"
   elif pressed_start and any(x in texts for x in ("microphone","record audio","마이크","오디오")):
    b=one(n,lambda x:permission_controller(x) and tag(x)=="permission_allow_foreground_only_button")
    stage="03-microphone-os-consent"
   else:raise RuntimeError("Unexpected permission prompt")
   if b is None:raise RuntimeError("Expected permission button not found")
   if (a.evidence/(stage+".xml")).exists():raise RuntimeError("Identical permission prompt recurred; do not repeatedly grant")
   save(a.evidence,stage,raw,s);tap(s,b);print("Normal AppBot "+stage+" selected",flush=True);time.sleep(1);continue
  b=one(n,lambda x:own(x) and tag(x)=="consent_continue_button")
  if b is not None:
   save(a.evidence,"00-app-consent",raw,s);tap(s,b);time.sleep(1);continue
  if any(x.get("package")=="com.android.settings" for x in n) and not any(own(x) for x in n):
   # No battery/accessibility/overlay/unknown-source changes. If the notification
   # action routed to Settings rather than OS dialog, preserve the screen and stop.
   if notification_clicked and not notification_confirmed:
    save(a.evidence,"01-notification-settings-blocked",raw,s)
    raise RuntimeError("Normal notification action opened settings; no unrelated setting changes")
   adb(s,"shell","input","keyevent","BACK");time.sleep(1);continue
  guide=any(own(x) and tag(x)=="appbot_guide_tab" for x in n)
  if not guide:time.sleep(1);continue
  if not grant(s,"POST_NOTIFICATIONS"):
   if notification_clicked:
    if time.monotonic()-notification_clicked_at>25:
     save(a.evidence,"01-notification-unconfirmed",raw,s)
     raise RuntimeError("AppBot notification consent not confirmed")
    time.sleep(1);continue
   # r1469 blocks dictation start until notification permission; normal checklist
   # item 4 invokes launchNotificationPermission through the actual app UI.
   b=one(n,lambda x:own(x) and tag(x)=="checklist_button_4")
   if b is not None:
    save(a.evidence,"01-notification-checklist",raw,s)
    notification_clicked=True;notification_clicked_at=time.monotonic()
    tap(s,b);print("Normal AppBot notification checklist selected",flush=True);time.sleep(1);continue
   if notification_scrolls>=12:raise RuntimeError("Normal AppBot notification checklist button not visible")
   scroll(s,True);notification_scrolls+=1;time.sleep(.5);continue
  if not notification_confirmed:
   notification_confirmed=True
   save(a.evidence,"02-notification-os-granted",raw,s)
   print("Read-only OS POST_NOTIFICATIONS grant confirmed",flush=True)
  if telemetry is not None and not telemetry_prepared:
   telemetry.prepare();telemetry_prepared=True
   continue # UI may have changed during legitimate named-token setup
  if not pressed_start:
   b=one(n,lambda x:own(x) and x.get("text")=="자동 받아쓰기 켜기")
   if b is not None:
    save(a.evidence,"02-dictation-start",raw,s)
    pressed_start=True;tap(s,b)
    if telemetry is not None:telemetry.mark("startup")
    # Model download/native worker readiness is separate from UI consent.
    deadline=time.monotonic()+720
    print("Normal Guide dictation start selected; waiting for native model",flush=True);time.sleep(1);continue
   if start_scrolls>=12:raise RuntimeError("Normal Guide start button not visible")
   scroll(s,False);start_scrolls+=1;time.sleep(.5);continue
  if any(x in owntext for x in ("모델을 받지 못했어요","받아쓰기를 시작하지 못했어요","마이크 또는 모델 준비에 실패했어요")):
   save(a.evidence,"04-native-model-blocked",raw,s)
   raise RuntimeError("Native model/capture preparation failed")
  if "기존 앱봇 알림을 허용해 주세요" in owntext:raise RuntimeError("Notification gate still blocks capture after grant")
  time.sleep(1)
 raise RuntimeError("Normal onboarding/model never reached active capture; no fake state")
def self_test():
 """No arguments: drive main() against a scripted screen; no device is touched."""
 import sys,tempfile
 real=(check_emulator,adb,ui,tap,save,from_evidence)
 def node(**a):return ET.Element("node",a)
 card=node(package=PACKAGE,**{"resource-id":"home_dictation_card"})
 card.append(node(package=PACKAGE,text="받아쓰는 중 · 자동 음향 분석",**{"resource-id":"dictation_status_event"}))
 card.append(node(package=PACKAGE,text="(대기 중)…",**{"resource-id":"local_dictation_live_progress"}))
 guide=node(package=PACKAGE,**{"resource-id":"appbot_guide_tab"})
 active_screen=[guide,*card.iter("node")]
 def run(screen,granted):
  g=globals();saved=[]
  g.update(from_evidence=lambda p:LEGACY,check_emulator=lambda s:None,tap=lambda s,n:None,ui=lambda s:(screen,b"<x/>"),save=lambda o,name,raw,s:saved.append(name),
           adb=lambda s,*a,**k:"android.permission.POST_NOTIFICATIONS: granted=true\nandroid.permission.RECORD_AUDIO: granted="+granted+"\n")
  with tempfile.TemporaryDirectory() as d:
   sys.argv=[sys.argv[0],"--serial","emulator-5554","--evidence",d]
   try:main();return "active",saved
   except RuntimeError as e:return str(e),saved
   finally:sys.argv=sys.argv[:1];g.update(zip(("check_emulator","adb","ui","tap","save","from_evidence"),real))
 asker=node(package="com.android.permissioncontroller",text="Allow OtherApp to send notifications?")
 rows=(("active screen with both grants is accepted",run(active_screen,"true"),"active"),
       ("active screen without the microphone grant is refused",run(active_screen,"false"),"Active state without required OS grants"),
       ("a prompt for another app is refused",run([asker],"true"),"Unexpected permission requester"))
 bad=0
 for name,(got,_),want in rows:
  bad+=got!=want;print(("ok   " if got==want else "FAIL ")+name+("" if got==want else ": "+got))
 try:one([node(enabled="true"),node(enabled="true")],lambda n:True)
 except RuntimeError:print("ok   two matching controls are refused")
 else:bad+=1;print("FAIL two matching controls were accepted")
 print(f"RESULT {len(rows)+1-bad}/{len(rows)+1}")
 return 1 if bad else 0
if __name__=="__main__":
 import sys
 if len(sys.argv)==1:sys.exit(self_test())
 main()
