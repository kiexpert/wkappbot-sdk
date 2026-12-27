"""One disposable emulator only; ordinary visible permission; numeric result only."""
import argparse,json,math,os,pathlib,re,struct,subprocess,sys,time,xml.etree.ElementTree as ET

PACKAGE="kr.kivilab.appbot.stereo441qa"
ACTIVITY=PACKAGE+"/kr.kivilab.appbot.ui.Stereo441QaActivity"
PERMISSION_PACKAGES={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
RATE=44100
def command(*args,timeout=20):
    return subprocess.check_output(args,text=True,timeout=timeout)
def checked_serial():
    rows=[x.split() for x in command("adb","devices").splitlines()[1:] if x.strip()]
    if len(rows)!=1 or len(rows[0])!=2 or rows[0][1]!="device" or not re.fullmatch(r"emulator-\d+",rows[0][0]):
        raise RuntimeError("exactly one emulator required")
    s=rows[0][0]
    if command("adb","-s",s,"shell","getprop","ro.kernel.qemu").strip()!="1":raise RuntimeError("QEMU required")
    return s
def adb(s,*args,timeout=20):return command("adb","-s",s,*args,timeout=timeout)
def uptime_ms(s):
    # Linux /proc/uptime and Android elapsedRealtime share CLOCK_BOOTTIME.
    raw=adb(s,"shell","cat","/proc/uptime").split()[0]
    if not re.fullmatch(r"\d+\.\d+",raw):raise RuntimeError("device monotonic time missing")
    return round(float(raw)*1000)
def nodes(s):
    p="/sdcard/stereo441qa-ui.xml"
    try:
        adb(s,"shell","rm","-f",p)
        result=adb(s,"shell","uiautomator","dump",p)
        if "UI hierchary dumped to" not in result and "UI hierarchy dumped to" not in result:raise RuntimeError("UI dump failed")
        return list(ET.fromstring(adb(s,"exec-out","cat",p)).iter("node"))
    finally:adb(s,"shell","rm","-f",p)
def visible(s,text,packages):
    return [n for n in nodes(s) if n.get("text")==text and n.get("package") in packages]
def wait(s,text,packages,limit=25):
    end=time.monotonic()+limit
    while time.monotonic()<end:
        m=visible(s,text,packages)
        if len(m)==1:return m[0]
        time.sleep(.3)
    raise RuntimeError("expected exact visible state: "+text)
def tap(s,n):
    if n.get("enabled")!="true":raise RuntimeError("disabled button")
    p=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",n.get("bounds",""))
    if not p:raise RuntimeError("invalid UI bounds")
    a,b,c,d=map(int,p.groups());assert c>a and d>b
    adb(s,"shell","input","tap",str((a+c)//2),str((b+d)//2))
def prepare(s):
    adb(s,"shell","am","start","-W","-n",ACTIVITY)
    tap(s,wait(s,"Start stereo QA",{PACKAGE}))
    # Fresh APK without -g. First start requests the ordinary Android UI.
    end=time.monotonic()+20
    while time.monotonic()<end:
        n=nodes(s)
        m=[x for x in n if x.get("package") in PERMISSION_PACKAGES and
            x.get("resource-id","").endswith(":id/permission_allow_foreground_only_button") and x.get("text")=="While using the app"]
        if len(m)==1:
            tap(s,m[0]);wait(s,"QA PERMISSION GRANTED",{PACKAGE})
            tap(s,wait(s,"Start stereo QA",{PACKAGE}));break
        if any(x.get("package")==PACKAGE and x.get("text") in ("QA STARTING","QA CAPTURING","QA COMPLETE") for x in n):break
        time.sleep(.3)
    else:raise RuntimeError("ordinary consent or start not observed")
def audio_packets(case,fmt,packet,paced=True):
    # Actual finite digital test signal, no speech/music or files. Distinct
    # frequencies on separate channels; duplicate exact same channel.
    # Phase B reverses the tone assignment; receipt must observe both phases.
    start=time.monotonic();epoch=time.time_ns()//1000
    for frame in range(250):
        a=frame*882
        delay=start+a/RATE-time.monotonic()
        if paced and delay>0:time.sleep(delay)
        raw=bytearray()
        for i in range(a,a+882):
            lf,rf=(1000,2600) if frame<125 else (2600,1000)
            l=round(8500*math.sin(2*math.pi*lf*i/RATE))
            r=l if case=="duplicate" else round(8500*math.sin(2*math.pi*rf*i/RATE))
            raw.extend(struct.pack("<hh",l,r))
        yield packet(format=fmt,timestamp=epoch+a*1000000//RATE,audio=bytes(raw))
def main():
    p=argparse.ArgumentParser();p.add_argument("--apk",required=True,type=pathlib.Path);p.add_argument("--output",required=True,type=pathlib.Path);p.add_argument("--guide-tools",required=True,type=pathlib.Path);p.add_argument("--discovery",required=True,type=pathlib.Path);a=p.parse_args()
    s=checked_serial();a.output.mkdir(parents=True,exist_ok=True)
    existing=subprocess.run(["adb","-s",s,"shell","pm","path",PACKAGE],text=True,capture_output=True,timeout=20)
    if existing.returncode not in (0,1) or existing.stderr.strip() or existing.stdout.strip():raise RuntimeError("fresh QA APK required")
    sys.path.insert(0,str(a.guide_tools))
    from inject_public_mic import get_client
    from emulator_controller_pb2 import AudioFormat,AudioPacket
    channel,stub,metadata=get_client(a.discovery,s) # exact authenticated loopback, anonymous denied
    installed=False;reports=[]
    try:
        adb(s,"install",str(a.apk.resolve()),timeout=60);installed=True
        for case in ("distinct","duplicate"):
            prepare(s)
            # A rejected route is a real diagnostic, not a timeout or success.
            end=time.monotonic()+25;capturing=False
            while time.monotonic()<end:
                n=nodes(s)
                if any(x.get("package")==PACKAGE and x.get("text")=="QA COMPLETE" for x in n):break
                if any(x.get("package")==PACKAGE and x.get("text")=="QA CAPTURING" for x in n):
                    capturing=True;break
                time.sleep(.2)
            else:raise RuntimeError("QA capture or completion not observed")
            marker_start=marker_end=0
            if capturing:
                fmt=AudioFormat(samplingRate=RATE,channels=AudioFormat.Stereo,
                    format=AudioFormat.AUD_FMT_S16,mode=AudioFormat.MODE_UNSPECIFIED)
                marker_start=uptime_ms(s)
                try:stub.injectAudio(audio_packets(case,fmt,AudioPacket),metadata=metadata,timeout=15)
                except Exception:raise RuntimeError("Authenticated virtual stereo injection failed") from None
                marker_end=uptime_ms(s)
                wait(s,"QA COMPLETE",{PACKAGE},25)
            report=json.loads(adb(s,"exec-out","run-as",PACKAGE,"cat","files/report.json"))
            # Explicitly project only known numeric/categorical fields.
            keys={"requested_rate","requested_channels","source","production","physical_stereo",
                "raw_pcm_retained","completed","released","record_rate","client_rate","device_rate",
                "record_channels","client_channels","device_channels","device_pcm16","mic_count","mapping",
                "virtual_direct_contract","reason","positive_reads","zero_reads","invalid_reads",
                "actual_input_pairs","output_pairs","digital_evidence","fixture_windows",
                "fixture_distinct_received","fixture_duplicate_received","fixture_distinct_first_ms",
                "fixture_distinct_second_ms","fixture_duplicate_first_ms","fixture_duplicate_second_ms",
                "fixture_distinct_first_start_ms","fixture_distinct_second_start_ms",
                "fixture_duplicate_first_start_ms","fixture_duplicate_second_start_ms",
                "fixture_phase0_distinct_windows",
                "fixture_phase1_distinct_windows","fixture_phase0_duplicate_windows","fixture_phase1_duplicate_windows"}
            if not set(report)<=keys:raise RuntimeError("unexpected report fields")
            assert report["physical_stereo"] is False and report["raw_pcm_retained"] is False and report["released"] is True
            reports.append({"fixture":case,"report":report,"injection_start_ms":marker_start,"injection_end_ms":marker_end})
            (a.output/"result.json").write_text(json.dumps({"research_only":True,"cases":reports},indent=2))
            assert capturing and report["completed"] is True and report["actual_input_pairs"]>0 and report["invalid_reads"]==0
            assert report["output_pairs"]==(report["actual_input_pairs"]*160+440)//441
            adb(s,"shell","am","force-stop",PACKAGE)
        discrimination = discrimination_pass(reports)
        (a.output/"result.json").write_text(json.dumps({"research_only":True,"cases":reports,
            "numeric_observation_complete":True,"digital_discrimination_pass":discrimination,
            "physical_stereo_proven":False},indent=2))
        if not discrimination:raise RuntimeError("Digital independent/duplicate test not satisfied; numeric evidence preserved")
        print("Actual 44.1k disposable digital discrimination complete; physical stereo is not proven")
    finally:
        channel.close()
        if installed:
            adb(s,"shell","am","force-stop",PACKAGE)
            adb(s,"uninstall",PACKAGE,timeout=30)
def overlap_receipt(case):
    report=case["report"];kind=case["fixture"]
    start,end=case["injection_start_ms"],case["injection_end_ms"]
    first,second=(report[f"fixture_{kind}_{phase}_ms"] for phase in ("first","second"))
    a,b=(report[f"fixture_{kind}_{phase}_start_ms"] for phase in ("first","second"))
    # Observation timestamps are read-entry CLOCK_BOOTTIME, not physical ADC capture times.
    # 25 windows separately require 500ms of samples; wall receipt spans >=400ms tolerate batching.
    return start>0 and end>=start and start<=a<=first<b<=second<=end+1000 and first-a>=400 and second-b>=400
def discrimination_pass(reports):
    d,q=(v["report"] for v in reports)
    return (all(overlap_receipt(row) for row in reports) and d["digital_evidence"]=="DISTINCT" and q["digital_evidence"]=="DUPLICATE" and
            d["fixture_distinct_received"] is True and d["fixture_duplicate_received"] is False and
            q["fixture_duplicate_received"] is True and q["fixture_distinct_received"] is False and
            d["fixture_phase0_distinct_windows"]>=25 and d["fixture_phase1_distinct_windows"]>=25 and
            q["fixture_phase0_duplicate_windows"]>=25 and q["fixture_phase1_duplicate_windows"]>=25)
def self_test():
    def packet(**kwargs):return kwargs
    d=next(audio_packets("distinct",None,packet,False))["audio"]
    q=next(audio_packets("duplicate",None,packet,False))["audio"]
    assert len(d)==len(q)==3528
    assert any(l!=r for l,r in struct.iter_unpack("<hh",d))
    assert all(l==r for l,r in struct.iter_unpack("<hh",q))
    base={"digital_evidence":"DISTINCT","fixture_distinct_received":True,"fixture_duplicate_received":False,
          "fixture_phase0_distinct_windows":25,"fixture_phase1_distinct_windows":25,
          "fixture_distinct_first_ms":1500,"fixture_distinct_second_ms":4000,
          "fixture_distinct_first_start_ms":1000,"fixture_distinct_second_start_ms":3500}
    dup={"digital_evidence":"DUPLICATE","fixture_distinct_received":False,"fixture_duplicate_received":True,
         "fixture_phase0_duplicate_windows":25,"fixture_phase1_duplicate_windows":25,
         "fixture_duplicate_first_ms":1500,"fixture_duplicate_second_ms":4000,
         "fixture_duplicate_first_start_ms":1000,"fixture_duplicate_second_start_ms":3500}
    def row(kind,report):return {"fixture":kind,"report":report,"injection_start_ms":1000,"injection_end_ms":6000}
    good=[row("distinct",base),row("duplicate",dup)]
    assert discrimination_pass(good)
    assert not discrimination_pass([row("distinct",dict(base,fixture_distinct_received=False)),good[1]])
    assert not discrimination_pass([good[0],row("duplicate",dict(dup,fixture_phase1_duplicate_windows=24))])
    assert not discrimination_pass([row("distinct",dict(base,fixture_distinct_first_ms=999)),good[1]])
    assert not discrimination_pass([good[0],row("duplicate",dict(dup,fixture_duplicate_second_ms=7001))])
    assert not discrimination_pass([row("distinct",dict(base,fixture_distinct_first_start_ms=999)),good[1]])
    assert not discrimination_pass([good[0],row("duplicate",dict(dup,fixture_duplicate_second_start_ms=3650))])
    def refuse(*args,**kwargs):return "List of devices attached\nphysical\tdevice\n"
    global command
    original=command;command=refuse
    try:
        try:checked_serial()
        except RuntimeError:pass
        else:raise AssertionError("physical serial not rejected")
    finally:command=original
    print("PASS distinct/duplicate packet semantics, physical serial rejection; no device")
if __name__=="__main__":
    if len(sys.argv)==1:self_test()
    else:main()
