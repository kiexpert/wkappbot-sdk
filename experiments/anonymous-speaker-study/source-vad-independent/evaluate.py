"""Frozen per-output VAD on a distinct public Korean corpus; no source IDs or audio output."""
import argparse,csv,hashlib,importlib.util,json,pathlib,tarfile,time
import numpy as np
P=pathlib.Path(__file__).resolve().parents[1]/'source-vad-review'/'evaluate.py'
spec=importlib.util.spec_from_file_location('vad_review',P);V=importlib.util.module_from_spec(spec);spec.loader.exec_module(V);L=V.L;C=V.C
ARCHIVE_SHA='3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184';TSV_SHA='cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'
NOISE_SHA='cce0ec794ef6acc376ded3052db5df3bcfb79024e2c5e49522c7c73a7fab159b';SEED='wk-fleurs-source-vad-holdout-1\0'

def select(tsv,archive):
    with tsv.open(encoding='utf-8') as f:rows=list(csv.reader(f,delimiter='\t',quoting=csv.QUOTE_NONE))
    def ordered(seed):return sorted(rows,key=lambda r:hashlib.sha256((seed+r[1]).encode()).digest())
    prior=set();
    for r in ordered('wk-fleurs-ko-pilot-v1\0'):
        prior.add(r[0])
        if len(prior)==8:break
    for r in ordered('wk-fleurs-kitchen-v1\0'):
        if r[0] in prior or not 4*L.RATE<=int(r[5])<=8*L.RATE or not ''.join(c for c in r[2] if c.isalnum()):continue
        prior.add(r[0])
        if len(prior)==12:break
    if len(prior)!=12:raise ValueError('prior selection')
    ids=set(prior);source=[];hashes=set()
    with tarfile.open(archive,'r:gz') as tar:
        files={pathlib.PurePosixPath(m.name).name:m for m in tar.getmembers() if m.isfile()}
        # Exclude exact prior audio even if an alias filename exists.
        for r in rows:
            if r[0] in prior and r[1] in files:
                data=tar.extractfile(files[r[1]]).read();hashes.add(hashlib.sha256(data).digest())
        for r in ordered(SEED):
            if r[0] in ids or int(r[5])<C.N or r[1] not in files:continue
            data=tar.extractfile(files[r[1]]).read();h=hashlib.sha256(data).digest()
            if h in hashes:continue
            x=L.pcm(data)
            if len(x)<C.N or not np.isfinite(x).all() or L.rms(x[:C.N])<1e-5:continue
            ids.add(r[0]);hashes.add(h);source.append(x[:C.N].copy())
            if len(source)==8:break
    if len(source)!=8:raise ValueError('insufficient distinct records')
    return source,len(prior)

def run(a):
    import onnxruntime as ort
    for p,h in ((a.tsv,TSV_SHA),(a.archive,ARCHIVE_SHA),(a.noise,NOISE_SHA),(a.model,L.MODEL_SHA),(a.vad,V.VAD_SHA)):
        if L.sha(p)!=h:raise ValueError('hash mismatch')
    sources,excluded=select(a.tsv,a.archive);noise=L.pcm(a.noise.read_bytes());opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1
    sep=ort.InferenceSession(str(a.model),opt,providers=['CPUExecutionProvider']);vo=ort.SessionOptions();vo.intra_op_num_threads=1;vo.inter_op_num_threads=1
    vad=ort.InferenceSession(str(a.vad),vo,providers=['CPUExecutionProvider'])
    def infer(x):
        t=time.monotonic();z=sep.run(None,{'mixture':x[None].astype('float32')})[0];elapsed=time.monotonic()-t
        if z.ndim!=3 or z.shape[:2]!=(1,2) or z.shape[2]<len(x) or not np.isfinite(z).all():raise ValueError('separator output')
        return z[0,:,:len(x)].copy(),elapsed
    def speech(x):
        a=x[:len(x)//512*512].reshape(-1,512);ctx=np.zeros((len(a),64),dtype='float32');ctx[1:]=a[:-1,-64:];inp=np.concatenate((ctx,a),axis=1).astype('float32');h=np.zeros((1,1,128),dtype='float32');out,*_=vad.run(None,{'input':inp,'h':h,'c':h.copy()});return out.flatten()
    rows=[]
    for pair,(x,y) in enumerate(zip(sources[::2],sources[1::2])):
        x=x*.03/L.rms(x);y=y*.03/L.rms(y);start=(pair*10+8)*L.RATE;n=noise[start:start+C.N];n=n*.03/L.rms(n)
        for name,m,positive in [('equal',x+y,True),('weak_minus12db',x+y*10**(-12/20),True),('weak_minus18db',x+y*10**(-18/20),True),('single',x,False),('noise_only',n,False),('silence',np.zeros_like(x),False)]:
            m=m*min(1.,.9/max(float(np.max(abs(m))),1e-8));u,t=infer(m[:L.WIN]);v,s=infer(m[L.HOP:]);base=L.link(u[:,L.HOP:],v[:,:L.HOP],m[L.HOP:L.WIN]) is not None
            begin=time.monotonic();ev=[]
            for z,part in [(u,m[:L.WIN]),(v,m[L.HOP:])]:
                q=V.calibrated(part,z);ev.append(V.summarize(speech(q[0]),speech(q[1])))
            r={'pair':pair+1,'condition':name,'positive':positive,'baseline':base,'vad':ev,'separator_seconds':t+s,'vad_seconds':time.monotonic()-begin};r['fixed_gate']=V.accept(r,V.FIXED);rows.append(r)
        print('pair',pair+1,flush=True)
    summary={k:{'count':len(rr),'baseline':sum(r['baseline'] for r in rr),'fixed_gate':sum(r['fixed_gate'] for r in rr)} for k in sorted({r['condition'] for r in rows}) if (rr:=[r for r in rows if r['condition']==k])}
    return {'scope':'independent corpus/recording selection, distinct sentence IDs; speaker group IDs unavailable, person-level disjointness not established; fixed rule no tuning','dataset':'Google FLEURS Korean test CC BY4.0','revision':'70bb2e84b976b7e960aa89f1c648e09c59f894dd','archive_sha256':ARCHIVE_SHA,'tsv_sha256':TSV_SHA,'noise_sha256':NOISE_SHA,'model_sha256':L.MODEL_SHA,'vad_sha256':V.VAD_SHA,'previous_vad_report_sha256':'6f409a05f42e480006d08ef011ebea6a4c563400a634ae76b96da9aeb0cd661b','seed':SEED[:-1]+' + NUL','excluded_sentence_ids':excluded,'selected_distinct_sentence_ids':8,'fixed_rule':V.FIXED,'rows':rows,'summary':summary,'onnxruntime':ort.__version__,'numpy':np.__version__}
if __name__=='__main__':
    p=argparse.ArgumentParser();
    for n in ('tsv','archive','noise','model','vad','output'):p.add_argument('--'+n,type=pathlib.Path,required=True)
    a=p.parse_args();a.output.write_text(json.dumps(run(a),indent=2,sort_keys=True)+'\n')
