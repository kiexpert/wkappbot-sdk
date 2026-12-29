"""Host UI proof for actual normal Guide on a fresh disposable test emulator.
Permission onboarding must follow UI; never grant permissions or mutate app data directly.
"""
import os,argparse,hashlib,json,pathlib,re,subprocess,time,unicodedata,uuid,xml.etree.ElementTree as ET
from renderer_profile import LEGACY,RENDERER,VAD,R1546,VAD_PROFILES,MODERN_PROFILES,from_evidence,renderer_ready,renderer_route,quiet_ready,quality_sample,quality_verdict,queue_state,LOST,expected_word,single_label,card_nodes
from utterance_observation import verdict as utterance_verdict,added_archive_rows
PACKAGE="kr.kivilab.appbot"
def adb(serial,*args,binary=False,timeout=30):
 return subprocess.check_output(["adb","-s",serial,*args],text=not binary,timeout=timeout)
def check_emulator(s):
 assert re.fullmatch(r"emulator-\d+",s),"Refuse any physical ADB device"
 devices=subprocess.check_output(["adb","devices"],text=True,timeout=15)
 assert [x.split() for x in devices.splitlines()[1:] if x.strip()]==[[s,"device"]]
 assert adb(s,"shell","getprop","ro.kernel.qemu").strip()=="1"
 assert "arm64-v8a" in adb(s,"shell","getprop","ro.product.cpu.abilist").strip().split(",")
def fresh_ui(s):
 # Unique paths prevent reuse of stale XML; uiautomator may exit 0 on error.
 path="/sdcard/wk-guide-"+uuid.uuid4().hex+".xml"
 try:
  result=adb(s,"shell","uiautomator","dump",path).strip()
  if result!="UI hierchary dumped to: "+path:raise AssertionError("Fresh UI dump did not report success")
  raw=adb(s,"exec-out","cat",path,binary=True)
  if not raw:raise AssertionError("Fresh UI dump empty")
  nodes=list(ET.fromstring(raw).iter("node"))
  if not nodes:raise AssertionError("Fresh UI dump has no visible nodes")
  return nodes,raw
 finally:
  adb(s,"shell","rm","-f",path)
def dump(s):
 _,raw=fresh_ui(s)
 return own_nodes(raw),raw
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
def active(nodes,profile=LEGACY):
 if profile in MODERN_PROFILES:return renderer_ready(nodes,profile)
 return tagged(nodes,"appbot_guide_tab") and tagged(nodes,"home_dictation_card") and "속삭속기 중 · 자동 음향 분석" in phrases(nodes)
def returned_guide(nodes,profile=LEGACY):
 if profile in MODERN_PROFILES:return renderer_ready(nodes,profile)
 # Only AFTER exact initial ACTIVE; real noncompact route is independently required before speech.
 # r1469's owner feed may change its status event to queue lag while its
 # capture-backed live slot remains visible. Do not equate lag with Stop.
 cards=tagged(nodes,"home_dictation_card")
 if len(cards)!=1 or not tagged(nodes,"appbot_guide_tab"):return False
 card=list(cards[0].iter("node"))
 live=tagged(card,"local_dictation_live_progress") or tagged(card,"local_dictation_live_preview")
 status=phrases(tagged(card,"dictation_status_event"))
 # No stopped/revoked/error condition is admitted, and the visible control
 # cannot be the start/restart prompt or the expanded settings view.
 if any(x in phrases(card) for x in ("자동 속삭속기 켜기","속삭속기 다시 시작","속삭속기 중지")):return False
 if "고급 설정 접기" in phrases(nodes):return False
 return bool(live) and status in ("속삭속기 중 · 자동 음향 분석","속삭속기가 밀리고 있어요.")
def own_nodes(raw):
 tree=ET.fromstring(raw)
 own=list(tree.iter("node"))
 if not own or any(x.get("package")!=PACKAGE or "fixture_" in x.get("resource-id","") for x in own):raise AssertionError("Only unobscured actual signed AppBot Guide evidence accepted")
 return own
def onboarding_active_proof(raw,profile=LEGACY):
 # This file is produced during the same isolated run by normal_onboarding.py,
 # only after actual ACTIVE text + real OS consent. Require the genuine live slot too.
 try:own=own_nodes(raw)
 except AssertionError as e:raise RuntimeError(str(e)) from e
 if not (active(own,profile) and returned_guide(own,profile)):raise RuntimeError("Same-run initial active Guide evidence missing")
 return True
