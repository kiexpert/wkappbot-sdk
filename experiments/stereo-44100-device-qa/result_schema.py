"""Pure numeric receipt and same-run identity checks for disposable matrix arms."""
import pathlib,re
PROTOCOL="stereo441-two-phase-v1"
EMULATOR_VERSION="37.3.10.0"
EMULATOR_BUILD="16970787"
PINS={"capture":"06256d0aa7399f57d7b0fcdcb74d1288445f2760",
      "diagnostic":"7f50836d66b056db9cbe151eb7c38df43c1e00e5",
      "lane":"ebaac008b3cea5d669d95ac87c04d87d5af2ab1d"}
KINDS=("distinct","duplicate")
RPC_CODES=frozenset(("OK","CANCELLED","UNKNOWN","INVALID_ARGUMENT","DEADLINE_EXCEEDED",
    "NOT_FOUND","ALREADY_EXISTS","PERMISSION_DENIED","RESOURCE_EXHAUSTED","FAILED_PRECONDITION",
    "ABORTED","OUT_OF_RANGE","UNIMPLEMENTED","INTERNAL","UNAVAILABLE","DATA_LOSS","UNAUTHENTICATED"))
BOOL_KEYS=set("production physical_stereo raw_pcm_retained completed released device_pcm16 virtual_direct_contract fixture_distinct_received fixture_duplicate_received".split())
INT_KEYS=set("requested_rate requested_channels record_rate client_rate device_rate record_channels client_channels device_channels mic_count positive_reads zero_reads invalid_reads actual_input_pairs output_pairs fixture_windows fixture_distinct_first_ms fixture_distinct_second_ms fixture_duplicate_first_ms fixture_duplicate_second_ms fixture_distinct_first_start_ms fixture_distinct_second_start_ms fixture_duplicate_first_start_ms fixture_duplicate_second_start_ms fixture_phase0_distinct_windows fixture_phase1_distinct_windows fixture_phase0_duplicate_windows fixture_phase1_duplicate_windows".split())
ENUM_KEYS={"source":{"mic"},"mapping":{"EMPTY","INDEPENDENT_DIRECT","NON_INDEPENDENT","UNAVAILABLE"},
    "reason":{"observed","route_changed","read_invalid","unauthorized","min_buffer","open","start",
              "own_route_or_format_unavailable","platform_error","interrupted","revoked","rejected"},
    "digital_evidence":{"UNKNOWN","DISTINCT","DUPLICATE"}}

def valid_report(r):
    if type(r) is not dict:return False
    if not set(r)<=BOOL_KEYS|INT_KEYS|set(ENUM_KEYS):return False
    for k,v in r.items():
        if k in BOOL_KEYS and type(v) is not bool:return False
        if k in INT_KEYS and (type(v) is not int or not 0<=v<=2**63-1):return False
        if k in ENUM_KEYS and (type(v) is not str or v not in ENUM_KEYS[k]):return False
    return all(r.get(k) is False for k in ("production","physical_stereo","raw_pcm_retained"))

def identity_ok(i,run,attempt,source):
    if type(i) is not dict or set(i)!={"run_id","run_attempt","source_sha","protocol","pins","emulator_version","emulator_build","api","abi","proto_sha256","guest_sha256"}:return False
    return (i["run_id"]==run and i["run_attempt"]==attempt and i["source_sha"]==source and
            i["protocol"]==PROTOCOL and i["pins"]==PINS and
            i["emulator_version"]==EMULATOR_VERSION and i["emulator_build"]==EMULATOR_BUILD and
            i["api"]==34 and i["abi"]=="x86_64" and
            all(type(i[k]) is str and re.fullmatch(r"[0-9a-f]{64}",i[k]) for k in ("proto_sha256","guest_sha256")))

def overlap_receipt(case):
    r=case["report"];kind=case["fixture"]
    start,end=case["injection_start_ms"],case["injection_end_ms"]
    first,second=(r[f"fixture_{kind}_{phase}_ms"] for phase in ("first","second"))
    a,b=(r[f"fixture_{kind}_{phase}_start_ms"] for phase in ("first","second"))
    return (type(start) is int and type(end) is int and start>0 and end>=start and
            start<=a<=first<b<=second<=end+1000 and first-a>=400 and second-b>=400)

def case_pass(case):
    try:
        r=case["report"];kind=case["fixture"]
        if kind not in KINDS or not valid_report(r):return False
        if type(case.get("apk_sha256")) is not str or not re.fullmatch(r"[a-f0-9]{64}",case["apk_sha256"]):return False
        if (case.get("rpc_status")!="OK" or type(case.get("rpc_attempts")) is not int or case.get("rpc_attempts")!=1 or
            case.get("stage")!="observed" or
            case.get("cleanup_complete") is not True or r["completed"] is not True or r["released"] is not True):return False
        if not all(r[k]==44100 for k in ("requested_rate","record_rate","client_rate")):return False
        if not all(r[k]==2 for k in ("requested_channels","record_channels","client_channels","device_channels")):return False
        if r["device_rate"] not in (44100,48000) or r["device_pcm16"] is not True or r["reason"]!="observed":return False
        if r["actual_input_pairs"]<=0 or r["positive_reads"]<=0 or r["invalid_reads"]!=0:return False
        if r["output_pairs"]!=(r["actual_input_pairs"]*160+440)//441:return False
        other="duplicate" if kind=="distinct" else "distinct"
        return (r["digital_evidence"]==kind.upper() and r[f"fixture_{kind}_received"] is True and
                r[f"fixture_{other}_received"] is False and overlap_receipt(case) and
                r[f"fixture_phase0_{kind}_windows"]>=25 and r[f"fixture_phase1_{kind}_windows"]>=25)
    except (KeyError,TypeError,ValueError):return False

def aggregate_pass(rows,run,attempt,source,source_job_ok,arm_jobs_ok):
    if not source_job_ok or not arm_jobs_ok or len(rows)!=2:return False
    if not all(type(r) is dict for r in rows):return False
    if [r.get("fixture") for r in rows]!=list(KINDS):return False
    if not all(r.get("research_only") is True and r.get("physical_stereo_proven") is False and
               identity_ok(r.get("identity"),run,attempt,source) and case_pass(r) for r in rows):return False
    fields=("requested_rate","requested_channels","record_rate","client_rate","device_rate","record_channels",
            "client_channels","device_channels","device_pcm16","mic_count","mapping","virtual_direct_contract")
    try:
        return rows[0]["identity"]==rows[1]["identity"] and all(rows[0]["report"][k]==rows[1]["report"][k] for k in fields)
    except KeyError:return False

if __name__=="__main__":
    assert valid_report({"production":False,"physical_stereo":False,"raw_pcm_retained":False,"digital_evidence":"DISTINCT"})
    assert not valid_report({"production":False,"physical_stereo":False,"raw_pcm_retained":False,"digital_evidence":"private error"})
    assert not valid_report({"production":False,"physical_stereo":False,"raw_pcm_retained":False,"actual_input_pairs":True})
    assert not aggregate_pass([],"1","1","a"*40,True,True)
    staged=pathlib.Path(__file__).with_name("stage-contract.py").read_text()
    assert all(pin in staged for pin in PINS.values())
    print("PASS numeric schema rejects non-whitelisted values and missing arms; no device")
