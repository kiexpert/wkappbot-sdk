"""Research-only neighboring-window anonymous output association; no identity or location."""
import argparse, hashlib, itertools, json, pathlib, subprocess, time
import numpy as np
RATE=16000; WIN=48000; HOP=24000; SEED=160949
DATA_SHA='2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502'
MODEL_SHA='22185d8e13bf5251c0eeab09e52099ac76c063cd9a5e5df1f5c242f535f6f151'

def sha(path):
    with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def rms(x):return float(np.sqrt(np.mean(np.square(x.astype(np.float64)))))
def corr(a,b):
    a=a.astype('float64')-float(a.mean());b=b.astype('float64')-float(b.mean())
    d=np.linalg.norm(a)*np.linalg.norm(b)
    return float(abs(a@b)/d) if d>1e-12 else 0.
def link(prior,current,mix_overlap):
    """Returns permutation for continuity only, None for ambiguous evidence."""
    if prior.shape!=current.shape or prior.shape!=(2,HOP) or mix_overlap.shape!=(HOP,):raise ValueError('overlap shape')
    if not all(np.isfinite(x).all() for x in (prior,current,mix_overlap)):raise ValueError('nonfinite')
    # Raw output scale may be arbitrary. Check within-window relative source activity;
    # never interpret absolute model amplitude as calibrated confidence.
    if rms(mix_overlap)<1e-5:return None
    for x in (prior,current):
        energies=[rms(z) for z in x]
        if min(energies)<.10*max(energies) or max(energies)<1e-8:return None
    M=np.array([[corr(a,b) for b in current] for a in prior]);a=(0,1);b=(1,0)
    means=lambda p:float(np.mean([M[i,p[i]] for i in range(2)]))
    best,other=(a,b) if means(a)>=means(b) else (b,a)
    if min(M[i,best[i]] for i in range(2))<.5 or means(best)-means(other)<.15:return None
    return best

def sisdr(s,y):
    s=s.astype('float64')-float(s.mean());y=y.astype('float64')-float(y.mean());p=s*(s@y)/max(s@s,1e-20);e=y-p
    return float(10*np.log10(max(p@p,1e-20)/max(e@e,1e-20)))
def oracle(ref,out):
    # Evaluation only, never passed into link().
    m=np.array([[sisdr(s,y) for y in out] for s in ref]);p=max(((0,1),(1,0)),key=lambda p:sum(m[i,p[i]] for i in range(2)))
    return p,[float(m[i,p[i]]) for i in range(2)]
def pcm(data):
    p=subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar',str(RATE),'-f','f32le','pipe:1'],input=data,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,check=True,timeout=30)
    return np.frombuffer(p.stdout,dtype='<f4')
def select(table):
    labels=np.asarray(table['speaker_id'].to_pylist());groups=np.unique(labels);np.random.default_rng(731).shuffle(groups)
    excluded=set()
    for si in (0,1):
        old=np.random.default_rng(982+si);fresh=np.random.default_rng(47020+si)
        for lab in groups[si*5:si*5+5]:
            allrows=np.flatnonzero(labels==lab);used=old.choice(allrows,12,replace=False);excluded.update(used);excluded.update(fresh.choice(np.setdiff1d(allrows,used),10,replace=False))
    # Recreate actual earlier overlap selection with its original exclusion universe.
    old=set();
    for j in (0,1):
        r=np.random.default_rng(982+j)
        for lab in groups[j*5:j*5+5]:old.update(r.choice(np.flatnonzero(labels==lab),12,replace=False))
    for seed in (20261225,24016):
        r=np.random.default_rng(seed);chosen=set()
        for lab in r.permutation(groups)[:8]:chosen.add(r.choice([i for i in np.flatnonzero(labels==lab) if i not in old]))
        old.update(chosen);excluded.update(chosen)
    r=np.random.default_rng(SEED);out=[];used={hashlib.sha256(table['audio'][int(i)].as_py()['bytes']).digest() for i in excluded}
    for lab in r.permutation(groups):
        for i in r.permutation([i for i in np.flatnonzero(labels==lab) if i not in excluded]):
            b=table['audio'][int(i)].as_py()['bytes'];h=hashlib.sha256(b).digest()
            if h in used:continue
            x=pcm(b)
            if len(x)<6*RATE or not np.isfinite(x).all() or rms(x)<1e-5:continue
            out.append(x[:6*RATE].copy());used.add(h);break
        if len(out)==8:break
    if len(out)!=8:raise ValueError('insufficient independent fixtures')
    return out,len(excluded)
