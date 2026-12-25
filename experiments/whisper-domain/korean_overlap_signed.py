"""Mixture-only regularized signed calibration for anonymous separated candidates."""
import argparse,json
from pathlib import Path
import numpy as np
import korean_overlap_residual as baseline
from korean_overlap_calibrated import calibrate as common_gain


def signed_fit(mixture,raw):
    """First shared amplitude scaling, then bounded signed ridge fit to mixture.

    No reference/transcript input. Abstain on rank deficiency/ill-conditioning,
    or if reconstructed mixture error does not improve. Return candidates only.
    """
    y,_=common_gain(mixture,raw)
    if not np.any(mixture):return y,{'accepted':False,'reason':'silent mixture','coef':[0.,0.]}
    X=y.astype(np.float64).T; m=mixture.astype(np.float64)
    G=X.T@X; diag=np.trace(G)/2
    if not np.isfinite(G).all() or diag<=1e-20:return y,{'accepted':False,'reason':'degenerate energy','coef':[1.,1.]}
    cond=float(np.linalg.cond(G))
    if not np.isfinite(cond) or cond>1000:return y,{'accepted':False,'reason':'ill-conditioned','coef':[1.,1.]}
    coef=np.linalg.solve(G+np.eye(2)*(1e-4*diag),X.T@m)
    coef=np.clip(coef,-2,2);z=(X*coef).T
    peak=float(np.max(np.abs(z)))
    if peak>.98:z*=.98/peak
    prior=float(np.linalg.norm(m-X.sum(1)));post=float(np.linalg.norm(m-z.sum(0)))
    if not np.isfinite(z).all() or post>=prior:return y,{'accepted':False,'reason':'no mix fit benefit','coef':[1.,1.],'condition':cond}
    return z.astype('float32'),{'accepted':True,'coef':coef.tolist(),'condition':cond,'prior_mismatch_relative':prior/max(float(np.linalg.norm(m)),1e-20),'post_mismatch_relative':post/max(float(np.linalg.norm(m)),1e-20)}


def run(args):
    old=baseline.calibrate;diag=[]
    def calibrate_for_probe(m,raw):
        z,d=signed_fit(m,raw);diag.append(d);return z,1.
    baseline.calibrate=calibrate_for_probe
    try:r=baseline.run(args.parquet,args.model,args.separator)
    finally:baseline.calibrate=old
    r['signed_calibration']='mixture-only shared gain then 2-column signed least squares, ridge 1e-4 times mean diagonal, condition max1000, coeff [-2,2], peak .98, accept only finite lower reconstruction error; no reference for calibration, original preserved, no hard subtraction'
    r['fit_diagnostics']=diag
    r['accepted_semantics']='Fit accepted means lower mixture waveform mismatch only; not speech presence, identity, accuracy or authorization to remove.'
    return r

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--separator',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();r=run(a);a.output.write_text(json.dumps(r,indent=2,sort_keys=True)+'\n')
