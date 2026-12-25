"""Research-only source count evidence; no identity, location, or audio output retention."""
import argparse, hashlib, importlib.util, itertools, json, pathlib, subprocess, time
import numpy as np
P=pathlib.Path(__file__).resolve().parents[1]/'overlap-links'/'evaluate.py'
spec=importlib.util.spec_from_file_location('overlap_links',P);L=importlib.util.module_from_spec(spec);spec.loader.exec_module(L)
RATE=L.RATE; WIN=L.WIN; HOP=L.HOP; N=WIN+HOP; SEED=161951
NOISE_SHA='27f96eb4677dda993d66dc7b01f5fde99f76c0828e2484c265c198e71545c40f'
# Predeclared grid. Selection uses dev only, requires zero dev false positives.
GRID=list(itertools.product((.1,.2,.3),(.2,.4,.6),(.3,.5,.7)))
def evidence(mix,out):
    if mix.shape!=(WIN,) or out.shape!=(2,WIN) or not np.isfinite(mix).all() or not np.isfinite(out).all():raise ValueError('invalid shape/data')
    if L.rms(mix)<1e-5:return None
    x=out.astype('float64').T; m=mix.astype('float64');g=x.T@x;diag=float(np.trace(g))/2
    if diag<1e-12 or np.linalg.cond(g)>1000:return None
    w=np.linalg.solve(g+np.eye(2)*diag*1e-4,x.T@m);z=(x*w).T
    ratio=min(L.rms(a) for a in z)/L.rms(m)
    residual=L.rms(m-z.sum(0))/L.rms(m)
    corr=L.corr(z[0],z[1])
    return (float(ratio),float(residual),float(corr))
def accept(f,t):return f is not None and f[0]>=t[0] and f[1]<=t[1] and f[2]<=t[2]
def accepted(row,t):return row['baseline'] and all(accept(f,t) for f in row['evidence'])
def choose_rule(rows):
    eligible=[]
    for t in GRID:
        if any(accepted(r,t) for r in rows if not r['positive']):continue
        hits=sum(accepted(r,t) for r in rows if r['positive'])
        if hits:eligible.append((hits,t))
    return max(eligible,key=lambda x:(x[0],x[1][0],-x[1][1],-x[1][2]))[1] if eligible else None

def select(table):
    prior,ex=L.select(table);cut_hash={hashlib.sha256(x[:6*RATE].tobytes()).digest() for x in prior}
    labels=np.asarray(table['speaker_id'].to_pylist());groups=np.unique(labels);rng=np.random.default_rng(SEED);groups=rng.permutation(groups)
    # Independent development and holdout groups, one new source in each group.
    out=[];used=set(cut_hash)
    for lab in groups:
        for i in rng.permutation(np.flatnonzero(labels==lab)):
            x=L.pcm(table['audio'][int(i)].as_py()['bytes']);h=hashlib.sha256(x[:6*RATE].tobytes()).digest()
            if len(x)<6*RATE or h in used or L.rms(x[:N])<1e-5 or not np.isfinite(x).all():continue
            # Existing previous selection disjoint by decoded first-six-second hash.
            used.add(h);out.append(x[:N].copy());break
    if len(out)!=10:raise ValueError('not enough distinct group fixtures')
    return out[:4],out[4:]
def run(a):
    import pyarrow.parquet as pq,onnxruntime as ort
    if L.sha(a.parquet)!=L.DATA_SHA or L.sha(a.model)!=L.MODEL_SHA or L.sha(a.noise)!=NOISE_SHA:raise ValueError('hash mismatch')
    dev,hold=select(pq.read_table(a.parquet,columns=['speaker_id','audio']))
    noise=L.pcm(a.noise.read_bytes());opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1;ses=ort.InferenceSession(str(a.model),opt,providers=['CPUExecutionProvider'])
    def infer(x):
        t=time.monotonic();o=ses.run(None,{'mixture':x[None].astype('float32')})[0];elapsed=time.monotonic()-t
        if o.ndim!=3 or o.shape[:2]!=(1,2) or o.shape[2]<len(x) or not np.isfinite(o).all():raise ValueError('separator output')
        return o[0,:,:len(x)].copy(),elapsed
    def probe(sources,noise_start):
        rows=[]
        for pair,(x,y) in enumerate(zip(sources[::2],sources[1::2])):
            x=x*.03/L.rms(x);y=y*.03/L.rms(y);n=noise[(noise_start+pair*5)*RATE:(noise_start+pair*5)*RATE+N];n=n*.03/L.rms(n)
            for name,m,positive in [('equal',x+y,True),('weak_minus12db',x+y*10**(-12/20),True),('single',x,False),('noise_only',n,False),('silence',np.zeros_like(x),False)]:
                m=m*min(1.,.9/max(float(np.max(np.abs(m))),1e-8))
                u,t=infer(m[:WIN]);v,s=infer(m[HOP:]);f=[evidence(m[:WIN],u),evidence(m[HOP:],v)];base=L.link(u[:,HOP:],v[:,:HOP],m[HOP:WIN]) is not None
                rows.append({'pair':pair+1,'condition':name,'positive':positive,'baseline':base,'evidence':f,'separator_seconds':t+s})
            print('pair',pair+1,flush=True)
        return rows
    d=probe(dev,0);rule=choose_rule(d);h=probe(hold,20)
    def summaries(rows):
        return {k:{'count':len(rr),'baseline':sum(r['baseline'] for r in rr),'gated':sum(accepted(r,rule) for r in rr) if rule else 0} for k in sorted({r['condition'] for r in rows}) if (rr:=[r for r in rows if r['condition']==k])}
    return {'source':'Zeroth normal read speech CC BY4, anonymous group-disjoint dev/holdout; first 4.5s; mixtures only in memory; PD faucet noise','dataset_sha256':L.DATA_SHA,'model_sha256':L.MODEL_SHA,'noise_sha256':NOISE_SHA,'seed':SEED,'dev_group_count':4,'holdout_group_count':6,'group_overlap':0,'prior_overlap_link_source_hash_overlap':0,'rule':rule,'rule_semantics':'minimum calibrated contribution RMS relative to mixture; maximum relative reconstruction residual; maximum absolute inter-output correlation; all across both windows; not source count probability. Dev zero false positives required; if no positive-coverage rule abstain all.','dev':d,'heldout':h,'dev_summary':summaries(d),'heldout_summary':summaries(h),'runtime':ort.__version__,'numpy':np.__version__}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=pathlib.Path,required=True);p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--noise',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();a.output.write_text(json.dumps(run(a),indent=2,sort_keys=True)+'\n')
