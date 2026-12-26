"""Host UI proof for actual normal Guide on a fresh disposable test emulator.
Permission onboarding must follow UI; never grant permissions or mutate app data directly.
"""
import argparse,hashlib,json,pathlib,re,subprocess,time,unicodedata,xml.etree.ElementTree as ET
PACKAGE="kr.kivilab.appbot"
def adb(serial,*args,binary=False,timeout=30):
 return subprocess.check_output(["adb","-s",serial,*args],text=not binary,timeout=timeout)
def check_emulator(s):
 assert re.fullmatch(r"emulator-\d+",s),"Refuse any physical ADB device"
 devices=subprocess.check_output(["adb","devices"],text=True,timeout=15)
 assert [x.split() for x in devices.splitlines()[1:] if x.strip()]==[[s,"device"]]
 assert adb(s,"shell","getprop","ro.kernel.qemu").strip()=="1"
 assert "arm64-v8a" in adb(s,"shell","getprop","ro.product.cpu.abilist").strip().split(",")
def dump(s):
 adb(s,"shell","uiautomator","dump","/sdcard/wk-guide-e2e.xml")
 raw=adb(s,"exec-out","cat","/sdcard/wk-guide-e2e.xml",binary=True)
 tree=ET.fromstring(raw)
 own=[x for x in tree.iter("node") if x.get("package")==PACKAGE]
 assert own and not any("fixture_" in x.get("resource-id","") for x in own),"Real app Guide required, not debug fixture"
 return own,raw
def tagged(nodes,tag):
 return [n for n in nodes if n.get("resource-id","").rsplit("/",1)[-1]==tag]
def phrases(nodes):
 return " ".join(n.get("text","") for n in nodes if n.get("text"))
def wait(s,predicate,seconds=60):
 deadline=time.monotonic()+seconds;error=None
 while time.monotonic()<deadline:
  try:
   nodes,raw=dump(s)
   if predicate(nodes):return nodes,raw
  except (subprocess.SubprocessError,ET.ParseError,AssertionError) as e:error=str(e)
  time.sleep(.5)
 raise RuntimeError("Timed out waiting for actual app state: "+str(error))
