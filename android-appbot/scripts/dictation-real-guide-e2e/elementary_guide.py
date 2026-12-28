"""One explicit elementary synthetic case on a fresh, verified actual Guide AVD.

Separate from the historical TTS baseline. No app hook or inferred
utterance identity. Archive score is advisory unless complete visible evidence.
"""
import argparse
import hashlib
import json
import os
import pathlib
import re
import signal
import subprocess
import time
import xml.etree.ElementTree as ET
from elementary_cases import CASES, complete_archive, correct_live_fragment, final_text, recipe, score, validate_recipe_manifest
from guide_e2e import (PACKAGE, adb, check_emulator, dump, ensure_quiet_renderer,
    has_required_grants, rowtext, save, scroll, tagged, tap, wait, wait_capture_ready)
from renderer_profile import (LOST, VAD_PROFILES, card_nodes, from_evidence,
    quality_sample, queue_state, quiet_ready, renderer_ready, renderer_route, single_label)

def persist(path, result):
    tmp=path.with_suffix(".tmp")
    tmp.write_text(json.dumps(result, ensure_ascii=False, indent=2))
    tmp.replace(path)

def stop_child(proc):
    if proc.poll() is None:
        try:os.killpg(proc.pid,signal.SIGTERM)
        except ProcessLookupError:pass
        try:proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            try:os.killpg(proc.pid,signal.SIGKILL)
            except ProcessLookupError:pass
            proc.wait(timeout=5)

def lexical_from_utterance(u):
    if "rows" in u:
        return [v for r in u["rows"] if r["kind"]=="preview" and type(r["ordinal"]) is int and r["ordinal"]>0 for v in r["lexical"]]
    if u.get("kind") != "preview":
        return []
    values=list(u.get("lanes", {}).values()) if u.get("lanes") else [u.get("text","")]
    return [x for x in values if isinstance(x,str) and any(c.isalnum() for c in x)
            and not x.startswith(("=", "(", "미확정 음향"))]


