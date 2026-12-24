#!/usr/bin/env python3
"""Digital-only abstract vector subtraction, no audio generation/output or physical geometry."""
import sys
if sys.argv[1:] != ["--run"]:
    print("Usage: python3 residual.py --run")
    raise SystemExit(0 if not sys.argv[1:] else 2)
import json,numpy as np
R=np.random.default_rng(20261225)
# Separate development, validation and untouched test blocks; numeric vectors only.
N=4096
def vec():return R.standard_normal((3,N))
def rms(v):return np.sqrt(np.mean(v*v))
def norm(v):return v/rms(v)
def lag(v,j):return np.roll(v,j,axis=1)
def fit(y,x):
    a=float(np.dot(y,x)/np.dot(x,x)); corr=float(np.dot(y,x)/(np.linalg.norm(y)*np.linalg.norm(x)))
    return a,corr
def p(v):return float(np.mean(v*v))
def improvement(y,res):
    if p(y)==0:return None  # no baseline error, dB reduction undefined
    return 10*np.log10(p(y)/max(p(res),1e-30))
# Candidate gain limited to independent calibration's range; no identity/physical inference.
def propose(y,t,evidence=True,protected=None,max_gain=4.0):
    if not evidence:return None,'no_independent_template_calibration'
    scores=[]
    for shift in range(-6,7):
        x=lag(t,shift)
        a,c=fit(y[0],x[0]); scores.append((abs(c),shift,a,x))
    scores.sort(key=lambda a:a[0],reverse=True)
    c,j,a,x=scores[0]
    if c<.15 or c-scores[1][0]<.08 or not(0<a<=max_gain):return None,'weak_ambiguous_or_excess_gain'
    # If a separately calibrated protected reference is available, reject shared subspace.
    if protected is not None:
        _,pc=fit(protected[1],x[1])
        if abs(pc)>.12:return None,'protected_subspace_overlap'
    b,c2=fit(y[1],x[1])
    if c2<.15 or abs(b-a)>max(.1,.2*a):return None,'heldout_coefficient_unstable'
    # Matched contribution only; shrink fitted gain, validate improvement, never force energy to zero.
    g=.9*min(a,b)
    z=y-g*x
    if improvement(y[1],z[1]) is None or improvement(y[1],z[1])<.20:return None,'heldout_no_gain'
    return (z,j,g),'accepted'
def run(name,target,interferers,templates,protected=None):
    mixed=target+sum(interferers)
    res=mixed.copy();events=[]
    for t,ev in templates:
        out,status=propose(res,t,ev,protected)
        events.append(status)
        if out is not None:res,j,g=out
    # Test source truth used only after selection, not by propose.
    before=mixed[2]-target[2];after=res[2]-target[2]
    gain=float(np.dot(res[2],target[2])/np.dot(target[2],target[2]))
    return dict(name=name,events=events,test_error_reduction_db=improvement(before,after),
                test_target_projection_gain=gain,unchanged=bool(np.array_equal(mixed,res)),
                residual_error_rms=rms(after))
s=norm(vec());n=norm(vec());n2=norm(vec());wrong=norm(vec())
rows=[
 run('aligned_3x',s,[3*lag(n,4)],[(n,True)]),
 run('two_nuisances',s,[2*lag(n,3),1.5*lag(n2,-2)],[(n,True),(n2,True)]),
 run('wrong_template',s,[3*lag(n,4)],[(wrong,True)]),
 run('missing_calibration',s,[3*lag(n,4)],[(n,False)]),
 run('drifting_gain',s,[np.array([3,1.0,2])[:,None]*lag(n,4)],[(n,True)]),
 run('over_gain',s,[8*lag(n,4)],[(n,True)]),
 run('target_confounded_protected',s,[.3*n],[(s,True)],protected=s),
 run('target_mislabelled_no_protection',s,[.3*n],[(s,True)]),
]
# Extra control: no actual noise (abstain on unrelated template).
rows.append(run('target_only',s,[],[(wrong,True)]))
assert rows[0]['test_error_reduction_db']>10
assert rows[1]['test_error_reduction_db']>10
assert all(rows[i]['unchanged'] for i in [2,3,4,5,6,8])
assert rows[7]['test_error_reduction_db']<0 and rows[7]['test_target_projection_gain']<.3
print(json.dumps(dict(scenarios=len(rows),assertion_statements=4,rows=rows,
    boundary='Independent abstract 3-block vectors, known template calibration flags; no audio, ASR, localization or device'),indent=2,allow_nan=False))
