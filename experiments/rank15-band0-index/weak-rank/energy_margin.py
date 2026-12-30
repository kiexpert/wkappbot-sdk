#!/usr/bin/env python3
"""Read-only actual human rank-energy margin diagnostic. No audio redistribution."""
import argparse, hashlib, json, math, pathlib, subprocess, sys

HERE = pathlib.Path(__file__).resolve().parent
RATES = {'1':'anull', '1.5':'atempo=1.5', '3':'atempo=1.5,atempo=2'}
SITES = ('lead_1_2', 'weak_2_3', 'weak_3_4', 'weak_4_5', 'cut_5_6')

def digest(data):
    return hashlib.sha256(data).hexdigest()

def frame_evidence(raw, c):
    import numpy as np
    x = np.frombuffer(raw, dtype='<i2').astype(np.float64) / 32768
    frames = (len(x) - c.N) // c.HOP + 1
    step = (frames + c.MAX_CODES - 1) // c.MAX_CODES
    codes, gaps = [], []
    for f in range(0, frames, step):
        seg = x[f*c.HOP:f*c.HOP+c.N]
        if float(np.dot(seg, seg)) < c.POWER_FLOOR:
            continue
        spec = np.fft.rfft(seg*c.HANN)
        energy = spec.real*spec.real + spec.imag*spec.imag
        e = [float(energy[idx].sum()) for idx in c.BAND_BINS]
        order = sorted(range(8), key=lambda b:(-e[b], b))
        code = sum(b << (12-3*i) for i,b in enumerate(order[:5]))
        codes.append(code)
        # Power ratios, not amplitude. Exact zero-zero is a tie; positive-zero is infinite.
        gaps.append([10*math.log10(e[a]/e[b]) if e[b]>0 else (0.0 if e[a]==0 else math.inf)
                     for a,b in zip(order[:5], order[1:6])])
    return codes, np.asarray(gaps, dtype=np.float64)

def measure(g):
    import numpy as np
    n=len(g)
    return {'frames':n, 'positions':{name:{'exact_ties':int(np.count_nonzero(g[:,i]==0)),
            'within_db':{str(db):int(np.count_nonzero(g[:,i]<=db)) for db in (0.25,0.5,1,2,3)},
            'median_db':round(float(np.median(g[:,i])),6)} for i,name in enumerate(SITES)},
            'any_weak_gap_le_1db':int(np.count_nonzero((g[:,1:4]<=1).any(axis=1))),
            'all_weak_gaps_le_1db':int(np.count_nonzero((g[:,1:4]<=1).all(axis=1)))}

def main(root, rank_path, out):
    import numpy as np
    files = {'sources':root/'sources.json', 'observation':root/'human-observations.json', 'rank_core':rank_path}
    pins={k:digest(v.read_bytes()) for k,v in files.items()}
    expected={'sources':'beaff531845f17e2cef1a3041d77c0f1820046461e3d78305e717772e54e1746',
              'observation':'cf6044ca99b2f99f4a9a4d119fac50b829e51c2e70af6cc376cf6cdfb533a9fe',
              'rank_core':'b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'}
    if pins!=expected: raise ValueError('pinned input mismatch')
    sys.path.insert(0,str(rank_path.parent)); import rank15_core as c
    sources=json.loads(files['sources'].read_text()); rows=json.loads(files['observation'].read_text())
    old={(r['pageid'],r['rate']):r for r in rows}; ev={r:[] for r in RATES}; checks=0
    for x in sources:
        path=root/x['path']
        if digest(path.read_bytes())!=x['sha256']: raise ValueError('source mismatch')
        for rate,chain in RATES.items():
            raw=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(path),'-af',chain,
                    '-ar','16000','-ac','1','-f','s16le','pipe:1'],timeout=15)
            codes,g=frame_evidence(raw,c); ref=old[x['pageid'],rate]
            if digest(raw)!=ref['pcm_sha256'] or codes!=ref['codes'] or codes!=c.sketch(raw):
                raise ValueError('PCM/rank parity failure')
            ev[rate].append(g);checks+=1
    report={'scope':'25 actual CC0 human recordings, 24 source labels, three dependent rates; post-hoc diagnostic, not lexical score',
      'pins':pins,'pcm_and_rank_parity':checks,'original_recordings':len(sources),'labels':len({x['label'] for x in sources}),
      'rates':{k:measure(np.concatenate(v)) for k,v in ev.items()},'all':measure(np.concatenate([x for v in ev.values() for x in v])),
      'verified_hits':0,'production':False,'energy_policy':'original rank code unchanged; dB gaps not stored in token'}
    out.write_text(json.dumps(report,ensure_ascii=False,indent=2,allow_nan=False)+'\n');print(json.dumps(report,ensure_ascii=False))

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--human-root',type=pathlib.Path);p.add_argument('--rank-core',type=pathlib.Path);p.add_argument('--output',type=pathlib.Path)
    a=p.parse_args()
    if a.human_root and a.rank_core and a.output: main(a.human_root.resolve(),a.rank_core.resolve(),a.output)
    else: p.print_help()