def stream_case(a, profile, case, result, previous):
    s=a.serial;out=a.output
    info={"case":case,"complete":False,"observations":[],"pcm_events":[],
          "first_final_row_ns":None}
    result["cases"].append(info);persist(out/"result.json",result)
    observation=info["observations"]
    first_preview=False
    def sample(during):
        nonlocal first_preview
        n,raw=dump(s);now=time.monotonic_ns()
        if not has_required_grants(adb(s,"shell","dumpsys","package",PACKAGE)):
            raise RuntimeError("Ordinary permission revoked")
        q=queue_state(n,profile)
        if q==LOST or not renderer_ready(n,profile) or not renderer_route(n,profile):
            raise RuntimeError("Actual capture not ready, route unverified or input loss")
        quality=quality_sample(n,now,profile)
        u=quality.get("utterance")
        if not isinstance(u,dict) or u.get("kind")=="ambiguous":
            raise RuntimeError("Actual VAD/preview identity unsupported or ambiguous")
        # quality_sample is source-profile audited; its recognized tagged
        # lexical bodies exclude acoustic codes and archive labels.
        texts=lexical_from_utterance(u)
        if texts and not (u["kind"]=="preview" and (bool(u.get("ordinals")) or (type(u.get("ordinal")) is int and u["ordinal"]>0))):
            raise RuntimeError("Tagged lexical body lacks positive actual VAD preview identity")
        if tagged(n,"dictation_noise_summary"):raise RuntimeError("Folded/nonlexical archive evidence prevents full sequence proof")
        rows=rowtext(n)
        observation.append({"ns":now,"during_injector":during,"route":quality["route"],
             "queue":q,"utterance_kind":u["kind"],"ordinal":u.get("ordinal"),
             "ordinals":u.get("ordinals",[]),"source_rows":u.get("rows"),"lexical_bodies":texts,"visible_rows":rows})
        if texts and not first_preview:
            save(out,case+"-first-lexical",raw,s);first_preview=True
        if rows!=previous and info["first_final_row_ns"] is None:
            info["first_final_row_ns"]=now
            save(out,case+"-first-archive",raw,s)
        return n,raw,rows
    events=out/(case+"-pcm-events.jsonl")
    proc=None
    try:
        cmd=["python3",str(pathlib.Path(__file__).with_name("inject_public_mic.py")),
             "--serial",s,"--discovery",str(a.discovery),"--case",case]
        with events.open("w") as stdout,(out/(case+"-rpc-errors.txt")).open("w") as stderr:
            proc=subprocess.Popen(cmd,stdout=stdout,stderr=stderr,text=True,start_new_session=True)
            deadline=time.monotonic()+220
            while proc.poll() is None:
                if time.monotonic()>=deadline:raise RuntimeError("Elementary microphone injector timed out")
                sample(True);time.sleep(.4)
            if proc.wait(timeout=5):raise RuntimeError("Actual microphone injection failed")
        pcm=[json.loads(line) for line in events.read_text().splitlines() if line.strip()]
        info["pcm_events"]=pcm;persist(out/"result.json",result)
        if ([e["event"] for e in pcm]!=["synthesis_start","synthesis_end","stream_start","stream_end"] or
                any(e["case"]!=case for e in pcm)):
            raise RuntimeError("Incomplete authenticated microphone stream proof")
        synth=pcm[1];start=pcm[2]["monotonic_ns"];end=pcm[3]["monotonic_ns"]
        if (synth["sample_rate"]!=16000 or synth["samples"]<=0 or
                not re.fullmatch("[a-f0-9]{64}",synth["pcm_sha256"]) or not start<end):
            raise RuntimeError("Invalid microphone source metadata")
        if case!="silence":validate_recipe_manifest(case,synth)
        # Do not stop at the first archive row: wait for actual queue/quiet
        # state and a stable archive, regardless of actual number of segments.
        deadline=time.monotonic()+150
        stable_since=None;last=None
        while time.monotonic()<deadline:
            n,raw,rows=sample(False)
            if quiet_ready(n,profile) and rows==last:
                if stable_since is None:stable_since=time.monotonic()
                if time.monotonic()-stable_since>=4:break
            else:stable_since=None
            last=rows;time.sleep(.5)
        else:raise RuntimeError("Actual quiet/queue/archive settle not established")
        save(out,case+"-settled",raw,s)
        inside=[x for x in observation if start<=x["ns"]<=end]
        lexical=[x for x in observation if x["ns"]>=start and x["lexical_bodies"]]
        during=[x for x in inside if x["lexical_bodies"]]
        prior_final=[x for x in lexical if info["first_final_row_ns"] is not None and x["ns"]<info["first_final_row_ns"]]
        delta=lambda ns:None if ns is None else (ns-start)/1e6
        info.update(complete=True, settled_rows=rows, stream_ms=(end-start)/1e6,
                    in_stream_observations=len(inside),
                    first_lexical_observed_ms=delta(lexical[0]["ns"] if lexical else None),
                    first_archive_observed_ms=delta(info["first_final_row_ns"]),
                    lexical_during_stream=bool(during), correct_lexical_during_stream=bool(case!="silence" and any(correct_live_fragment(recipe(case)["text"],v) for x in during for v in x["lexical_bodies"])), lexical_before_first_archive=bool(prior_final),
                    native_model_loaded="NOT_OBSERVABLE: tagged lexical result is not model identity",
                    timing_scope="UI poll upper bounds from PCM stream start; not decoder/physical mic latency")
        if case=="silence":
            info["silence_pass"]=bool(inside) and rows==previous and all(
                x["ordinal"] is None and not x.get("ordinals") and not x["lexical_bodies"] and x["visible_rows"]==previous
                for x in observation)
        persist(out/"result.json",result)
        if case=="silence" and not info["silence_pass"]:raise RuntimeError("Actual silence admitted speech")
        return rows
    finally:
        if proc is not None:stop_child(proc)
        if events.exists() and not info["pcm_events"]:
            try:info["pcm_events"]=[json.loads(line) for line in events.read_text().splitlines() if line.strip()]
            except json.JSONDecodeError:info["pcm_event_parse_failed"]=True
        persist(out/"result.json",result)

def ordinary_stop(a,profile):
    s=a.serial;n,_=dump(s)
    if not renderer_ready(n,profile):raise RuntimeError("Actual Stop unavailable")
    b=tagged(card_nodes(n),"dictation_stop_capture")
    if len(b)!=1:raise RuntimeError("Ambiguous actual Stop")
    tap(s,b[0])
    def stopped(nodes):
        c=card_nodes(nodes);status=single_label(c,"dictation_guide_current_state") or ""
        return bool(c and status.startswith("마이크 비활성") and not tagged(c,"dictation_stop_capture")
            and not any(x.get("resource-id","").rsplit("/",1)[-1].startswith("dictation_live_utterance_") for x in c)
            and not tagged(c,"local_dictation_live_progress") and not tagged(c,"local_dictation_live_preview"))
    n,raw=wait(s,stopped,30);save(a.output,"stopped",raw,s)
    return rowtext(n)