def run(args):
    import pyarrow.parquet as pq,onnxruntime as ort
    if sha(args.parquet)!=DATA_SHA or sha(args.model)!=MODEL_SHA:raise ValueError('wrong input hash')
    assets,excluded=select(pq.read_table(args.parquet,columns=['speaker_id','audio']))
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1
    ses=ort.InferenceSession(str(args.model),opt,providers=['CPUExecutionProvider'])
    def infer(x):
        t=time.monotonic();y=ses.run(None,{'mixture':x[None].astype('float32')})[0];elapsed=time.monotonic()-t
        if y.ndim!=3 or y.shape[:2]!=(1,2) or y.shape[2]<len(x) or not np.isfinite(y).all():raise ValueError('invalid separator output')
        return y[0,:,:len(x)].copy(),elapsed
    rows=[];negative=[]
    for i in range(4):
        refs=np.stack([x*.03/rms(x) for x in assets[i*2:i*2+2]]);mix=refs.sum(0);g=min(1.,.9/max(abs(mix)));refs*=g;mix*=g
        wins=[]
        for off in range(0,3*HOP,HOP):
            y,t=infer(mix[off:off+WIN]);p,q=oracle(refs[:,off:off+WIN],y);wins.append((y,p,q,t))
        for j in (0,1):
            y,p,q,_=wins[j];z,p2,q2,_=wins[j+1];m=mix[(j+1)*HOP:(j+2)*HOP];candidate=link(y[:,HOP:],z[:,:HOP],m)
            # Reference permutation is only a scoring label. Weak separation invalidates even a matching label.
            expected=tuple(p2[p.index(k)] for k in (0,1));valid=min(q+q2)>0
            rows.append({'pair':i+1,'edge':j+1,'oracle_source_quality_positive':valid,'index_correct':expected==(0,1),'link_accepted':candidate is not None,'link_correct':candidate==expected if candidate is not None else None,'prior_min_si_sdr_db':min(q),'next_min_si_sdr_db':min(q2)})
        x=refs[0];a,t1=infer(x[:WIN]);b,t2=infer(x[HOP:HOP+WIN]);n=link(a[:,HOP:],b[:,:HOP],x[HOP:WIN]);negative.append({'pair':i+1,'accepted_two_output_link':n is not None,'separation_seconds':t1+t2})
        print('pair',i+1,flush=True)
        rows[-1]['three_window_separation_s']=sum(v[3] for v in wins)
    return {'scope':'anonymous in-session same-sample window linkage only; input recordings public Korean read speech; two-source mixes constructed in memory; no real runtime source existence, identity, direction, or ASR gain established','dataset_sha256':DATA_SHA,'dataset_revision':'1fe937899f828af822293d05e086200946088bdf','model_sha256':MODEL_SHA,'model_revision':'da50e0fa7789356790994bc898290134fef5d42d','onnxruntime':ort.__version__,'numpy':np.__version__,'seed':SEED,'excluded_prior_rows':excluded,'source_count':8,'window_seconds':3,'hop_seconds':1.5,'rows':rows,'single_source_controls':negative,'aggregate':{'edges':len(rows),'valid_reference_edges':sum(r['oracle_source_quality_positive'] for r in rows),'index_correct':sum(r['index_correct'] for r in rows),'link_accepted':sum(r['link_accepted'] for r in rows),'link_correct':sum(r['link_correct'] is True for r in rows),'link_accepted_and_quality_positive':sum(r['link_accepted'] and r['oracle_source_quality_positive'] for r in rows),'single_source_false_two_output_link':sum(r['accepted_two_output_link'] for r in negative)}}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=pathlib.Path,required=True);p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();a.output.write_text(json.dumps(run(a),indent=2,sort_keys=True)+'\n')
