"""Independent VAD per separated candidate; diagnostic on previous group-disjoint fixtures."""
import argparse, importlib.util, itertools, json, pathlib, time
import numpy as np
P=pathlib.Path(__file__).resolve().parents[1]/'source-count-review'/'evaluate.py'
spec=importlib.util.spec_from_file_location('count_review',P);C=importlib.util.module_from_spec(spec);spec.loader.exec_module(C);L=C.L
VAD_SHA='4cbf549b8326f60f80f2536d9eefeb450a9abe83365a098031c89719f1be17d2'
PROBS=(.35,.5,.65);GRID=list(itertools.product(PROBS,(.05,.1,.2),(3,5,8)))
FIXED=(.5,.1,5)

def calibrated(mix,out):
    target=L.rms(mix);prerms=L.rms(out.sum(0));rss=float(np.sqrt(sum(L.rms(z)**2 for z in out)));peak=float(np.max(abs(out)))
    if target==0 or peak==0:return np.zeros_like(out)
    return (out.astype('float64')*min(target/max(prerms,.1*rss,1e-20),.98/peak)).astype('float32')
def summarize(a,b):
    if a.shape!=b.shape or a.ndim!=1 or not len(a) or not all(np.isfinite(x).all() for x in (a,b)):raise ValueError('VAD shape/data')
    if min(a.min(),b.min())<0 or max(a.max(),b.max())>1:raise ValueError('VAD range')
    res={}
    for p in PROBS:
        m=(a>=p)&(b>=p);run=longest=0
        for v in m:
            run=run+1 if v else 0;longest=max(run,longest)
        res[str(p)]={'frames':int(len(m)),'joint':int(m.sum()),'longest':longest,'output_active':[int((a>=p).sum()),int((b>=p).sum())]}
    return res
def accept(row,t):
    p,r,n=t
    return row['baseline'] and all(v[str(p)]['joint']/v[str(p)]['frames']>=r and v[str(p)]['longest']>=n for v in row['vad'])
def choose(dev):
    eligible=[]
    for t in GRID:
        if any(accept(r,t) for r in dev if not r['positive']):continue
        h=sum(accept(r,t) for r in dev if r['positive'])
        if h:eligible.append((h,t))
    return max(eligible,key=lambda v:(v[0],v[1]))[1] if eligible else None

def run(args):
    import pyarrow.parquet as pq,onnxruntime as ort
    if L.sha(args.parquet)!=L.DATA_SHA or L.sha(args.model)!=L.MODEL_SHA or L.sha(args.noise)!=C.NOISE_SHA or L.sha(args.vad)!=VAD_SHA:raise ValueError('hash mismatch')
    dev,hold=C.select(pq.read_table(args.parquet,columns=['speaker_id','audio']));noise=L.pcm(args.noise.read_bytes())
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1
    sep=ort.InferenceSession(str(args.model),opt,providers=['CPUExecutionProvider']);vo=ort.SessionOptions();vo.intra_op_num_threads=1;vo.inter_op_num_threads=1
    vad=ort.InferenceSession(str(args.vad),vo,providers=['CPUExecutionProvider'])
    def infer(x):
        t=time.monotonic();o=sep.run(None,{'mixture':x[None].astype('float32')})[0];elapsed=time.monotonic()-t
        if o.ndim!=3 or o.shape[:2]!=(1,2) or o.shape[2]<len(x) or not np.isfinite(o).all():raise ValueError('separator output')
        return o[0,:,:len(x)].copy(),elapsed
    def speech(x):
        # Same 512-sample/64-context encoder batch as pinned faster-whisper v1.2.1.
        a=x[:len(x)//512*512].reshape(-1,512);ctx=np.zeros((len(a),64),dtype='float32');ctx[1:]=a[:-1,-64:];inp=np.concatenate((ctx,a),axis=1).astype('float32')
        h=np.zeros((1,1,128),dtype='float32');c=h.copy();out,*_=vad.run(None,{'input':inp,'h':h,'c':c});return out.flatten()
    def probe(sources,start):
        rows=[]
        for pair,(x,y) in enumerate(zip(sources[::2],sources[1::2])):
            x=x*.03/L.rms(x);y=y*.03/L.rms(y);n=noise[(start+pair*5)*L.RATE:(start+pair*5)*L.RATE+C.N];n=n*.03/L.rms(n)
            for name,m,positive in [('equal',x+y,True),('weak_minus12db',x+y*10**(-12/20),True),('single',x,False),('noise_only',n,False),('silence',np.zeros_like(x),False)]:
                m=m*min(1.,.9/max(float(np.max(abs(m))),1e-8));u,t=infer(m[:L.WIN]);v,s=infer(m[L.HOP:]);base=L.link(u[:,L.HOP:],v[:,:L.HOP],m[L.HOP:L.WIN]) is not None
                begin=time.monotonic();ev=[]
                for z,part in [(u,m[:L.WIN]),(v,m[L.HOP:])]:
                    q=calibrated(part,z);ev.append(summarize(speech(q[0]),speech(q[1])))
                rows.append({'pair':pair+1,'condition':name,'positive':positive,'baseline':base,'vad':ev,'separator_seconds':t+s,'vad_seconds':time.monotonic()-begin})
            print('pair',pair+1,flush=True)
        return rows
    d=probe(dev,0);rule=choose(d);h=probe(hold,20)
    def summary(rows):
        return {k:{'count':len(rr),'baseline':sum(r['baseline'] for r in rr),'fixed_gate':sum(accept(r,FIXED) for r in rr),'dev_rule_gate':sum(accept(r,rule) for r in rr) if rule else 0} for k in sorted({r['condition'] for r in rows}) if (rr:=[r for r in rows if r['condition']==k])}
    return {'scope':'same previous source-count holdout reused for diagnostic, not fresh independent study; no model tuning, no source existence proof','source_count_prior_report_sha256':'c9fbc9a392fbba93fa93b87d429e5485a4f830afcc118203e5feabbb6a1fc432','dataset_sha256':L.DATA_SHA,'model_sha256':L.MODEL_SHA,'noise_sha256':C.NOISE_SHA,'vad_sha256':VAD_SHA,'fixed_rule':FIXED,'dev_selected_rule':rule,'dev':d,'heldout':h,'dev_summary':summary(d),'heldout_summary':summary(h),'onnxruntime':ort.__version__,'numpy':np.__version__,'vad_frame_ms':32,'vad_frames_per_window':L.WIN//512}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=pathlib.Path,required=True);p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--noise',type=pathlib.Path,required=True);p.add_argument('--vad',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();a.output.write_text(json.dumps(run(a),indent=2,sort_keys=True)+'\n')
