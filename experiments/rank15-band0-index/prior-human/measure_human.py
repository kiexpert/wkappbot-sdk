#!/usr/bin/env python3
"""Read pinned public receipts only. No new data, labels, database or media."""
import argparse, hashlib, json, struct, sys
from pathlib import Path
from collections import Counter, defaultdict
ROOT = Path(__file__).resolve().parent
def sha(b): return hashlib.sha256(b).hexdigest()
def digest(p): return sha(p.read_bytes())
def run():
    expected=json.loads((ROOT/"input-lock.json").read_text())
    for file,meta in expected.items():
        if digest(ROOT/"pinned"/file)!=meta["sha256"]:raise ValueError("pinned input differs: "+file)
    sys.path.insert(0,str(ROOT/'pinned'))
    import band0_index as b
    if b.DROP7_LUT_FNV1A64_ACTUAL != 0x2957cbcb7786d105:
        raise ValueError("LUT mismatch")
    files = {
      "korean-lingua-coda-v3":"ko_normal",
      "korean-lingua-coda-v3-delta":"ko_normal",
      "whisper-preview-sector":"en_whisper",
      "tech-new-telephony":"en_normal",
      "lemon-whisper":"en_whisper",
      "rosehill-whisper":"en_whisper",
      "commons-whisper":"en_whisper"}
    receipts={}; rows=[]
    def add(dataset, mode, group, r, codes, rank, pcm):
        if r.get("confirmed_hits",0) != 0 or r.get("autoaccept",False):
            raise ValueError("unexpected promotion")
        if not b.valid_sequence(codes): raise ValueError("invalid packed original sequence")
        if sha(b.pack_codes(codes)) != rank: raise ValueError("rank digest mismatch")
        rows.append(dict(dataset=dataset,mode=mode,group=group,rate=float(r["rate"]),
            codes=codes,rank=rank,pcm=pcm))
    for f,mode in files.items():
        p=ROOT/'pinned'/(f+'.json')
        if not p.is_file(): raise FileNotFoundError(p)
        d=json.loads(p.read_bytes()); receipts[f]=digest(p)
        if f.startswith("korean"):
            for s in d["sources"]:
                for r in s["observations"]:
                    if r.get("candidate_eligible"):
                        add(f,mode,s["source"]["source_sha"],r,r["codes"],r["rank_sha"],r["pcm_sha"])
        elif f=="tech-new-telephony":
            for s in d["hints"]:
                for r in s["observations"]:
                    if r.get("candidate_eligible"):
                        add(f,mode,s["source_sha"]+":"+str(s["start_ms"])+":"+str(s["end_ms"]),r,r["codes"],r["rank_sha"],r["pcm_sha"])
        elif f=="commons-whisper":
            for r in d:
                if r.get("candidate_eligible"):
                    add(f,mode,r["source"]["source_sha256"],r,b.unpack_codes(bytes.fromhex(r["rank_blob_hex"])),r["rank_sha"],r["pcm_sha"])
        else:
            for r in d["candidates"]:
                if r.get("valid"):
                    add(f,mode,r["source_sha"],r,r["codes"],r["rank_sha"],r["pcm_sha"])
    p=ROOT/'pinned'/'topik.json'
    d=json.loads(p.read_bytes());receipts["topik"]=digest(p)
    for r in d["observations"]:
        q=r["frame_sidecar"]
        add("topik","ko_normal",d["source"]["source_sha256"],r,q["codes"],q["packed_rank_sha256"],r["pcm_sha256"])
    unique={}; duplicates=0
    for r in rows:
        key=r["pcm"]
        if key in unique:
            if r["rank"] != unique[key]["rank"]:raise ValueError("PCM/hash disagreement")
            duplicates+=1
        else:unique[key]=r
    rows=list(unique.values())
    def collision(rs,project):
        m=defaultdict(set); raw=defaultdict(set)
        for r in rs:
            key=tuple(project(r["codes"]));m[key].add(r["group"]);raw[key].add(r["rank"])
        return {"observations":len(rs),"distinct_signatures":len(m),"cross_group_collision_signatures":sum(len(v)>1 for v in m.values()),
                "distinct_raw_sequences_collapsed":sum(len(v)-1 for v in raw.values())}
    def evaluate(ref,query,include_same):
        out={}
        for arm in (False,True):
            by_rate=defaultdict(Counter)
            for r in query:
                bank=[(x["group"],x["codes"]) for x in ref if include_same or x["group"]!=r["group"]]
                o=b.Rank15Band0Search(bank).query(r["codes"],drop_band0=arm)
                c=by_rate[str(r["rate"])]; c["queries"]+=1;c[o["status"]]+=1
                if o["status"]=="CANDIDATE_ONLY":
                    candidates=o["candidates"];first=o["top1_labels"]
                    c["top1_ties"]+=len(first)>1;c["top1_alternatives"]+=len(first)
                    c["topk_alternatives"]+=len(candidates);c["zero_distance"]+=bool(candidates and candidates[0]["distance"]==0)
                    if include_same:
                        c["same_recording_top1"]+=r["group"] in first
                        c["same_recording_top1_unique"]+=first==[r["group"]]
                        c["same_recording_topk"]+=r["group"] in [q["label"] for q in candidates]
            out["B2" if arm else "full8"]={k:dict(v) for k,v in sorted(by_rate.items())}
        return out
    modes={}
    for m in sorted({r["mode"] for r in rows}):
        rs=[r for r in rows if r["mode"]==m];ref=[r for r in rs if r["rate"]==1];query=[r for r in rs if r["rate"]>1]
        if len({r["group"] for r in ref})!=len(ref): raise ValueError("nonunique source group reference")
        frames={c for r in rs for c in r["codes"]}; projected={b.drop_band0(c) for c in frames}
        modes[m]={"distinct_observed_frame_codes":len(frames),"distinct_projected_frame_codes":len(projected),"sequence_count":len(rs),"reference_source_intervals":len(ref),"code_positions":sum(len(r["codes"]) for r in rs),
            "datasets":dict(Counter(r["dataset"] for r in rs)),
            "full_sequence":{"full8":collision(rs,lambda a:a),"B2":collision(rs,lambda a:[b.drop_band0(c) for c in a])},
            "sampled24":{"full8":collision(rs,lambda a:b.sampled(a,24)),"B2":collision(rs,lambda a:[b.drop_band0(c) for c in b.sampled(a,24)])},
            "same_recording_rate_consistency":evaluate(ref,query,True),"source_interval_excluded":evaluate(ref,rs,False)}
    enref=[r for r in rows if r["mode"]=="en_normal" and r["rate"]==1]
    enquery=[r for r in rows if r["mode"]=="en_whisper"]
    result={"exact_b2_source":digest(ROOT/'pinned'/'band0_index.py'),"b2_head":"11c99f9516561b0793f6b51db3b98259f4d09786",
      "receipt_sha256":receipts,"all_rows":len(rows),"pcm_duplicates_removed":duplicates,"code_positions":sum(len(r["codes"]) for r in rows),"modes":modes,
      "english_whisper_to_normal_unpaired":evaluate(enref,enquery,False),
      "mixed_language_phonation_capacity_stress":evaluate([r for r in rows if r["rate"]==1],rows,False),"lexical_accuracy":None,
      "confirmed_hits":0,"autoaccept":False,"training":False,"production":False,
      "source_note":"Opaque interval identities only; rate variants dependent; telephony one original talk, no independent speaker claim. Cross-phonation labels unavailable; no lexical inference."}
    (ROOT/'result.json').write_text(json.dumps(result,indent=2,sort_keys=True)+"\n")
    print(json.dumps(result,ensure_ascii=False))
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true')
    args=p.parse_args()
    if args.run:run()
    else:p.print_help()