def records(a):
    s=a.serial
    # Only normal visible records control, no direct DB access.
    for _ in range(12):
        n,_=dump(s);b=tagged(n,"home_dictation_open")
        if len(b)==1:break
        if len(b)>1:raise RuntimeError("Ambiguous records control")
        scroll(s,True);time.sleep(.4)
    else:raise RuntimeError("Actual records control not visible")
    tap(s,b[0])
    n,raw=wait(s,lambda nodes: tagged(nodes,"dictation_records_back") and tagged(nodes,"local_dictation_timeline"),30)
    time.sleep(2)
    n,raw=dump(s);save(a.output,"records",raw,s)
    timelines=tagged(n,"local_dictation_timeline")
    if len(timelines)!=1 or len(tagged(n,"dictation_records_back"))!=1:
        raise RuntimeError("Actual records evidence missing or ambiguous")
    if tagged(n,"dictation_noise_summary"):raise RuntimeError("Archive fold prevents complete visible record proof")
    return rowtext(n),timelines[0].get("scrollable")=="false",bool(tagged(n,"dictation_history_navigation"))

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--serial",required=True);p.add_argument("--discovery",type=pathlib.Path,required=True)
    p.add_argument("--output",type=pathlib.Path,required=True);p.add_argument("--apk-sha256",required=True)
    p.add_argument("--case",choices=tuple(CASES),required=True);a=p.parse_args()
    a.output.mkdir(parents=True,exist_ok=False)
    result={"scope":"one real signed Guide disposable synthetic keyboard CV sequence; not human whisper or 399-CV graduation",
            "case":a.case,"apk_sha256":a.apk_sha256,"cases":[],"complete":False,"strict_pass":False}
    persist(a.output/"result.json",result)
    try:
        if os.environ.get("WK_GUIDE_ELEMENTARY_CASE")!=a.case:raise RuntimeError("Elementary case not explicitly dispatched")
        check_emulator(a.serial)
        if not re.fullmatch("[a-f0-9]{64}",a.apk_sha256):raise RuntimeError("Invalid APK digest")
        profile=from_evidence(a.output.parent,a.apk_sha256)
        if profile not in VAD_PROFILES:raise RuntimeError("Require exact audited VAD Guide profile")
        path=adb(a.serial,"shell","pm","path",PACKAGE).strip()
        if not path.startswith("package:") or "\n" in path:raise RuntimeError("Require single signed release APK")
        installed=adb(a.serial,"exec-out","cat",path[len("package:"):],binary=True,timeout=120)
        if hashlib.sha256(installed).hexdigest()!=a.apk_sha256:raise RuntimeError("Installed release digest mismatch")
        del installed
        result["profile"]=profile
        proof=json.loads((a.output.parent/"signed-candidate-provenance.json").read_text())
        result["signed_candidate"]={k:proof[k] for k in ("artifact_id","build_run_id","source_commit","version_code","apk_sha256")}
        if os.environ.get("WK_GUIDE_STREAM_MODEL","0")=="1":
            proof=json.loads((a.output.parent/"stream-model-readiness.json").read_text())
            if proof.get("result")!="READY_FILES_ONLY" or proof.get("requested") is not True:
                raise RuntimeError("Requested optional model files not proven ready")
            result["optional_model_files_ready"]=True
        else:result["optional_model_files_ready"]=False
        n,raw=wait_capture_ready(a.serial,a.output,180,profile)
        if rowtext(n):raise RuntimeError("Fresh empty disposable archive required")
        ensure_quiet_renderer(a.serial,a.output,"quiet-before-silence",[],profile=profile)
        stream_case(a,profile,"silence",result,[])
        ensure_quiet_renderer(a.serial,a.output,"quiet-before-speech",[],profile=profile)
        compact=stream_case(a,profile,a.case,result,[])
        stopped=ordinary_stop(a,profile)
        if compact!=stopped:
            raise RuntimeError("Archive changed after actual Stop; cannot attribute complete sequence")
        history,non_scrollable,has_nav=records(a)
        observed=" ".join(final_text(row) for row in reversed(stopped))
        complete=complete_archive(stopped,history,non_scrollable,has_nav)
        result.update(compact_rows_newest_first=stopped,history_rows=history,
            history_non_scrollable=non_scrollable,history_navigation=has_nav,
            archive_complete_observable=complete,
            archive_score=score(recipe(a.case)["text"],observed),complete=True)
        result["recognition_pass"]=bool(complete and result["archive_score"]["exact_sequence"])
        result["real_time_lexical_pass"]=bool(result["cases"][-1]["correct_lexical_during_stream"])
        result["strict_pass"]=result["recognition_pass"] and result["real_time_lexical_pass"]
        persist(a.output/"result.json",result)
        if not result["strict_pass"]:raise RuntimeError("Elementary sequence/complete archive/live lexical gate not met")
    except (RuntimeError,AssertionError,ValueError,KeyError,OSError,subprocess.SubprocessError,ET.ParseError) as error:
        result["failure"]=str(error)
        persist(a.output/"result.json",result)
        raise
if __name__=="__main__":
    import sys, unittest
    if len(sys.argv)==1:
        sys.modules.setdefault("elementary_guide",sys.modules[__name__])
        r=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_elementary_guide"))
        sys.exit(0 if r.testsRun and r.wasSuccessful() and not r.skipped else 1)
    main()