def has_required_grants(package_dump):
 # The only relevant grants are the two previously exercised ordinary OS prompts.
 # Reject missing, false, or ambiguous/duplicate permission states.
 for name in ("POST_NOTIFICATIONS","RECORD_AUDIO"):
  states=re.findall(r"(?m)^\s*android\.permission\."+name+r": granted=(true|false)(?:[,\s]|$)",package_dump)
  if states!=["true"]:return False
 return True
def capture_ready(nodes,initial_active,grants,profile=LEGACY):
 return bool(initial_active and grants and nodes and all(x.get("package")==PACKAGE for x in nodes)
             and not any("fixture_" in x.get("resource-id","") for x in nodes)
             and returned_guide(nodes,profile))
def wait_capture_ready(s,out,seconds=180,profile=LEGACY):
 # The strict ACTIVE label was already observed by actual onboarding. A current
 # lag event must not force a second occurrence of that transient label.
 proof=out.parent/"onboarding"/"04-actual-active.xml"
 initial_active=onboarding_active_proof(proof.read_bytes(),profile)
 deadline=time.monotonic()+seconds;consecutive=0
 while time.monotonic()<deadline:
  try:
   nodes,raw=dump(s)
   nodes=own_nodes(raw)
   grants=has_required_grants(adb(s,"shell","dumpsys","package",PACKAGE))
   if not grants:raise RuntimeError("Actual OS microphone or notification grant missing/revoked")
   if capture_ready(nodes,initial_active,grants,profile) and (profile==LEGACY or renderer_route(nodes,profile)):
    consecutive+=1
    if consecutive>=2:
     save(out,"00-ready-before-route",raw,s)
     print("Actual Guide still capture-backed after onboarding; observed status: "+(queue_state(nodes,profile) if profile in MODERN_PROFILES else phrases(tagged(nodes,"dictation_status_event"))),flush=True)
     return nodes,raw
   else:consecutive=0
  except (subprocess.SubprocessError,ET.ParseError,AssertionError):
   consecutive=0
  time.sleep(.5)
 raise RuntimeError("Timed out waiting for current capture-backed Guide after strict same-run activation")
