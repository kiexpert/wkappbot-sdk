#!/usr/bin/env python3
"""Opt-in review-only bounded expansion on exact #1690 search; no production changes."""
import argparse
import hashlib
import json
import pathlib
import sqlite3
import time
import unittest
import band0_index as b0
from bench_band0_index import _load_tokens, _sample

class ExpandedReview(b0.Rank15Band0Search):
    """Only cap changes; base query chooses entire coarse boundary ties or returns overflow."""
    def __init__(self, observations, cap=96):
        if type(cap) is not int or cap not in (40,96,192):
            raise ValueError("review cap must be 40, 96 or 192")
        super().__init__(observations)
        self.MAX_SHORTLIST=cap
    def query(self, sequence, drop_band0=None, top_k=5):
        if type(top_k) is not int or not 1<=top_k<=self.MAX_SHORTLIST:
            raise ValueError("top_k outside bounded review cap")
        return super().query(sequence,drop_band0,top_k)

class Tests(unittest.TestCase):
    def test_entire_boundary_or_overflow(self):
        seq=[787]*8
        obs=[(f"label{i:03d}",seq) for i in range(65)]
        base=b0.Rank15Band0Search(obs)
        self.assertEqual(base.query(seq,True)["status"],"SHORTLIST_OVERFLOW")
        for drop in (False,True):
            res=ExpandedReview(obs,96).query(seq,drop)
            self.assertEqual(res["status"],"CANDIDATE_ONLY")
            self.assertEqual(len(res["candidates"]),65)
            self.assertEqual(len(res["top1_labels"]),65)
            self.assertEqual({c["label"] for c in res["candidates"]},{x[0] for x in obs})
        over=ExpandedReview(obs+[(f"other{i:03d}",seq) for i in range(32)],96).query(seq,True)
        self.assertEqual(over["status"],"SHORTLIST_OVERFLOW")
        self.assertEqual(over["selected"],97)
        self.assertEqual(over["candidates"],[])
    def test_identical_small_bank(self):
        obs=[("가",[787]*5),("나",[1889]*5),("다",[1894]*5)]
        for drop in (False,True):
            a=b0.Rank15Band0Search(obs).query([787]*5,drop)
            b=ExpandedReview(obs).query([787]*5,drop)
            self.assertEqual(a,b)
    def test_invalid_topk(self):
        s=ExpandedReview([("가",[787])])
        for k in (0,-1,97,True,1.5,None):
            with self.assertRaises(ValueError):s.query([787],True,k)
        self.assertEqual(s.query([],True)["status"],"INVALID_SEQUENCE")

def score(search, q, labels, drop):
    top1=top1_tied=top5=overflow=other=0
    times=[]
    outputs=[]
    for label in labels:
        t=time.perf_counter_ns()
        r=search.query(q[label],drop_band0=drop)
        times.append((time.perf_counter_ns()-t)/1e6)
        outputs.append(r)
        if r["status"]=="SHORTLIST_OVERFLOW":
            overflow+=1
            continue
        if r["status"]!="CANDIDATE_ONLY":
            other+=1
            continue
        top1+=r["candidates"][0]["label"]==label
        top1_tied+=label in r["top1_labels"]
        top5+=any(x["label"]==label for x in r["candidates"])
    n=len(labels);ordered=sorted(times)
    return dict(n=n,top1=top1,top1_tied=top1_tied,top5=top5,overflow=overflow,other=other,
       p50_ms=round(ordered[(n-1)//2],4),p95_ms=round(ordered[round(.95*(n-1))],4),
       max_ms=round(max(ordered),4)),outputs

def compare(pool,n):
    sha=hashlib.sha256(pool.read_bytes()).hexdigest()
    if sha!='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc':
        raise ValueError("unexpected official source digest")
    with sqlite3.connect(pool.resolve().as_uri()+"?immutable=1&mode=ro",uri=True) as c:
        single="lang='ko' AND noise='clean' AND length(label)=1 AND unicode(label) BETWEEN 44032 AND 55223"
        voiced=_load_tokens(c,single+" AND mode='normal' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        whisper=_load_tokens(c,single+" AND mode='whisper' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        gen2=_load_tokens(c,single+" AND mode='normal' AND speed='wpm200' AND origin='R8_F3SCALE'")
        pool_rows=c.execute("SELECT count(*) FROM tokens").fetchone()[0]
    r={"source_sha":sha,"pool_rows":pool_rows,"gallery_labels":len(voiced),"scope":"synthetic reference pool, full denominator includes all overflow and invalid","conditions":{}}
    old=b0.Rank15Band0Search(voiced.items());old._ensure_rank()
    arms=[("full8_old",old,False),("B2_old",old,True)]
    for cap in (96,192):
        search=ExpandedReview(voiced.items(),cap);search._ensure_rank()
        arms.append((f"B2_expand{cap}",search,True))
    for name,q in (("whisper_to_voiced_s1",whisper),("voiced_to_voiced_wpm200",gen2)):
        labels=_sample([l for l in q if l in voiced],n)
        results={};outputs={}
        for arm,search,drop in arms:
            stats,out=score(search,q,labels,drop)
            results[arm]=stats;outputs[arm]=out
            print(name,arm,stats,flush=True)
        for arm in ("B2_expand96","B2_expand192"):
            unchanged=sum(a==b for a,b in zip(outputs["B2_old"],outputs[arm]) if a["status"]!="SHORTLIST_OVERFLOW")
            expected=sum(a["status"]!="SHORTLIST_OVERFLOW" for a in outputs["B2_old"])
            if unchanged!=expected:raise RuntimeError("non-overflow result drift")
            results[arm]["unchanged_old_nonoverflow_count"]=unchanged
        r["conditions"][name]=results
    return r

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--pool",type=pathlib.Path)
    p.add_argument("--out",type=pathlib.Path)
    p.add_argument("--queries",type=int,default=300)
    p.add_argument("--test",action="store_true")
    a=p.parse_args()
    if a.test:
        unittest.main(argv=[__file__])
    elif a.pool and a.out and 1<=a.queries<=3256:
        a.out.write_text(json.dumps(compare(a.pool,a.queries),indent=2)+"\n")
    elif a.pool or a.out:p.error("--pool and --out required; queries 1..3256")
    else:p.print_help()
