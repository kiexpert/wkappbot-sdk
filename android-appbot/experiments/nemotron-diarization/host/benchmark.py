"""Official NVIDIA C-ABI Q8 anonymous diarization on public clip fixtures."""
import sys
if __name__ == '__main__' and not (len(sys.argv) in (2,3) and sys.argv[1]=='--run' and (len(sys.argv)==2 or sys.argv[2] in ('default','mid','ultra'))):
    print('Usage: python benchmark.py --run [default|mid|ultra]')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
from ctypes import *
from pathlib import Path
import sys
import numpy as np,subprocess,hashlib,time,resource,json,itertools
P=Path('/tmp/nemotron-cpu')
M=P/'nemotron-q8.gguf'
SHA='08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1'
LIB=P/'nemo-speech-0.3.1-linux-x86_64-cpu/lib/libnemo_speech_asr_c.so'
FS=16000
class Config(Structure):
 _fields_=[('size',c_size_t),('model_path',c_char_p),('gpu',c_int32),('preset',c_char_p)]+[(k,c_int32) for k in ('chunk_frames','right_context_frames','left_context_frames','fifo_frames','spkcache_frames','update_period_frames')]
class Api:
 def __init__(self):
  self.lib=CDLL(str(LIB))
  for suffix,args,ret in [('create',[POINTER(Config),POINTER(c_void_p)],c_int),('destroy',[c_void_p],None),('num_speakers',[c_void_p],c_int32),('seconds_per_frame',[c_void_p],c_double),('stream_open',[c_void_p,POINTER(c_void_p)],c_int),('stream_push_f32',[c_void_p,POINTER(c_float),c_size_t,c_int32],c_int),('stream_finish',[c_void_p],c_int),('stream_close',[c_void_p],None),('frame_count',[c_void_p],c_int64),('frame_probs_start',[c_void_p],c_int64),('frame_probs',[c_void_p,POINTER(c_float),c_size_t],c_int)]:
   f=getattr(self.lib,'nemo_speech_diar_'+suffix);f.argtypes=args;f.restype=ret;setattr(self,suffix,f)
  self.lib.nemo_speech_asr_last_error.restype=c_char_p
 def check(self,x):
  if x:raise RuntimeError(f'{x}: {self.lib.nemo_speech_asr_last_error()}')
def clips():
 out=[];meta=[]
 for row in [44,124,225]:
  p=P/f'r{row}.flac';x=np.frombuffer(subprocess.check_output(['ffmpeg','-v','error','-i',str(p),'-f','f32le','-ac','1','-ar',str(FS),'-']),dtype='<f4').copy()
  x/=np.max(abs(x))+1e-9;x*=.45
  out.append(x);meta.append(dict(row=row,sha256=hashlib.sha256(p.read_bytes()).hexdigest(),samples=len(x)))
 return out,meta
def fixture(a,kind):
 # synthetic time arrangement, source-recording slot truth not confirmed person identity.
 if kind=='sequential': slots=[(0,0,2.8),(1,3.2,2.8),(2,6.4,2.8),(0,9.6,2.8)]; N=13*FS
 elif kind=='overlap': slots=[(0,0,3.),(1,2.,3.),(2,4.3,3.),(0,6.7,3.),(1,8.0,3.)]; N=12*FS
 else:return np.zeros(2*FS,dtype='float32'),np.zeros((3,2*FS),dtype='float32')
 x=np.zeros((3,N),dtype='float32')
 for i,s,d in slots:
  start=int(s*FS); l=min(int(d*FS),len(a[i]),N-start); x[i,start:start+l]+=a[i][:l]
 g=min(1,.8/(np.max(abs(x.sum(0)))+1e-9));x*=g
 return x.sum(0),x
