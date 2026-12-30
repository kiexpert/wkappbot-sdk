"""Deterministic no-music fixture: existing grid fitter returns a hypothesis
even with zero active confidence. Preserve candidate records, not acceptance.
"""
import argparse
from pathlib import Path
import audit

def test(path):
    import numpy as np
    c=audit.codec_subset(path,np)
    n=200
    fp=dict(period=np.full(n,40.),phase_abs=np.zeros(n),z=np.full(n,8.),
        active=np.zeros(n,dtype=bool),fl_low=np.full(n,2.),
        fl_mid=np.full(n,2.),fl_high=np.full(n,2.),snare_ratio=np.ones(n))
    grid=c["fit_grid"](fp,0,2)
    audit.check(grid is not None and grid["active_frac"]==0.,"no active confidence")
    candidates=c["detect_drum_hits"](fp,grid,0,2)
    audit.check(bool(candidates),"existing fallback candidate generation")
    # This is the review reporting contract only, no production gate change.
    status=audit.grid_status(grid["active_frac"])
    audit.check(status=="FALLBACK_HYPOTHESES_ONLY","truth boundary")
    print("zero-active grid fixture PASS: candidates retained",len(candidates),status)

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--test",type=Path)
    a=p.parse_args()
    if a.test is None:p.print_help()
    else:test(a.test)