def ensure_quiet_renderer(s,out,name,previous,seconds=90,profile=RENDERER):
 deadline=time.monotonic()+seconds; consecutive=0
 while time.monotonic()<deadline:
  try:
   nodes,raw=dump(s)
   if not has_required_grants(adb(s,"shell","dumpsys","package",PACKAGE)):raise RuntimeError("OS grant revoked")
   if queue_state(nodes,profile)==LOST:raise RuntimeError("Current input loss")
   if quiet_ready(nodes,profile) and rowtext(nodes)==previous:
    consecutive+=1
    if consecutive>=2:save(out,name,raw,s);return nodes,raw
   else:consecutive=0
  except (subprocess.SubprocessError,ET.ParseError,AssertionError):consecutive=0
  time.sleep(.5)
 raise RuntimeError("Current renderer quiet state/backlog not independently established")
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
def main(telemetry=None):
 p=argparse.ArgumentParser();p.add_argument("--serial",required=True);p.add_argument("--discovery",type=pathlib.Path,required=True);p.add_argument("--output",type=pathlib.Path,required=True);p.add_argument("--apk-sha256",required=True);a=p.parse_args();s=a.serial;check_emulator(s)
 assert re.fullmatch(r"[0-9a-f]{64}",a.apk_sha256)
 # Verify installed APK bytes via ADB read-only, not merely claim supplied hash.
 path=adb(s,"shell","pm","path",PACKAGE).strip()
 assert path.startswith("package:") and "\n" not in path, "Require single signed release APK"
 installed=adb(s,"exec-out","cat",path[len("package:"):],binary=True,timeout=120)
 assert hashlib.sha256(installed).hexdigest()==a.apk_sha256,"Installed release digest mismatch"
 del installed
 a.output.mkdir(parents=True,exist_ok=False)
 # Signed install and ordinary consents precede this read-only readiness check.
 profile=from_evidence(a.output.parent,a.apk_sha256)
 nodes,raw=wait_capture_ready(s,a.output,180,profile)
 if profile in MODERN_PROFILES:
  route=renderer_route(nodes,profile);assert route
  save(a.output,"00-real-route",raw,s)
 else:route,nodes,raw=inspect_route(s,a.output)
 if not has_required_grants(adb(s,"shell","dumpsys","package",PACKAGE)):raise RuntimeError("Actual OS grant revoked after route verification")
 save(a.output,"00-ready",raw,s)
 before=rowtext(nodes)
 assert not before,"Fresh disposable emulator archive required"
 results={"scope":"actual signed AppBot Guide + external virtual microphone + production worker","apk_sha256":a.apk_sha256,"actual_capture_route":route,"before_rows":before,"cases":[],"live_progress_seen":False,"live_preview_seen":False}
 def persist():
  temporary=a.output/"result.json.tmp"
  temporary.write_text(json.dumps(results,ensure_ascii=False,indent=2))
  temporary.replace(a.output/"result.json")
 results["profile"]=profile
 stream_requested=os.environ.get("WK_GUIDE_STREAM_MODEL","0")
 if stream_requested not in ("0","1"):raise RuntimeError("Invalid model opt-in")
 require_lanes=stream_requested=="1"
 if require_lanes:
  proof=json.loads((a.output.parent/"stream-model-readiness.json").read_text())
  if profile!=R1546 or proof.get("result")!="READY_FILES_ONLY" or proof.get("requested") is not True:
   raise RuntimeError("Optional streaming model readiness not proven")
 results["optional_streaming_model"]={"requested":require_lanes,"files_ready":require_lanes,
   "native_lane_words":"NOT_OBSERVABLE" if require_lanes else "NOT_RUN"}
 results.update(complete=False,strict_pass=False);persist()
 cases=(("silence",(),"",False),
        ("korean1",("회의","서비스","배포"),"오늘 회의에서 서비스 상태와 배포 권한을 확인합니다.",True),
        ("korean2",("버스","중앙역","도착","승차권"),"지금 버스가 중앙역에 도착합니다. 승차권을 준비해 주세요.",True),
        ("english",("train","station","ticket"),"The morning train arrives at the central station. Please keep your ticket ready.",False))
 vad_failures=[];prior_ordinal=None
 for case,wanted,expected,required in cases:
  if telemetry is not None:telemetry.mark("quiet")
  if profile in MODERN_PROFILES:ensure_quiet_renderer(s,a.output,case+"-quiet-before",before,profile=profile)
  observation=[]
  cmd=["python3",str(pathlib.Path(__file__).with_name("inject_public_mic.py")),"--serial",s,"--discovery",str(a.discovery),"--case",case]
  info={"case":case,"required":required,"expected":expected,"before_rows":before.copy(),
        "pcm_events":[],"live_progress_seen":False,"live_preview_seen":False,
        "live_progress_during_subprocess":False,"live_preview_during_subprocess":False,
        "first_live_progress_ns":None,"first_nonidle_progress_ns":None,"first_live_preview_ns":None,
        "final_row_observed_ns":None,"status_samples":[],"preview_texts":[],"progress_samples":0,"preview_samples":0,
        "observed":"","score":None,"passed":False}
  results["cases"].append(info);persist()
  def sample(nodes,raw,during_subprocess=False):
   now=time.monotonic_ns()
   if profile in MODERN_PROFILES:
    if not has_required_grants(adb(s,"shell","dumpsys","package",PACKAGE)):raise RuntimeError("OS grant revoked during speech")
    observation.append(quality_sample(nodes,now,profile))
    if profile in VAD_PROFILES:
     u=observation[-1]["utterance"]
     stem=case+"-vad-"+str(u["ordinal"])
     if u["kind"]=="progress" and u["codes"] and not (a.output/(stem+"-first.xml")).exists():
      save(a.output,stem+"-first",raw,s)
     if u["kind"]=="preview" and u["text"]:
      distinct=list(dict.fromkeys(x["utterance"]["text"] for x in observation if x.get("utterance",{}).get("kind")=="preview" and x["utterance"]["ordinal"]==u["ordinal"] and x["utterance"]["text"]))
      if len(distinct) in (1,2) and not (a.output/(stem+"-preview-"+str(len(distinct))+".xml")).exists():
       save(a.output,stem+"-preview-"+str(len(distinct)),raw,s)
    if not renderer_ready(nodes,profile) or not renderer_route(nodes,profile):raise RuntimeError("Current capture loss/inactive/route unverified during speech")
   status=queue_state(nodes,profile) if profile in MODERN_PROFILES else phrases(tagged(nodes,"dictation_status_event"))
   if not info["status_samples"] or info["status_samples"][-1]["status"]!=status:
    info["status_samples"].append({"monotonic_ns":now,"status":status})
   progress=tagged(nodes,"local_dictation_live_progress");preview=tagged(nodes,"local_dictation_live_preview")
   if progress:
    info["live_progress_seen"]=True;info["progress_samples"]+=1
    if during_subprocess:info["live_progress_during_subprocess"]=True
    if info["first_live_progress_ns"] is None:info["first_live_progress_ns"]=now
    progress_text=" ".join(phrases(list(x.iter("node"))) for x in progress)
    if progress_text and "(대기 중)" not in progress_text and info["first_nonidle_progress_ns"] is None:info["first_nonidle_progress_ns"]=now
   if preview:
    info["live_preview_seen"]=True;info["preview_samples"]+=1
    if during_subprocess:info["live_preview_during_subprocess"]=True
    if info["first_live_preview_ns"] is None:
     info["first_live_preview_ns"]=now;save(a.output,case+"-preview-first",raw,s)
    texts=[phrases(list(x.iter("node"))) for x in preview]
    info["preview_texts"].extend(x for x in texts if x not in info["preview_texts"])
   if case!="silence" and info["final_row_observed_ns"] is None and len(rowtext(nodes))>len(before):
    info["final_row_observed_ns"]=now;save(a.output,case+"-first-final-row",raw,s)
   if (progress or preview) and not (a.output/(case+"-live.xml")).exists():save(a.output,case+"-live",raw,s)
  events_path=a.output/(case+"-pcm-events.jsonl")
  errors_path=a.output/(case+"-rpc-errors.txt")
  failure=None;proc=None
  try:
   with events_path.open("w") as events,errors_path.open("w") as errors:
    if telemetry is not None:telemetry.mark(case)
    info["subprocess_start_ns"]=time.monotonic_ns()
    proc=subprocess.Popen(cmd,stdout=events,stderr=errors,text=True)
    with (a.output.parent/"state.txt").open("a") as state:state.write("Virtual mic subprocess started: "+case+"\n")
    while proc.poll() is None:
     n,raw=dump(s);sample(n,raw,during_subprocess=True)
     time.sleep(.4)
    rc=proc.wait(timeout=10);info["subprocess_end_ns"]=time.monotonic_ns()
    if telemetry is not None:telemetry.mark("recovery")
    assert rc==0,"Microphone injection failed"
    with (a.output.parent/"state.txt").open("a") as state:state.write("Virtual mic stream completed: "+case+"\n")
   # Stream proof must be captured even if recognition or UI assertions fail.
   info["pcm_events"]=[json.loads(line) for line in events_path.read_text().splitlines() if line.strip()]
   assert [x["event"] for x in info["pcm_events"]]==["synthesis_start","synthesis_end","stream_start","stream_end"],"Incomplete authenticated PCM event proof"
   assert all(x["case"]==case for x in info["pcm_events"])
   e={x["event"]:x for x in info["pcm_events"]}
   assert re.fullmatch(r"[0-9a-f]{64}",e["synthesis_end"]["pcm_sha256"])
   assert e["synthesis_end"]["samples"]>0 and e["synthesis_end"]["sample_rate"]==16000
   info["synthesis_ms"]=(e["synthesis_end"]["monotonic_ns"]-e["synthesis_start"]["monotonic_ns"])/1e6
   info["stream_ms"]=(e["stream_end"]["monotonic_ns"]-e["stream_start"]["monotonic_ns"])/1e6
   if case=="silence":
    time.sleep(6);n,raw=dump(s);sample(n,raw)
   else:
    # Preserve strict row gate; also sample the UI during the post-stream wait.
    deadline=time.monotonic()+(120 if profile in MODERN_PROFILES or required else 30)
    while True:
     n,raw=dump(s);sample(n,raw)
     if len(rowtext(n))>len(before):break
     if time.monotonic()>=deadline:break
     time.sleep(.5)
    if profile in VAD_PROFILES and info["final_row_observed_ns"] is not None:
     # Observe actual retirement after archive; no inferred identity from the final text.
     for _ in range(3):
      if observation[-1]["utterance"]["ordinal"] is None:break
      time.sleep(.5);n,raw=dump(s);sample(n,raw)
   save(a.output,case+"-end",raw,s)
   new=added_archive_rows(before,rowtext(n)) if profile in VAD_PROFILES else [x for x in rowtext(n) if x not in before]
   info["new_rows"]=new;info["rows"]=rowtext(n)
   obs=" ".join(re.sub(r"^(?:익명|화자[^:]*|잡음)\s*:\s*","",x).replace("ⓘ","") for x in new)
   info["observed"]=obs;info["score"]=cer(expected,obs) if expected else None
   info["queue_lag_seen"]=any(("순차 처리 중" if profile in MODERN_PROFILES else "밀리고 있어요") in x["status"] for x in info["status_samples"])
   for name in ("first_live_progress_ns","first_nonidle_progress_ns","first_live_preview_ns","final_row_observed_ns"):
    if info[name] is not None:info[name.removesuffix("_ns")+"_from_stream_start_ms"]=(info[name]-e["stream_start"]["monotonic_ns"])/1e6
   if info["final_row_observed_ns"] is not None:
    info["final_row_after_stream_end_ms"]=(info["final_row_observed_ns"]-e["stream_end"]["monotonic_ns"])/1e6
   if profile in MODERN_PROFILES:
    info["quality_samples"]=observation
    info["advisory_quality"]=quality_verdict(observation,e["stream_start"]["monotonic_ns"],e["stream_end"]["monotonic_ns"],info["final_row_observed_ns"],wanted)
   if profile in VAD_PROFILES:
    v=utterance_verdict(observation,e["stream_start"]["monotonic_ns"],e["stream_end"]["monotonic_ns"],
      info["final_row_observed_ns"],wanted,expected_word,prior_ordinal,case=="korean2",case=="silence",new,require_lanes=require_lanes)
    info["vad_quality"]=v
    if any(s.get("utterance",{}).get("lanes") for s in observation):results["optional_streaming_model"]["native_lane_words"]="OBSERVED"
    if (case=="silence" or required) and not v["pass"]:vad_failures.append(case+":"+",".join(k for k,passed in v["criteria"].items() if not passed))
    if v["ordinals"]:prior_ordinal=max(v["ordinals"])
   persist()
   if case=="silence":assert rowtext(n)==before,"Silence admitted a sentence"
   elif required:
    assert len(rowtext(n))>len(before),"No new actual Korean sentence"
    assert new,"New real sentence not visible"
    assert any(w in " ".join(new).lower() for w in wanted),"Recognition did not match public Korean test speech"
    assert info["live_progress_during_subprocess"] or info["live_preview_during_subprocess"],"No live state observed during controlled Korean speech"
   before=rowtext(n);info["passed"]=True
  except (AssertionError,RuntimeError,subprocess.SubprocessError,ET.ParseError) as error:
   if telemetry is not None:telemetry.mark("loss")
   info["failure"]=str(error);failure=error
   if events_path.exists():
    try:info["pcm_events"]=[json.loads(line) for line in events_path.read_text().splitlines() if line.strip()]
    except json.JSONDecodeError:info["pcm_event_parse_failed"]=True
  finally:
   if proc is not None and proc.poll() is None:proc.kill();proc.wait()
   if profile in MODERN_PROFILES:info["quality_samples"]=observation
   results["live_progress_seen"]|=info["live_progress_seen"]
   results["live_preview_seen"]|=info["live_preview_seen"]
   persist()
  if failure is not None:raise failure
 # Normal history navigation, not a fixture.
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
 if profile in VAD_PROFILES:
  # Ordinary Stop on the disposable signed app, after real archive navigation.
  tap(s,tagged(n,"dictation_records_back")[0]);n,raw=wait(s,lambda n:renderer_ready(n,profile),30)
  tap(s,tagged(card_nodes(n),"dictation_stop_capture")[0])
  def stopped(nodes):
   c=card_nodes(nodes);status=single_label(c,"dictation_guide_current_state") or ""
   return bool(c and status.startswith("마이크 비활성") and not tagged(c,"dictation_stop_capture") and
     not any(x.get("resource-id","").rsplit("/",1)[-1].startswith("dictation_live_utterance_") for x in c) and
     not tagged(c,"local_dictation_live_progress") and not tagged(c,"local_dictation_live_preview") and
     (profile!=R1546 or not any(x.get("resource-id","").rsplit("/",1)[-1].startswith("dictation_live_lane_") for x in c)))
  n,raw=wait(s,stopped,30);save(a.output,"vad-stop",raw,s)
  results["vad_stop_observed"]=True;results["vad_failures"]=vad_failures
 # UI visible state only; actual decoding success not per-word accuracy or physical speaker separation.
 results["complete"]=True;results["strict_pass"]=not vad_failures;persist()
 if vad_failures:raise AssertionError("Actual VAD/word progression criteria not observed: "+"; ".join(vad_failures))
def self_test():
 """No arguments: the guide state tests, the error-rate scorer and the refusal of a physical device."""
 import sys,unittest
 sys.modules.setdefault("guide_e2e",sys.modules[__name__])
 result=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_guide_state"))
 assert cer("abc","abc")["cer"]==0 and cer("abc","abd")=={"edits":1,"reference_chars":3,"cer":1/3}
 try:check_emulator("R3CN70PHYSICAL")
 except AssertionError:print("ok   physical device serial refused")
 else:print("FAIL physical device serial accepted");return 1
 return 0 if result.testsRun and result.wasSuccessful() and not result.skipped else 1
if __name__=="__main__":
 import sys
 if len(sys.argv)==1:sys.exit(self_test())
 main()
