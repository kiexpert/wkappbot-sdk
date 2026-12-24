"""Independent synthetic geometry only: a known device-relative sound can estimate delay bias.
No audio, sensor, device access, or production filtering. Known geometry is an assumption.
"""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python anchor_bias.py --run (scratch only; synthetic geometry)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

import numpy as np, json
import argparse
FS=16000; C=343.; B=.15
def delay(p):
    p=np.asarray(p)
    return (np.linalg.norm(p-np.array([-B/2,0]),axis=-1)-np.linalg.norm(p-np.array([B/2,0]),axis=-1))*FS/C
def run(seed=40442,n=300):
    rng=np.random.default_rng(seed)
    cases={}
    for label,motion_sd,association_proven in [('known_near',.004,True),('uncertain_near',.060,False),('wrong_anchor',.0,False)]:
        raw=[]; blind=[]; gated=[]; accepted=0
        for _ in range(n):
            bias=rng.uniform(-1.1,1.1)
            nominal=np.array([.035,.18])
            actual=np.tile(nominal,(35,1))+rng.normal(0,motion_sd,(35,2))
            if label=='wrong_anchor': actual+=np.array([.15,-.06])
            obs=delay(actual)+bias+rng.normal(0,.10,35)
            obs[rng.choice(35,4,replace=False)]+=rng.normal(0,3.,4)
            residual=obs-delay(nominal)
            est=np.median(residual)
            mad=np.median(abs(residual-est))
            # Independent geometry and association are needed; consistency alone cannot prove them.
            use=association_proven and mad < .30
            accepted+=use
            true=delay(rng.uniform([-.9,.3],[.9,2.],(20,2)))
            measured=true+bias+rng.normal(0,.10,20)
            raw.append(np.mean(abs(measured-true)))
            blind.append(np.mean(abs(measured-est-true)))
            gated.append(np.mean(abs(measured-(est if use else 0)-true)))
        cases[label]={'n':n,'accepted':int(accepted),'mae_raw':round(float(np.median(raw)),4),'mae_blind':round(float(np.median(blind)),4),'mae_gated':round(float(np.median(gated)),4)}
    return cases
if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', action='store_true')
    args=parser.parse_args()
    if args.run:
        print(json.dumps(run(),indent=2))
