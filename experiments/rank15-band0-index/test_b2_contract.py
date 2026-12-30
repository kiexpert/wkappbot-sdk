"""Independent boundary-count and C++ B2 parity probes; no data access on bare import."""
import argparse
import hashlib
import itertools
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import band0_index as b

BASE = 787
WORDS = [sum(v << (12-3*i) for i,v in enumerate(p)) for p in itertools.permutations(range(8),5)]

def rank_slots(word):
    order=[(word>>shift)&7 for shift in (12,9,6,3,0)]
    order=[x for x in order if x]
    return [order.index(i) if i in order else 5 for i in range(1,8)]

def independent_cost(a,bw,drop):
    if not drop:return (a^bw).bit_count()
    return sum(x!=y for x,y in zip(rank_slots(a),rank_slots(bw)))

def fixture(drop):
    by_cost={}
    for word in WORDS:
        by_cost.setdefault(independent_cost(BASE,word,drop),word)
    paths={0:[]}
    for _ in range(8):
        next_paths={}
        for s,p in paths.items():
            for cost,w in by_cost.items():
                next_paths.setdefault(s+cost,p+[w])
        paths=next_paths
    costs=sorted(paths)[:30]
    # 24th label has two tied fingerprints. 25th distinct cost must not be included.
    obs=[(f"label{i:02}",paths[c]) for i,c in enumerate(costs)]
    obs.append(("boundary-tie",paths[costs[23]]))
    expected={name for name,seq in obs if sum(independent_cost(BASE,w,drop) for w in seq)<=costs[23]}
    return obs,expected

class ContractTest(unittest.TestCase):
    def test_shortlist_exact_24_and_full_tie(self):
        for drop in (False,True):
            obs,expected=fixture(drop)
            self.assertEqual(len(expected),25)
            engine=b.Rank15Band0Search(obs)
            result=engine.query([BASE]*8,drop,top_k=40)
            self.assertEqual(result["status"],"CANDIDATE_ONLY")
            self.assertEqual({a["label"] for a in result["candidates"]},expected)

    def test_shortlist_mutation_is_detected(self):
        for drop in (False,True):
            obs,expected=fixture(drop)
            for k in (23,26):
                with patch.object(b.Rank15Band0Search,"SHORTLIST_K",k):
                    result=b.Rank15Band0Search(obs).query([BASE]*8,drop,top_k=40)
                self.assertNotEqual({a["label"] for a in result["candidates"]},expected)

    def test_dtw_helper_matches_search_arm(self):
        for drop in (False,True):
            obs,expected=fixture(drop)
            engine=b.Rank15Band0Search(obs)
            q24=b.sampled([BASE]*8,24)
            result=engine.query([BASE]*8,drop,top_k=40)
            refs=dict(obs)
            for item in result["candidates"]:
                self.assertEqual(item["distance"],b.dtw24_distance(q24,b.sampled(refs[item["label"]],24),drop))

def verify_cpp(header,cxx):
    raw=header.read_bytes()
    if hashlib.sha1(b"blob "+str(len(raw)).encode()+b"\0"+raw).hexdigest()!="1317422983c779f67c0e17920240848c7484b03f":
        raise ValueError("wrong exact #1681 header")
    with tempfile.TemporaryDirectory() as name:
        d=Path(name)
        (d/"wk_token_spec.hpp").write_bytes(raw)
        program=d/"probe.cpp"
        program.write_text('#include "wk_token_spec.hpp"\n#include <cstdio>\nint main(){for(unsigned i=0;i<65536;++i){auto w=wk_token_drop_band0(i); std::putchar(w&255); std::putchar((w>>8)&255);}}\n')
        exe=d/"probe"
        subprocess.run([cxx,"-std=c++20","-O2",str(program),"-o",str(exe)],check=True,timeout=90)
        result=subprocess.check_output([str(exe)],timeout=10)
    expected=struct.pack("<65536H",*(b.drop_band0(i) for i in range(65536)))
    if result!=expected:raise ValueError("compiled C++/Python word mismatch")
    print("C++/Python full u16 parity 65536/65536, SHA256",hashlib.sha256(result).hexdigest())

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--header",type=Path)
    p.add_argument("--cxx",default="g++")
    a=p.parse_args()
    if a.header:verify_cpp(a.header,a.cxx)
    unittest.main(argv=[__file__])