def eval_probs(prob,ref,dt):
 N=prob.shape[0];truth=np.zeros((N,3),bool)
 # 30ms energy window centred at frame, threshold relative to source rms above noise
 for i in range(3):
  active=np.sqrt(np.mean(ref[i]**2));th=max(.004,active*.20)
  for j in range(N):
   ct=int((j+.5)*dt*FS);a=max(0,ct-240);b=min(ref.shape[1],ct+240)
   if b>a:truth[j,i]=np.sqrt(np.mean(ref[i,a:b]**2))>=th
 h=prob>=.5
 score=np.zeros((3,8),int)
 for i in range(3):
  for k in range(8):score[i,k]=np.sum(truth[:,i]&h[:,k])
 order=max(itertools.permutations(range(8),3),key=lambda p:sum(score[i,k] for i,k in enumerate(p)))
 tp=sum(score[i,k] for i,k in enumerate(order));rt=int(truth.sum());pt=int(h.sum())
 return dict(activity_threshold=.5,ref_energy_proxy_frames=rt,pred_active_slot_frames=pt,best_match_true_slot_frames=int(tp),precision=float(tp/max(pt,1)),recall=float(tp/max(rt,1)),unmatched_pred_slots_frames=pt-int(tp),unmatched_truth_recording_frames=rt-int(tp),peak_active_slots=int(h.sum(1).max()),overlap_proxy_frames=int(np.sum(truth.sum(1)>1)),pred_overlap_frames=int(np.sum(h.sum(1)>1)),true_overlap_frames=int(np.sum((truth.sum(1)>1)&(h.sum(1)>1))))
def run(api,model,a,kind):
 x,ref=fixture(a,kind);s=c_void_p();api.check(api.stream_open(model,byref(s)))
 dt=api.seconds_per_frame(model);num=api.num_speakers(model);assert num==8
 times=[];counts=[];first=None
 try:
  for b in range(0,len(x),5120): # 320ms host push
   chunk=np.ascontiguousarray(x[b:b+5120],dtype=np.float32)
   t=time.perf_counter();api.check(api.stream_push_f32(s,chunk.ctypes.data_as(POINTER(c_float)),len(chunk),FS));times.append((time.perf_counter()-t)*1000)
   n=api.frame_count(s);counts.append(int(n))
   if first is None and n>0:first=(b+len(chunk))/FS
  t=time.perf_counter();api.check(api.stream_finish(s));flush=(time.perf_counter()-t)*1000
  n=api.frame_count(s);start=api.frame_probs_start(s);assert start==0 and n>0
  probs=np.zeros((n,num),np.float32);api.check(api.frame_probs(s,probs.ctypes.data_as(POINTER(c_float)),probs.size))
  assert np.isfinite(probs).all() and probs.min()>=0 and probs.max()<=1.000001
  return dict(case=kind,seconds=len(x)/FS,frames=int(n),frame_seconds=dt,first_available_input_seconds=first,push_ms_p50=float(np.median(times)),push_ms_p95=float(np.percentile(times,95)),push_ms_max=max(times),push_total_ms=sum(times),flush_ms=flush,RTF=(sum(times)+flush)/1000/(len(x)/FS),rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,labels=eval_probs(probs,ref,dt),emitted_counts=counts)
 finally:api.stream_close(s)
if __name__=='__main__':
 assert hashlib.sha256(M.read_bytes()).hexdigest()==SHA
 mode=sys.argv[2] if len(sys.argv)>2 else 'default';ultra=mode=='ultra';mid=mode=='mid'
 a,meta=clips();api=Api();cfg=Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',3,1,-1,264,264,222) if ultra else Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',6,2,-1,264,264,222) if mid else Config(sizeof(Config),str(M).encode(),-1,b'v3-streaming',0,0,-1,0,0,0);m=c_void_p()
 t=time.perf_counter();api.check(api.create(byref(cfg),byref(m)));load_ms=(time.perf_counter()-t)*1000
 try:
  out=[]
  for kind in ['sequential','overlap','silence']:
   r=run(api,m,a,kind);out.append(r);print(r,flush=True)
  Path('benchmark_ultra.json' if ultra else 'benchmark_mid.json' if mid else 'benchmark_results.json').write_text(json.dumps(dict(runtime='NVIDIA NeMo-Speech.cpp v0.3.1 Linux x86_64 CPU',model_sha=SHA,model_size=M.stat().st_size,model_load_ms=load_ms,clips=meta,cases=out),indent=2))
 finally:api.destroy(m)
