"""Same-workflow-only aggregation of independently disposable numeric arm artifacts."""
import argparse,copy,json,os,pathlib,sys,tempfile
from result_schema import (KINDS,PINS,PROTOCOL,EMULATOR_VERSION,EMULATOR_BUILD,RPC_CODES,
                           aggregate_pass,case_pass)

def read_rows(root):
    rows=[]
    for kind in KINDS:
        p=root/("stereo-44100-numeric-"+kind)/"result.json"
        try:
            if p.is_symlink() or not p.is_file() or p.stat().st_size>16000:raise ValueError
            row=json.loads(p.read_text())
            rows.append(row if type(row) is dict else {})
        except (OSError,ValueError):rows.append({})
    return rows
def summary(rows,run,attempt,source,source_ok,arms_ok):
    passed=aggregate_pass(rows,run,attempt,source,source_ok,arms_ok)
    cases=[]
    for kind,row in zip(KINDS,rows):
        code=row.get("rpc_status") if type(row) is dict else None
        cases.append({"fixture":kind,"case_valid":bool(type(row) is dict and row.get("fixture")==kind and case_pass(row)),
                      "rpc_status":code if type(code) is str and code in RPC_CODES else None})
    return {"research_only":True,"physical_stereo_proven":False,"digital_discrimination_pass":passed,
            "source_build_pass":source_ok,"arm_jobs_pass":arms_ok,"cases":cases}
def main():
    p=argparse.ArgumentParser();p.add_argument("--input",required=True,type=pathlib.Path)
    p.add_argument("--output",required=True,type=pathlib.Path);a=p.parse_args()
    run,attempt,source=(os.environ[k] for k in ("GITHUB_RUN_ID","GITHUB_RUN_ATTEMPT","GITHUB_SHA"))
    result=summary(read_rows(a.input),run,attempt,source,os.environ.get("SOURCE_BUILD_RESULT")=="success",
                   os.environ.get("ARM_JOBS_RESULT")=="success")
    a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(result,indent=2))
    if not result["digital_discrimination_pass"]:raise SystemExit("Digital matrix incomplete; numeric arm evidence preserved")
    print("Both independent disposable digital cases passed; no physical stereo proof")
def self_test():
    ident={"run_id":"123","run_attempt":"1","source_sha":"a"*40,"protocol":PROTOCOL,"pins":PINS,
           "emulator_version":EMULATOR_VERSION,"emulator_build":EMULATOR_BUILD,"api":34,"abi":"x86_64",
           "proto_sha256":"b"*64,"guest_sha256":"c"*64}
    def row(kind):
        r={"production":False,"physical_stereo":False,"raw_pcm_retained":False,"completed":True,"released":True,
           "requested_rate":44100,"requested_channels":2,"record_rate":44100,"client_rate":44100,"device_rate":44100,
           "record_channels":2,"client_channels":2,"device_channels":2,"device_pcm16":True,"mic_count":1,
           "mapping":"NON_INDEPENDENT","virtual_direct_contract":False,"reason":"observed","digital_evidence":kind.upper(),
           "positive_reads":489,"zero_reads":627,"invalid_reads":0,"actual_input_pairs":353060,"output_pairs":128095,
           "fixture_distinct_received":kind=="distinct","fixture_duplicate_received":kind=="duplicate",
           f"fixture_phase0_{kind}_windows":28,f"fixture_phase1_{kind}_windows":28,
           f"fixture_{kind}_first_start_ms":1500,f"fixture_{kind}_first_ms":1980,
           f"fixture_{kind}_second_start_ms":4000,f"fixture_{kind}_second_ms":4480}
        return {"research_only":True,"physical_stereo_proven":False,"fixture":kind,"identity":copy.deepcopy(ident),
                "rpc_status":"OK","rpc_attempts":1,"cleanup_complete":True,"stage":"observed","report":r,"apk_sha256":"e"*64,
                "injection_start_ms":1000,"injection_end_ms":6000}
    good=[row(k) for k in KINDS]
    def test(rows,src=True,arms=True):return summary(rows,"123","1","a"*40,src,arms)["digital_discrimination_pass"]
    assert test(good)
    assert not test([good[0],{}]) and not test(good,False) and not test(good,arms=False)
    for field,value in (("source_sha","d"*40),("run_id","456"),("run_attempt","2"),("proto_sha256","d"*64),
                        ("guest_sha256","d"*64),("emulator_build","0"),("pins",{})):
        bad=copy.deepcopy(good);bad[1]["identity"][field]=value;assert not test(bad)
    for field,value in (("rpc_status","FAILED_PRECONDITION"),("rpc_attempts",2),("cleanup_complete",False),
                        ("physical_stereo_proven",True),("stage","injection_failed")):
        bad=copy.deepcopy(good);bad[1][field]=value;assert not test(bad)
    for field,value in (("digital_evidence","DISTINCT"),("fixture_phase0_duplicate_windows",24),
                        ("fixture_duplicate_first_start_ms",999),("device_rate",48000),("invalid_reads",1)):
        bad=copy.deepcopy(good);bad[1]["report"][field]=value;assert not test(bad)
    assert not test([good[0],good[0]])
    with tempfile.TemporaryDirectory() as tmp:
        root=pathlib.Path(tmp)
        first=root/"stereo-44100-numeric-distinct";first.mkdir()
        (first/"result.json").write_text(json.dumps(good[0]))
        assert not test(read_rows(root))
        second=root/"stereo-44100-numeric-duplicate";second.mkdir()
        (second/"result.json").write_text(json.dumps(good[1]))
        assert test(read_rows(root))
        (second/"result.json").write_text("not-json")
        assert not test(read_rows(root))
    print("PASS complementary same-run/attempt/source/pins/guest/route/receipt, missing/failed/duplicate rejected; no device")
if __name__=="__main__":
    if len(sys.argv)==1:self_test()
    else:main()
