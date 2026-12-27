"""Generate SDK-proto Python stubs only after the disposable emulator has booted."""
import argparse,json,pathlib,re,subprocess,sys,tempfile

class Precondition(RuntimeError):
    pass

def prop(serial,name):
    return subprocess.check_output(["adb","-s",serial,"shell","getprop",name],
                                   text=True,timeout=15).strip()

def generate(proto,dest):
    import grpc_tools
    include=pathlib.Path(grpc_tools.__file__).parent/"_proto"
    subprocess.run([sys.executable,"-m","grpc_tools.protoc","-I",str(proto.parent),
                    "-I",str(include),"--python_out="+str(dest),
                    "--grpc_python_out="+str(dest),str(proto)],check=True,timeout=60)
    if not all((dest/name).is_file() and (dest/name).stat().st_size>0 for name in
               ("emulator_controller_pb2.py","emulator_controller_pb2_grpc.py")):
        raise Precondition("sdk_proto_generation_incomplete")

def prepare(serial,sdk,dest,getprop=prop,gen=generate):
    if not re.fullmatch(r"emulator-\d+",serial):
        raise Precondition("not_emulator_serial")
    if getprop(serial,"ro.kernel.qemu")!="1" or getprop(serial,"sys.boot_completed")!="1":
        raise Precondition("disposable_emulator_not_booted")
    proto=sdk/"emulator"/"lib"/"emulator_controller.proto"
    if not proto.is_file() or proto.stat().st_size<=0:
        raise Precondition("sdk_proto_unavailable_after_boot")
    dest.mkdir(parents=True,exist_ok=False)
    gen(proto,dest)

def state(path,reason):
    path.write_text(json.dumps({"research_only":True,"stage":"not_run","reason":reason,
                                "physical_stereo_proven":False},indent=2))

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--serial",required=True)
    p.add_argument("--sdk",type=pathlib.Path,required=True)
    p.add_argument("--dest",type=pathlib.Path,required=True)
    p.add_argument("--state",type=pathlib.Path,required=True)
    a=p.parse_args()
    try:
        prepare(a.serial,a.sdk,a.dest)
    except Precondition as e:
        state(a.state,str(e));print("NOT_RUN: "+str(e),file=sys.stderr);raise SystemExit(1) from None
    except (OSError,subprocess.SubprocessError,ImportError):
        state(a.state,"sdk_proto_preparation_failed");print("NOT_RUN: sdk_proto_preparation_failed",file=sys.stderr)
        raise SystemExit(1) from None
    state(a.state,"virtual_capture_not_started")
    print("PASS SDK-proto stubs prepared after disposable emulator boot")

def workflow_order(text,entry):
    # Source CI and generic script self-test guard the actual orchestration;
    # do not silently move SDK checks back before the managed emulator step.
    start=text.index("- name: Build isolated numeric-only app")
    boot=text.index("- name: Actual virtual stereo input",start)
    end=text.index("- name: Upload only numeric report",boot)
    pre,post=text[start:boot],text[boot:end]
    assert "emulator_controller.proto" not in pre and "prepare-client.py" not in pre
    assert 'sudo "$fw" -I INPUT' in pre and 'sudo "$fw" -C INPUT' in pre
    commands=[x.strip() for x in post.splitlines() if x.strip().startswith("script:")]
    assert commands==["script: bash experiments/stereo-44100-device-qa/run-avd.sh --actual ${{ matrix.fixture }}"]
    assert "fixture: [distinct, duplicate]" in text and "fail-fast: false" in text
    aggregate=text[text.index("  aggregate:",end):]
    assert "needs: [source-build, actual-avd]" in aggregate and "pattern: stereo-44100-numeric-*" in aggregate
    assert "run-id:" not in aggregate and "repository:" not in aggregate
    assert "emulator-build: '16970787'" in post and "force-avd-creation: true" in post and '--case "$case_kind"' in entry
    assert entry.index('[[ $# -eq 2 && "$1" == --actual')<entry.index("adb devices")
    assert entry.index("ro.kernel.qemu")<entry.index('sudo "$fw" -C INPUT')<entry.index("prepare-client.py")<entry.index("find_discovery.py")<entry.index("run.py")

def self_test():
    with tempfile.TemporaryDirectory() as tmp:
        root=pathlib.Path(tmp);sdk=root/"sdk";dest=root/"stubs";checks=[];booted=False
        def mockprop(serial,name):
            checks.append(name)
            return "1" if name=="ro.kernel.qemu" or booted else "0"
        def mockgen(proto,target):
            checks.append("generate")
            assert booted and proto.read_text()=="fixture"
            assert target==dest and target.is_dir()
        def reject(serial,reason):
            try:prepare(serial,sdk,dest,mockprop,mockgen)
            except Precondition as e:assert str(e)==reason
            else:raise AssertionError("unsafe precondition accepted")
            assert not dest.exists() and "generate" not in checks
        reject("physical","not_emulator_serial");assert not checks
        reject("emulator-5554","disposable_emulator_not_booted")
        booted=True
        reject("emulator-5554","sdk_proto_unavailable_after_boot")
        proto=sdk/"emulator"/"lib"/"emulator_controller.proto"
        proto.parent.mkdir(parents=True);proto.write_text("")
        reject("emulator-5554","sdk_proto_unavailable_after_boot")
        proto.write_text("fixture");checks.clear()
        prepare("emulator-5554",sdk,dest,mockprop,mockgen)
        assert checks==["ro.kernel.qemu","sys.boot_completed","generate"]
        out=root/"result.json";state(out,"virtual_capture_not_started")
        assert json.loads(out.read_text())=={"research_only":True,"stage":"not_run",
            "reason":"virtual_capture_not_started","physical_stereo_proven":False}
    workflow=pathlib.Path(__file__).resolve().parents[2]/".github"/"workflows"/"stereo-44100-device-qa.yml"
    text=workflow.read_text()
    entry=pathlib.Path(__file__).with_name("run-avd.sh").read_text()
    workflow_order(text,entry)
    bad=text.replace('          guide=android-appbot/scripts/dictation-real-guide-e2e',
                     '          test -s "$ANDROID_HOME/emulator/lib/emulator_controller.proto"\n          guide=android-appbot/scripts/dictation-real-guide-e2e',1)
    try:workflow_order(bad,entry)
    except AssertionError:pass
    else:raise AssertionError("preboot SDK regression accepted")
    bad=text.replace("script: bash experiments/stereo-44100-device-qa/run-avd.sh --actual ${{ matrix.fixture }}","script: |\n            set -euo pipefail")
    try:workflow_order(bad,entry)
    except AssertionError:pass
    else:raise AssertionError("multiline sh runner regression accepted")
    bad=text.replace("fixture: [distinct, duplicate]","fixture: [distinct]")
    try:workflow_order(bad,entry)
    except AssertionError:pass
    else:raise AssertionError("missing matrix arm accepted")
    print("PASS SDK-proto preparation follows boot/QEMU proof; missing/empty/physical rejected; single Bash runner and fresh matrix order; no device")

if __name__=="__main__":
    if len(sys.argv)==1:self_test()
    else:main()
