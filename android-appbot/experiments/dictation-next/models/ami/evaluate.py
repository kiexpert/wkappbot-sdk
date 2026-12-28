import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
"""Public AMI manual word activity proxy; no identity, transcription or waveform separation."""
from pathlib import Path
import sys,os, json,itertools,hashlib,time,resource
import numpy as np
ami=Path(__file__).resolve().parent
from benchmark import Api,Config,M,SHA,FS,LIB,byref,sizeof,c_void_p,c_float,POINTER
import score as phase
phase.ROOT=ami/'cache'
phase.ann.__globals__['ROOT']=ami/'cache'
def metric(y,h):
    nref=y.sum(1);npred=h.sum(1)
    match=(y&h).sum(1)
    # h includes all eight slots, four remaining columns correspond unmatched slots
    err=(np.maximum(nref,npred)-match).sum()
    return dict(**phase.counts(y,h),miss=int(np.maximum(nref-npred,0).sum()),false_alarm=int(np.maximum(npred-nref,0).sum()),confusion=int((np.minimum(nref,npred)-match).sum()),der_proxy=float(err/max(1,nref.sum())),exact_frame=float((y==h).all(1).mean()),overlap=phase.counts(y[nref>1],h[nref>1]))
def aligned(y,h):
    sim=y.astype(int).T@h.astype(int)
    p=max(itertools.permutations(range(8),4),key=lambda p:sum(sim[i,k] for i,k in enumerate(p)))
    p=list(p)+[k for k in range(8) if k not in p]
    yy=np.pad(y,((0,0),(0,4))); hh=h[:,p]
    out=metric(yy,hh)
    out.update(per_reference_recall=((yy&hh).sum(0)[:4]/np.maximum(1,y.sum(0))).tolist(),used_slots=int((h.sum(0)>0).sum()))
    return out
def run(api,m,x):
    s=c_void_p(); api.check(api.stream_open(m,byref(s)));times=[];first=None
    try:
        for b in range(0,len(x),5120):
            z=np.ascontiguousarray(x[b:b+5120],dtype=np.float32);t=time.perf_counter()
            api.check(api.stream_push_f32(s,z.ctypes.data_as(POINTER(c_float)),len(z),FS))
            times.append(time.perf_counter()-t)
            if first is None and api.frame_count(s)>0:first=(b+len(z))/FS
        t=time.perf_counter();api.check(api.stream_finish(s));elapsed=sum(times)+time.perf_counter()-t
        n=api.frame_count(s);assert api.frame_probs_start(s)==0
        p=np.zeros((n,8),np.float32);api.check(api.frame_probs(s,p.ctypes.data_as(POINTER(c_float)),p.size))
        assert np.isfinite(p).all() and p.min()>=0 and p.max()<=1.000001
        return p,dict(RTF=elapsed/(len(x)/FS),rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,first_input_s=first,p95_push_ms=float(np.percentile(times,95)*1000))
    finally:api.stream_close(s)
def main():
    assert hashlib.sha256(M.read_bytes()).hexdigest()==SHA
    a=Api(); cfg=Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',0,0,-1,0,0,0);m=c_void_p();a.check(a.create(byref(cfg),byref(m)))
    assert a.num_speakers(m)==8 and abs(a.seconds_per_frame(m)-.01)<1e-7
    meta=json.loads((ami/'inputs.json').read_text());y=phase.ann()
    out=[]
    try:
        for k,(start,end) in enumerate(meta['test'],4):
            channels=[]
            for e in meta['entries']:
                if e['span']==k:
                    raw=(ami/'cache'/f"span{k}-ch{e['ch']}.pcm").read_bytes();assert hashlib.sha256(raw).hexdigest()==e['sha256'];channels.append(np.frombuffer(raw,dtype='<i2').astype(np.float32)/32768)
            ref=y[start*5:end*5]
            for name,x in [('channel1',channels[0]),('mean_stereo',(channels[0]+channels[1])*.5)]:
                p,perf=run(a,m,x);N=len(ref)*20
                q=np.pad(p[:N],((0,max(0,N-len(p))),(0,0))).reshape(-1,20,8)
                # threshold fixed .5; majority of 10ms frames in each 200ms reference bin
                h=(q>=.5).sum(1)>=10
                row=dict(span=[start,end],mode=name,n_native_frames=len(p),**perf,**aligned(ref,h))
                out.append(row);print(row,flush=True)
                Path('results.json').write_text(json.dumps(out,indent=2))
    finally:a.destroy(m)
if __name__=='__main__':main()