def tap(s,node):
 a,b,c,d=map(int,re.findall(r"\d+",node.get("bounds","")))
 assert c>a and d>b
 adb(s,"shell","input","tap",str((a+c)//2),str((b+d)//2))
def rowtext(nodes):
 return [phrases(list(n.iter("node"))) for n in tagged(nodes,"dictation_sentence_row")]
def active(nodes):
 return tagged(nodes,"appbot_guide_tab") and tagged(nodes,"home_dictation_card") and "받아쓰는 중 · 자동 음향 분석" in phrases(nodes)
def returned_guide(nodes):
 # Only AFTER exact initial ACTIVE and real noncompact route verification.
 # r1469's owner feed may change its status event to queue lag while its
 # capture-backed live slot remains visible. Do not equate lag with Stop.
 cards=tagged(nodes,"home_dictation_card")
 if len(cards)!=1 or not tagged(nodes,"appbot_guide_tab"):return False
 card=list(cards[0].iter("node"))
 live=tagged(card,"local_dictation_live_progress") or tagged(card,"local_dictation_live_preview")
 status=phrases(tagged(card,"dictation_status_event"))
 # No stopped/revoked/error condition is admitted, and the visible control
 # cannot be the start/restart prompt or the expanded settings view.
 if any(x in phrases(card) for x in ("자동 받아쓰기 켜기","받아쓰기 다시 시작","받아쓰기 중지")):return False
 if "고급 설정 접기" in phrases(nodes):return False
 return bool(live) and status in ("받아쓰는 중 · 자동 음향 분석","받아쓰기가 밀리고 있어요.")
def dimensions(s):
 x=re.findall(r"(\d+)x(\d+)",adb(s,"shell","wm","size"))
 assert x
 return map(int,x[-1])
def scroll(s,down):
 w,h=dimensions(s)
 a,b=(.76,.28) if down else (.28,.76)
 adb(s,"shell","input","swipe",str(w//2),str(int(a*h)),str(w//2),str(int(b*h)),"300")
def advanced_toggle(s):
 # Keep legitimate normal navigation bounded if the toggle is outside the visible viewport.
 for _ in range(18):
  n,_=dump(s);b=tagged(n,"home_advanced_toggle")
  if len(b)==1:return b[0]
  if len(b)>1:raise RuntimeError("Ambiguous Advanced controls")
  scroll(s,False);time.sleep(.4)
 raise RuntimeError("Normal Advanced toggle not visible")
def inspect_route(s,out):
 # r1469 route is intentionally shown only in non-compact Advanced settings.
 tap(s,advanced_toggle(s))
 route=None
 for _ in range(18):
  time.sleep(.5);n,raw=dump(s)
  found=[x.get("text","") for x in n if x.get("text","").startswith("현재 입력:") and "확인 중" not in x.get("text","")]
  if found:
   assert len(set(found))==1;route=found[0];save(out,"00-real-route",raw,s);break
  scroll(s,True)
 if route is None:raise RuntimeError("Actual r1469 noncompact capture route not observed")
 tap(s,advanced_toggle(s))
 consecutive=0
 for _ in range(18):
  time.sleep(.4);n,raw=dump(s)
  if returned_guide(n):
   consecutive+=1
   if consecutive>=2:
    save(out,"00-normal-guide-return",raw,s)
    print("Actual Guide returned; observed status: "+phrases(tagged(n,"dictation_status_event")),flush=True)
    return route,n,raw
   continue
  consecutive=0
  scroll(s,False)
 raise RuntimeError("Could not return to capture-backed normal Guide")
def cer(expected,observed):
 def norm(x):return "".join(c.lower() for c in unicodedata.normalize("NFC",x) if c.isalnum())
 a,b=norm(expected),norm(observed);prev=list(range(len(b)+1))
 for i,c in enumerate(a,1):
  cur=[i]
  for j,d in enumerate(b,1):cur.append(min(prev[j]+1,cur[j-1]+1,prev[j-1]+(c!=d)))
  prev=cur
 return {"edits":prev[-1],"reference_chars":len(a),"cer":prev[-1]/max(1,len(a))}
def save(out,name,raw,s):
 (out/(name+".xml")).write_bytes(raw)
 (out/(name+".png")).write_bytes(adb(s,"exec-out","screencap","-p",binary=True))
def main():
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--discovery",type=pathlib.Path,required=True);p.add_argument("--output",type=pathlib.Path,required=True);p.add_argument("--apk-sha256",required=True);a=p.parse_args();s=a.serial;check_emulator(s)
 assert re.fullmatch(r"[0-9a-f]{64}",a.apk_sha256)
 # Verify installed APK bytes via ADB read-only, not merely claim supplied hash.
 path=adb(s,"shell","pm","path",PACKAGE).strip()
 assert path.startswith("package:") and "\n" not in path, "Require single signed release APK"
 installed=adb(s,"exec-out","cat",path[len("package:"):],binary=True,timeout=120)
 assert hashlib.sha256(installed).hexdigest()==a.apk_sha256,"Installed release digest mismatch"
 del installed
 a.output.mkdir(parents=True,exist_ok=False)
 # Test runner first installs a known signed APK, then normal emulator UI consent, notification and mic permission.
 # The script checks state, not bypasses the normal grant flow or directly starts the worker.
 nodes,raw=wait(s,active,180)
 route,nodes,raw=inspect_route(s,a.output)
 save(a.output,"00-ready",raw,s)
 before=rowtext(nodes)
 assert not before,"Fresh disposable emulator archive required"
 results={"scope":"actual normal r1469 Guide + external virtual microphone + production worker","apk_sha256":a.apk_sha256,"actual_capture_route":route,"before_rows":before,"cases":[],"live_progress_seen":False,"live_preview_seen":False}
 cases=(("silence",(),"",False),
        ("korean1",("회의","서비스","배포"),"오늘 회의에서 서비스 상태와 배포 권한을 확인합니다.",True),
        ("korean2",("버스","중앙역","도착","승차권"),"지금 버스가 중앙역에 도착합니다. 승차권을 준비해 주세요.",True),
        ("english",("train","station","ticket"),"The morning train arrives at the central station. Please keep your ticket ready.",False))
 for case,wanted,expected,required in cases:
  cmd=["python3",str(pathlib.Path(__file__).with_name("inject_public_mic.py")),"--serial",s,"--discovery",str(a.discovery),"--case",case]
  proc=subprocess.Popen(cmd,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True)
  with (a.output.parent/"state.txt").open("a") as state:state.write("Virtual mic subprocess started: "+case+"\n")
  live_seen=False;preview_seen=False;progress_samples=0;caption_samples=0;preview_texts=[]
  try:
   while proc.poll() is None:
    n,raw=dump(s)
    if tagged(n,"local_dictation_live_progress"):live_seen=True;progress_samples+=1
    if tagged(n,"local_dictation_live_preview"):
     preview_seen=True;caption_samples+=1
     texts=[phrases(list(x.iter("node"))) for x in tagged(n,"local_dictation_live_preview")]
     preview_texts.extend(x for x in texts if x not in preview_texts)
    if (live_seen or preview_seen) and not (a.output/(case+"-live.xml")).exists():save(a.output,case+"-live",raw,s)
    time.sleep(.4)
   stdout,stderr=proc.communicate(timeout=10)
   assert proc.returncode==0,"Microphone injection failed"
   with (a.output.parent/"state.txt").open("a") as state:state.write("Virtual mic stream completed: "+case+"\n")
  finally:
   if proc.poll() is None:proc.kill();proc.wait()
  new=[]
  if case=="silence":
   time.sleep(6);n,raw=dump(s);assert rowtext(n)==before,"Silence admitted a sentence"
  elif required:
   n,raw=wait(s,lambda n:len(rowtext(n))>len(before),120)
   new=[x for x in rowtext(n) if x not in before]
   assert new,"New real sentence not visible"
   assert any(w in " ".join(new).lower() for w in wanted),"Recognition did not match public Korean test speech"
   assert live_seen or preview_seen,"No live state observed during controlled Korean speech"
   before=rowtext(n)
  else:
   # Exact r1469 Whisper uses language=ko; English is a measured challenge, not a pass gate.
   try:n,raw=wait(s,lambda n:len(rowtext(n))>len(before),30)
   except RuntimeError:n,raw=dump(s)
   new=[x for x in rowtext(n) if x not in before];before=rowtext(n)
  save(a.output,case+"-end",raw,s)
  observed=" ".join(re.sub(r"^(?:익명|화자[^:]*|잡음)\s*:\s*","",x).replace("ⓘ","") for x in new)
  results["cases"].append({"case":case,"required":required,"injection":stdout.strip(),"live_progress":live_seen,"live_preview":preview_seen,"progress_samples":progress_samples,"caption_samples":caption_samples,"preview_texts":preview_texts,"expected":expected,"observed":observed,"score":cer(expected,observed) if expected else None,"rows":before})
  results["live_progress_seen"]|=live_seen;results["live_preview_seen"]|=preview_seen
 # Normal history navigation button, no fixture activity.
 for _ in range(12):
  n,_=dump(s);open_node=tagged(n,"home_dictation_open")
  if len(open_node)==1:break
  if len(open_node)>1:raise RuntimeError("Ambiguous records control")
  scroll(s,True);time.sleep(.4)
 else:raise RuntimeError("Normal records control not visible")
 tap(s,open_node[0])
 n,raw=wait(s,lambda n:tagged(n,"dictation_records_back") and tagged(n,"local_dictation_timeline"),30)
 save(a.output,"records",raw,s)
 collected=[]
 required_words=(("회의","서비스","배포"),("버스","중앙역","도착","승차권"))
 for i in range(13):
  collected.extend(x for x in rowtext(n) if x not in collected)
  if all(any(w in " ".join(collected).lower() for w in words) for words in required_words):
   if i:save(a.output,"records-earlier-korean",raw,s)
   break
  scroll(s,False);time.sleep(.4);n,raw=dump(s)
 else:raise RuntimeError("Recognized Korean text missing in full real archive")
 results["records_rows"]=collected
 # UI visible state only; actual decoding success not per-word accuracy or physical speaker separation.
 (a.output/"result.json").write_text(json.dumps(results,ensure_ascii=False,indent=2))
if __name__=="__main__":main()
