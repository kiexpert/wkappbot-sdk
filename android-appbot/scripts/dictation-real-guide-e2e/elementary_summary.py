"""Pure aggregation of six independent disposable elementary result files.
No authority to dispatch or request a fresh run; no actual audio.
"""
import argparse,json,pathlib,re
from elementary_cases import CASES,complete_archive,correct_live_fragment,final_text,recipe,score,validate_recipe_manifest

def observation_metrics(case):
    events=case.get("pcm_events",[])
    if [e.get("event") for e in events]!=["synthesis_start","synthesis_end","stream_start","stream_end"]:
        raise ValueError("Missing authenticated PCM event sequence")
    if any(e.get("case")!=case.get("case") for e in events):
        raise ValueError("Mismatched PCM event case")
    start=events[2].get("monotonic_ns");end=events[3].get("monotonic_ns")
    if type(start) is not int or type(end) is not int or not 0<start<end:
        raise ValueError("Missing stream observation time bounds")
    observations=case.get("observations")
    if not isinstance(observations,list) or not observations:
        raise ValueError("Missing actual observation proof")
    previous=-1
    for x in observations:
        t=x.get("ns");b=x.get("lexical_bodies");ordinal=x.get("ordinal")
        if (type(t) is not int or t<=previous or not isinstance(b,list) or
            not isinstance(x.get("visible_rows"),list) or x.get("utterance_kind") not in
            ("quiet","waiting","neutral","progress","preview")):
            raise ValueError("Invalid actual observation proof")
        if b and (x["utterance_kind"]!="preview" or not ((type(ordinal) is int and ordinal>0) or (isinstance(x.get("ordinals"),list) and x["ordinals"] and all(type(i) is int and i>0 for i in x["ordinals"]))) or
                  any(not isinstance(y,str) or not any(c.isalnum() for c in y)
                      or y.startswith(("=", "(", "미확정 음향")) for y in b)):
            raise ValueError("Invalid lexical observation")
        if x.get("source_rows") is not None:
            rows=x["source_rows"]
            if not isinstance(rows,list) or any(not isinstance(r,dict) or not isinstance(r.get("lexical"),list) for r in rows):
                raise ValueError("Invalid source-row observation")
            positive=[r["ordinal"] for r in rows if type(r.get("ordinal")) is int and r["ordinal"]>0]
            rebuilt=[v for r in rows if r.get("kind")=="preview" and r.get("ordinal") in positive for v in r["lexical"]]
            if len(set(positive))!=len(positive) or sorted(positive)!=x.get("ordinals") or rebuilt!=b:
                raise ValueError("Multirow lexical observation mismatch")
        previous=t
    inside=[x for x in observations if start<=x["ns"]<=end]
    first=next((x["ns"] for x in observations if x["ns"]>=start and x["lexical_bodies"]),None)
    live=bool(any(x["lexical_bodies"] for x in inside))
    wanted=recipe(case["case"])["text"] if case["case"]!="silence" else ""
    # A full exact lexical fragment, at least two syllables, not simply any output.
    correct=bool(wanted and any(correct_live_fragment(wanted,y)
        for x in inside for y in x["lexical_bodies"]))
    quiet=bool(inside and case.get("settled_rows")==[] and all(x["ordinal"] is None and not x.get("ordinals")
        and not x["lexical_bodies"] and not x["visible_rows"] for x in observations))
    if not inside:raise ValueError("No actual in-stream observations")
    return live,correct,quiet,None if first is None else (first-start)/1e6


