"""Opt-in offline research benchmark; never called by product or CI."""
import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python coupled.py --run (from an isolated output directory)')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parent.parent / "host"))
from benchmark import *
from extended import get_audio,fixture,eval_extended
from recurrence import estimate
from instrument import instruments
def infer(api,m,x,ref):
    s=c_void_p();api.check(api.stream_open(m,byref(s)));dt=api.seconds_per_frame(m);times=[]
    try:
        for b in range(0,len(x),5120):
            c=np.ascontiguousarray(x[b:b+5120],dtype=np.float32);t=time.perf_counter()
            api.check(api.stream_push_f32(s,c.ctypes.data_as(POINTER(c_float)),len(c),FS));times.append((time.perf_counter()-t)*1000)
        t=time.perf_counter();api.check(api.stream_finish(s));flush=(time.perf_counter()-t)*1000
        N=api.frame_count(s);assert api.frame_probs_start(s)==0
        p=np.zeros((N,8),np.float32);api.check(api.frame_probs(s,p.ctypes.data_as(POINTER(c_float)),p.size));assert np.isfinite(p).all() and p.min()>=0 and p.max()<=1.000001
        metrics=eval_extended(p,ref,dt)
        metrics['unmatched_pred_activity_frames']=metrics['pred_active_slot_frames']-metrics['matched_activity_frames']
        metrics['unmatched_reference_activity_frames']=metrics['ref_energy_proxy_frames']-metrics['matched_activity_frames']
        active=np.zeros((N,len(ref)),bool)
        for i,r in enumerate(ref):
            threshold=max(1e-6,.25*np.sqrt(np.mean(r*r)))
            for j in range(N):
                c=int((j+.5)*dt*FS);lo=max(0,c-240);hi=min(len(r),c+240)
                if hi>lo:active[j,i]=np.sqrt(np.mean(r[lo:hi]**2))>=threshold
        metrics['no_ref_active_slot_frames']=int(np.sum((p>=.5)[~active.any(1)]))
        return dict(frames=int(N),duration=len(x)/FS,rtf=(sum(times)+flush)/1000/(len(x)/FS),p95_ms=float(np.percentile(times,95)),labels=metrics)
    finally:api.stream_close(s)
def mix(ref,music_db,seed,repeat=True):
    speech=ref.sum(0).astype(float)
    if music_db is None:return speech.astype(np.float32),ref.copy()
    z=instruments(len(speech),seed,repeat)
    z*=np.linalg.norm(speech)/max(np.linalg.norm(z),1e-20)*10**(music_db/20)
    y=speech+z;scale=.8/max(np.max(abs(y)),1e-20)
    return (y*scale).astype(np.float32),(ref*scale).astype(np.float32)
def evaluate(api,m,x,ref,tag):
    t=time.perf_counter();y,diag=estimate(x,min_score=.35,min_contrast=.25);mask_seconds=time.perf_counter()-t
    y=y.astype(np.float32)
    if not diag['accepted']:assert np.array_equal(y,x)
    raw=infer(api,m,x,ref)
    candidate=infer(api,m,y,ref) if diag['accepted'] else raw.copy()
    return dict(**tag,mask=diag,exact_bypass=bool(np.array_equal(y,x)),mask_seconds=mask_seconds,raw=raw,candidate=candidate)
def main():
    assert hashlib.sha256(M.read_bytes()).hexdigest()==SHA
    a,meta=get_audio();api=Api();cfg=Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',0,0,-1,0,0,0);m=c_void_p();api.check(api.create(byref(cfg),byref(m)))
    cases=[]
    try:
      for i,subset in enumerate((a[:4],a[4:])):
       for n in (2,4):
        _,ref=fixture(subset,n,False)
        for db in (None,3,10):
           x,r=mix(ref,db,711+i*11+n)
           q=evaluate(api,m,x,r,dict(partition='prior' if i==0 else 'holdout',recordings=n,music_db=db,kind='clean' if db is None else 'repeat'))
           cases.append(q);print(q['partition'],n,db,q['mask']['accepted'],round(q['raw']['labels']['recall'],3),round(q['candidate']['labels']['recall'],3),q['raw']['labels']['quiet_slot_recall'],q['candidate']['labels']['quiet_slot_recall'],flush=True)
           Path('result.json').write_text(json.dumps(dict(model_sha=SHA,clips=meta,cases=cases),indent=2))
      _,ref=fixture(a[4:],4,False);x,r=mix(ref,10,889,repeat=False)
      for kind,x,r in [('changing-melody',x,r),('music-only',instruments(len(x),923).astype(np.float32)*.5,np.zeros((0,len(x)),np.float32)),('silence',np.zeros(6*FS,np.float32),np.zeros((0,6*FS),np.float32))]:
        if kind=='music-only':x*=.8/np.max(abs(x))
        q=evaluate(api,m,x,r,dict(partition='negative',recordings=len(r),music_db=None,kind=kind))
        cases.append(q);print(kind,q['mask']['accepted'],q['raw']['labels']['pred_active_slot_frames'],q['candidate']['labels']['pred_active_slot_frames'],flush=True)
        Path('result.json').write_text(json.dumps(dict(model_sha=SHA,clips=meta,cases=cases),indent=2))
    finally:api.destroy(m)
if __name__=='__main__':main()
