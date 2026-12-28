"""One disposable emulator only; ordinary visible permission; numeric result only."""
import argparse,hashlib,json,math,os,pathlib,re,struct,subprocess,sys,time,xml.etree.ElementTree as ET
from result_schema import PROTOCOL,EMULATOR_VERSION,EMULATOR_BUILD,PINS,RPC_CODES,valid_report,case_pass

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
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def identity(s,sdk):
    run,attempt,source=(os.environ[k] for k in ("GITHUB_RUN_ID","GITHUB_RUN_ATTEMPT","GITHUB_SHA"))
    if not re.fullmatch(r"\d+",run) or not re.fullmatch(r"\d+",attempt) or not re.fullmatch(r"[a-f0-9]{40}",source):
        raise RuntimeError("workflow identity invalid")
    tool=subprocess.run([str(sdk/"emulator"/"emulator"),"-version"],capture_output=True,text=True,timeout=20,check=True)
    match=re.search(r"Android emulator version ([0-9.]+) \(build_id (\d+)\)",tool.stdout+tool.stderr)
    if not match or match.groups()!=(EMULATOR_VERSION,EMULATOR_BUILD):raise RuntimeError("pinned emulator identity mismatch")
    api=adb(s,"shell","getprop","ro.build.version.sdk").strip()
    abi=adb(s,"shell","getprop","ro.product.cpu.abi").strip()
    guest=adb(s,"shell","getprop","ro.build.fingerprint").strip()
    if api!="34" or abi!="x86_64" or not guest:raise RuntimeError("pinned guest identity mismatch")
    return {"run_id":run,"run_attempt":attempt,"source_sha":source,"protocol":PROTOCOL,"pins":PINS,
            "emulator_version":EMULATOR_VERSION,"emulator_build":EMULATOR_BUILD,"api":34,"abi":abi,
            "proto_sha256":sha(sdk/"emulator"/"lib"/"emulator_controller.proto"),
            "guest_sha256":hashlib.sha256(guest.encode()).hexdigest()}
def inject_once(stub,packets,metadata,rpc_error,status_code):
    # Never retry. Only a recognized grpc enum name is written, never details or metadata.
    try:stub.injectAudio(packets,metadata=metadata,timeout=15);return "OK"
    except rpc_error as exc:
        try:
            code=exc.code()
            return code.name if isinstance(code,status_code) and code.name in RPC_CODES and code.name!="OK" else None
        except Exception:return None
    except Exception:return None
def fresh(s):
    existing=subprocess.run(["adb","-s",s,"shell","pm","path",PACKAGE],text=True,capture_output=True,timeout=20)
    if existing.returncode not in (0,1) or existing.stderr.strip() or existing.stdout.strip():raise RuntimeError("fresh QA APK required")
def main():
    p=argparse.ArgumentParser()
    p.add_argument("--apk",required=True,type=pathlib.Path);p.add_argument("--output",required=True,type=pathlib.Path)
    p.add_argument("--guide-tools",required=True,type=pathlib.Path);p.add_argument("--discovery",required=True,type=pathlib.Path)
    p.add_argument("--sdk",required=True,type=pathlib.Path);p.add_argument("--case",required=True,choices=("distinct","duplicate"));a=p.parse_args()
    s=checked_serial();a.output.mkdir(parents=True,exist_ok=True)
    out=a.output/"result.json";case=a.case
    result={"research_only":True,"physical_stereo_proven":False,"fixture":case,"identity":identity(s,a.sdk),
            "apk_sha256":sha(a.apk),"stage":"not_run","rpc_status":None,"rpc_attempts":0,
            "injection_start_ms":0,"injection_end_ms":0,"cleanup_complete":False,"report":None}
    def save():out.write_text(json.dumps(result,indent=2))
    save();fresh(s)
    sys.path.insert(0,str(a.guide_tools))
    import grpc
    from inject_public_mic import get_client
    from emulator_controller_pb2 import AudioFormat,AudioPacket
    channel,stub,metadata=get_client(a.discovery,s)
    installed=False
    try:
        adb(s,"install",str(a.apk.resolve()),timeout=60);installed=True
        prepare(s);result["stage"]="capture_readiness";save()
        end=time.monotonic()+25;capturing=False
        while time.monotonic()<end:
            n=nodes(s)
            if any(x.get("package")==PACKAGE and x.get("text")=="QA COMPLETE" for x in n):break
            if any(x.get("package")==PACKAGE and x.get("text")=="QA CAPTURING" for x in n):
                capturing=True;break
            time.sleep(.2)
        else:raise RuntimeError("QA capture or completion not observed")
        if capturing:
            fmt=AudioFormat(samplingRate=RATE,channels=AudioFormat.Stereo,
                format=AudioFormat.AUD_FMT_S16,mode=AudioFormat.MODE_UNSPECIFIED)
            result["injection_start_ms"]=uptime_ms(s);result["rpc_attempts"]=1;result["stage"]="injecting";save()
            result["rpc_status"]=inject_once(stub,audio_packets(case,fmt,AudioPacket),metadata,grpc.RpcError,grpc.StatusCode)
            result["stage"]="injection_returned" if result["rpc_status"]=="OK" else "injection_failed"
            save();result["injection_end_ms"]=uptime_ms(s);save()
            wait(s,"QA COMPLETE",{PACKAGE},25)
        report=json.loads(adb(s,"exec-out","run-as",PACKAGE,"cat","files/report.json"))
        if not valid_report(report):raise RuntimeError("invalid numeric report")
        result["report"]=report
        if not capturing:result["stage"]="route_rejected"
        elif result["rpc_status"]=="OK":result["stage"]="observed"
        save()
    finally:
        try:channel.close()
        finally:
            if installed:
                adb(s,"shell","am","force-stop",PACKAGE)
                adb(s,"uninstall",PACKAGE,timeout=30)
                fresh(s)
                result["cleanup_complete"]=True;save()
    if not case_pass(result):raise RuntimeError("Disposable digital fixture not satisfied; numeric evidence preserved")
    print("Actual disposable digital fixture completed; physical stereo not proven")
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
    from types import SimpleNamespace
    original_run=subprocess.run
    try:
        subprocess.run=lambda *args,**kwargs:SimpleNamespace(returncode=0,stdout="package:/fixture.apk",stderr="")
        try:fresh("emulator-5554")
        except RuntimeError:pass
        else:raise AssertionError("existing QA package accepted")
        subprocess.run=lambda *args,**kwargs:SimpleNamespace(returncode=1,stdout="",stderr="")
        fresh("emulator-5554")
    finally:subprocess.run=original_run
    from enum import Enum
    class Code(Enum):FAILED_PRECONDITION=9;OK=0
    class Err(Exception):
        def code(self):return Code.FAILED_PRECONDITION
        def details(self):raise AssertionError("must not read details")
    class Stub:
        def __init__(self,fail):self.calls=0;self.fail=fail
        def injectAudio(self,*args,**kwargs):
            self.calls+=1
            if self.fail:raise Err("private text not returned")
    for fail in (True,False):
        stub=Stub(fail)
        assert inject_once(stub,iter(()),(),Err,Code)==("FAILED_PRECONDITION" if fail else "OK")
        assert stub.calls==1
    print("PASS distinct/duplicate packet semantics, one RPC and enum-only failure, physical serial rejection; no device")
if __name__=="__main__":
    if len(sys.argv)==1:self_test()
    else:main()