def summarize(reports):
    bycase={};candidate=None;model_ready=None;profile=None; known=set(); heldout=set(); pcm_hashes=set()
    for r in reports:
        case=r.get("case")
        if case not in CASES or case in bycase:raise ValueError("Unknown or duplicate elementary case")
        if r.get("complete") is not True:raise ValueError("Incomplete real Guide result")
        cand=r.get("signed_candidate")
        if not isinstance(cand,dict) or set(cand)!={"artifact_id","build_run_id","source_commit","version_code","apk_sha256"}:
            raise ValueError("Missing exact signed candidate evidence")
        if (not all(type(cand[k]) is int and cand[k]>0 for k in ("artifact_id","build_run_id","version_code"))
                or not re.fullmatch("[a-f0-9]{40}",cand["source_commit"]) or
                not re.fullmatch("[a-f0-9]{64}",cand["apk_sha256"]) or cand["apk_sha256"]!=r.get("apk_sha256")):
            raise ValueError("Invalid exact signed candidate evidence")
        if not isinstance(r.get("profile"),str) or not r["profile"] or type(r.get("optional_model_files_ready")) is not bool:
            raise ValueError("Missing exact profile or optional readiness state")
        if candidate is None:
            candidate=cand;profile=r["profile"];model_ready=r["optional_model_files_ready"]
        if cand!=candidate or r.get("profile")!=profile or r.get("optional_model_files_ready")!=model_ready:
            raise ValueError("Do not mix APKs, profiles or optional model states")
        cases=r.get("cases",[])
        if len(cases)!=2 or cases[0].get("case")!="silence" or cases[1].get("case")!=case:
            raise ValueError("Missing actual fresh silence/elementary case")
        if cases[0].get("silence_pass") is not True or cases[1].get("complete") is not True:
            raise ValueError("Silence or capture completion not proven")
        silence_metrics=observation_metrics(cases[0])
        if not silence_metrics[2]:raise ValueError("Silence proof inconsistent")
        live,correct,_,first=observation_metrics(cases[1])
        if live!=cases[1].get("lexical_during_stream") or correct!=cases[1].get("correct_lexical_during_stream") or first!=cases[1].get("first_lexical_observed_ms"):
            raise ValueError("Lexical observation result inconsistent")
        events=cases[1].get("pcm_events",[])
        if [e.get("event") for e in events]!=["synthesis_start","synthesis_end","stream_start","stream_end"]:
            raise ValueError("Missing authenticated PCM event sequence")
        synth=events[1]
        if synth.get("sample_rate")!=16000 or not re.fullmatch("[a-f0-9]{64}",synth.get("pcm_sha256","")):
            raise ValueError("Missing exact PCM source identity")
        if synth["pcm_sha256"] in pcm_hashes:raise ValueError("Repeated whole PCM fixture")
        pcm_hashes.add(synth["pcm_sha256"])
        lineage=validate_recipe_manifest(case,synth)
        (heldout if case.endswith("holdout") else known).update(
            h for seg in lineage["segments"] for h in (seg["source_sha256"],seg["pcm_sha256"]))
        compact=r.get("compact_rows_newest_first",[]);history=r.get("history_rows",[])
        full=complete_archive(compact,history,r.get("history_non_scrollable"),r.get("history_navigation"))
        observed=" ".join(final_text(row) for row in reversed(compact))
        actual=score(recipe(case)["text"],observed)
        # Cross-check the actual runner's independently reported outcome, not its
        # asserted "pass" alone. Raw audio is not in a result file.
        if (actual!=r.get("archive_score") or full!=r.get("archive_complete_observable")
                or bool(full and actual["exact_sequence"] and correct)!=r.get("strict_pass")):
            raise ValueError("Inconsistent real Guide result")
        bycase[case]={"archive_complete":full,"score":actual,"live":live,
                      "correct_lexical_during_stream":correct,"first_lexical_ms":first}
    if set(bycase)!=set(CASES):raise ValueError("Require all six actual cases; no partial graduation")
    overlap=known & heldout
    scoped={mode:{"n":3,"exact_cases":sum(bycase[c]["archive_complete"] and bycase[c]["score"]["exact_sequence"]
                     for c in CASES if c.startswith("cv-"+mode+"-")),
                  "live_cases":sum(bycase[c]["live"] for c in CASES if c.startswith("cv-"+mode+"-"))}
            for mode in ("normal","whisper-variant")}
    return {"scope":"controlled visible base 14-syllable sequence only; not 399-CV, human whisper, Fold5, model identity, or physical stereo",
            "signed_candidate":candidate,"profile":profile,"optional_model_files_ready":model_ready,
            "holdout_recipe_digest_overlap":len(overlap),"case_results":bycase,"by_mode":scoped,
            "complete_archive_case_count":sum(x["archive_complete"] for x in bycase.values()),
            "controlled_sequence_pass":not overlap and all(x["archive_complete"] and x["score"]["exact_sequence"] for x in bycase.values()),
            "controlled_realtime_pass":not overlap and all(x["archive_complete"] and x["score"]["exact_sequence"] and x["correct_lexical_during_stream"] for x in bycase.values())}

def main():
    p=argparse.ArgumentParser();p.add_argument("reports",nargs=6,type=pathlib.Path);a=p.parse_args()
    print(json.dumps(summarize([json.loads(path.read_text()) for path in a.reports]),ensure_ascii=False,indent=2))
if __name__=="__main__":
    import sys,unittest
    if len(sys.argv)==1:
        sys.modules.setdefault("elementary_summary",sys.modules[__name__])
        r=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName("test_elementary_summary"))
        sys.exit(0 if r.testsRun and r.wasSuccessful() and not r.skipped else 1)
    main()
