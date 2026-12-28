"""Limits of anonymous 8-slot diarization on synthetic public-recording scenes."""
import sys
if __name__ == '__main__' and not (sys.argv[1:]==['--run']):
    print('Usage: python extended.py --run')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
from benchmark import *
from scipy.optimize import linear_sum_assignment
ROWS=[44,124,225,310,21,99,188,404]
def get_audio():
 a=[];meta=[]
 for row in ROWS:
  p=P/f'r{row}.flac';x=np.frombuffer(subprocess.check_output(['ffmpeg','-v','error','-i',str(p),'-f','f32le','-ac','1','-ar',str(FS),'-']),dtype='<f4').copy()
  x/=np.sqrt(np.mean(x*x))+1e-9;a.append(x);meta.append(dict(row=row,sha256=hashlib.sha256(p.read_bytes()).hexdigest(),samples=len(x)))
 return a,meta
def music(N):
 # Self-generated instrumental proxy, harmonic rhythm and plucked chord; no sampled music/no voice.
 t=np.arange(N)/FS;beat=np.floor(t*2).astype(int);p=t*2-beat;env=np.exp(-5*p)
 m=np.zeros_like(t)
 for j,f in enumerate([110.,165.,220.,330.,440.]):m+=np.sin(2*np.pi*(f+((beat//4)%3)*8)*t+.17*j)*env/(1+j*.4)
 m+=.25*np.sin(2*np.pi*60*t)*np.exp(-14*p)
 return m.astype(np.float32)/(np.sqrt(np.mean(m*m))+1e-12)
def fixture(a,n,mask):
 N=int((n*2.1+5)*FS) if n else 6*FS;r=np.zeros((n,N),np.float32)
 for i in range(n):
  s=int((.7+2.1*i)*FS);l=min(len(a[i]),3*FS,N-s);g=10**((-12 if i==1 else -3*(i%3))/20) # quiet slot2
  r[i,s:s+l]+=a[i][:l]*g
 # same public clip slot recurrence at end, different segment when available
 for i,s in [(0,(n*2.1+1)*FS),(1,(n*2.1+2.0)*FS)]:
  if i>=n:continue
  s=int(s);off=min(2*FS,max(0,len(a[i])-2*FS));l=min(2*FS,len(a[i])-off,N-s);r[i,s:s+l]+=a[i][off:off+l]*10**((-12 if i==1 else 0)/20)
 x=r.sum(0) if n else np.zeros(N,np.float32)
 if mask:
  z=music(N);x+=z*(np.sqrt(np.mean(x*x))*10**(3/20) if n else .2) # +3dB music/speech overall
 scale=.8/(np.max(abs(x))+1e-9);x=(x*scale).astype(np.float32);r*=scale
 return x,r
def eval_extended(Ps,ref,dt):
 T=len(Ps);n=len(ref);h=Ps>=.5;truth=np.zeros((T,n),bool)
 for i in range(n):
  # Relative energy threshold, avoids absolute level suppressing quiet reference.
  rms=np.sqrt(np.mean(ref[i]**2));threshold=max(1e-6,.25*rms)
  for j in range(T):
   c=int((j+.5)*dt*FS);lo=max(0,c-240);hi=min(ref.shape[1],c+240)
   if hi>lo:truth[j,i]=np.sqrt(np.mean(ref[i,lo:hi]**2))>=threshold
 score=np.array([[int(np.sum(truth[:,i]&h[:,k])) for k in range(8)] for i in range(n)])
 if n:
  rr,cc=linear_sum_assignment(score,maximize=True);matched=score[rr,cc]
  individual=[dict(recording=int(i),reference_frames=int(truth[:,i].sum()),matched_frames=int(score[i,k]),recall=float(score[i,k]/max(1,truth[:,i].sum()))) for i,k in zip(rr,cc)]
 else:matched=[];individual=[]
 tp=int(sum(matched));rt=int(truth.sum());pt=int(h.sum())
 return dict(ref_energy_proxy_frames=rt,pred_active_slot_frames=pt,matched_activity_frames=tp,precision=float(tp/max(pt,1)),recall=float(tp/max(rt,1)),quiet_slot_recall=individual[1]['recall'] if n>1 else None,individual=individual,ref_overlap_frames=int(np.sum(truth.sum(1)>1)),pred_overlap_frames=int(np.sum(h.sum(1)>1)),correct_overlap_frames=int(np.sum((truth.sum(1)>1)&(h.sum(1)>1))),peak_slots=int(np.max(h.sum(1))),used_slots=int(np.sum(h.any(0))))
def run_ext(api,m,a,n,mask):
 x,ref=fixture(a,n,mask);s=c_void_p();api.check(api.stream_open(m,byref(s)));dt=api.seconds_per_frame(m);times=[]
 try:
  for b in range(0,len(x),5120):
   c=np.ascontiguousarray(x[b:b+5120],dtype=np.float32);t=time.perf_counter();api.check(api.stream_push_f32(s,c.ctypes.data_as(POINTER(c_float)),len(c),FS));times.append((time.perf_counter()-t)*1000)
  t=time.perf_counter();api.check(api.stream_finish(s));flush=(time.perf_counter()-t)*1000
  N=api.frame_count(s);assert api.frame_probs_start(s)==0
  p=np.zeros((N,8),np.float32);api.check(api.frame_probs(s,p.ctypes.data_as(POINTER(c_float)),p.size));assert np.isfinite(p).all() and p.min()>=0 and p.max()<=1.000001
  return dict(recordings=n,music=mask,seconds=len(x)/FS,frames=int(N),rtf=(sum(times)+flush)/1000/(len(x)/FS),p95_ms=float(np.percentile(times,95)),rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,labels=eval_extended(p,ref,dt))
 finally:api.stream_close(s)
if __name__=='__main__':
 assert hashlib.sha256(M.read_bytes()).hexdigest()==SHA
 a,meta=get_audio();api=Api();cfg=Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',0,0,-1,0,0,0);m=c_void_p();api.check(api.create(byref(cfg),byref(m)))
 try:
  results=[]
  for n,mask in [(4,False),(4,True),(8,False),(8,True),(0,True),(0,False)]:
   r=run_ext(api,m,a,n,mask);results.append(r);print(n,mask,'rtf',round(r['rtf'],3),'p95',round(r['p95_ms']),'labels',r['labels'],flush=True)
  Path('extended_results.json').write_text(json.dumps(dict(clips=meta,model_sha=SHA,geometry='v3-streaming default',cases=results),indent=2))
 finally:api.destroy(m)
