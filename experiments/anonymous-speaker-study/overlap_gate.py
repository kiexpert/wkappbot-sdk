#!/usr/bin/env python3
"""Fixed public MIT ONNX overlap gate on anonymous mock-session controls.
Outputs aggregate counts only; no source separation or person recognition.
"""
import argparse,json,pathlib,subprocess,time,math
import numpy as np
import pyarrow.parquet as pq
import onnxruntime as ort
from evaluate import digest,decode,feats,EXPECTED,REV
from unknown_count import train,predict,match_anchor, evaluate_queries,mix,NOISE_SHA
MODEL_SHA='220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079'
ARCHIVE_SHA='24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488'
class Overlap:
 def __init__(self,path):
  assert digest(path)==MODEL_SHA
  ort.disable_telemetry_events()
  opts=ort.SessionOptions();opts.intra_op_num_threads=1;opts.inter_op_num_threads=1
  self.s=ort.InferenceSession(str(path),sess_options=opts,providers=['CPUExecutionProvider'])
  m=self.s.get_modelmeta().custom_metadata_map
  assert [int(m[k]) for k in ['sample_rate','window_size','num_classes','num_speakers','powerset_max_classes','receptive_field_size','receptive_field_shift']]==[16000,160000,7,3,2,991,270]
  self.input=self.s.get_inputs()[0].name;self.output=self.s.get_outputs()[0].name
  self.min_frames=math.ceil(.25*16000/270)
 def query(self,x):
  # 10s model windows with 5s hop. Use argmax 7 powerset class mapping
  # 0=silence,1..3=one active,4..6=two active. Require 250ms consecutive
  # two-active frames entirely inside original samples, ignoring padded edge.
  n=len(x);win=160000
  starts=list(range(0,max(1,n-win+1),80000))
  if n>win and starts[-1]+win<n:starts.append(n-win)
  max_run=0
  for start in starts:
   clip=x[start:start+win];actual=len(clip)
   data=np.pad(clip,(0,win-actual)).astype(np.float32)[None,None,:]
   y=self.s.run([self.output],{self.input:data})[0];assert y.shape[0]==1 and y.shape[-1]==7 and np.isfinite(y).all()
   valid=max(0,(actual-991)//270+1);over=np.argmax(y[0,:valid,:],axis=-1)>=4
   run=0
   for flag in over:
    run=run+1 if flag else 0;max_run=max(max_run,run)
  return max_run>=self.min_frames

def main():
 p=argparse.ArgumentParser();p.add_argument('--parquet',type=pathlib.Path,required=True);p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--noise',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
 assert digest(a.parquet)==EXPECTED and digest(a.noise)==NOISE_SHA
 gate=Overlap(a.model)
 table=pq.read_table(a.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels);assert len(groups)==10 and len(labels)==457
 rng=np.random.default_rng(731);rng.shuffle(groups)
 noise=subprocess.check_output(['ffmpeg','-v','error','-nostdin','-i',str(a.noise),'-t','60','-ar','16000','-ac','1','-f','s16le','pipe:1'])
 bus=np.frombuffer(noise,dtype='<i2').astype(float)/32768;assert len(bus)==960000
 sessions=[]
 for si in [0,1]:
  ss=np.random.default_rng(982+si);anchors=[];queries=[];at=[];qt=[]
  for ix,lab in enumerate(groups[si*5:si*5+5]):
   chosen=ss.choice(np.flatnonzero(labels==lab),12,replace=False)
   for k,row in enumerate(chosen):
    x=decode(table.column('audio')[int(row)].as_py()['bytes'],1)
    if k<6:anchors.append(feats(x)[1]);at.append(ix)
    else:queries.append(x);qt.append(ix)
  anchors=np.array(anchors);at=np.array(at);qt=np.array(qt)
  mu,sd,model,k,sil=train(anchors)
  mapping=match_anchor(at,model[0]) if model is not None else {}
  result={}
  for name in ['clean','bus_10db','bus_0db','overlap_equal_power']:
   old=[];new=[];flags=[];times=[]
   for i,plain in enumerate(queries):
    if name=='clean':x=plain
    elif name.startswith('bus'):
     start=int(ss.integers(0,len(bus)-len(plain)+1));x=mix(plain,bus[start:start+len(plain)],10 if name=='bus_10db' else 0)
    else:
     j=(i+6)%len(queries);assert qt[i]!=qt[j];x=mix(plain,queries[j],0)
    try:pred=predict(feats(x)[1],mu,sd,model)
    except ValueError:pred=-1
    t0=time.perf_counter_ns();flag=gate.query(x);times.append((time.perf_counter_ns()-t0)/1e6)
    old.append(pred);new.append(-1 if flag else pred);flags.append(flag)
   old=np.array(old);new=np.array(new)
   if name=='overlap_equal_power':
    def score(x):
     n=int(np.sum(x!=-1));return dict(n=len(x),accepted_single_label_on_overlap=n,abstained=len(x)-n)
   else:
    def score(x):return evaluate_queries(qt,x,mapping)
   result[name]={'detector_flagged':int(sum(flags)),'detector_median_ms':float(np.median(times)),'baseline':score(old),'gated':score(new)}
  sessions.append(result)
  anchors.fill(0);at.fill(0);qt.fill(0);mu.fill(0);sd.fill(0)
  if model is not None:
   for arr in model:arr.fill(0)
  for x in queries:x.fill(0)
  print('session',si+1,'completed',json.dumps(result),flush=True)
 out={}
 for name in sessions[0]:
  a1,b1=[s[name] for s in sessions]
  out[name]={'detector_flagged':a1['detector_flagged']+b1['detector_flagged'],'detector_ms_median_of_session_medians':float(np.median([a1['detector_median_ms'],b1['detector_median_ms']]))}
  for key in ['baseline','gated']:
   out[name][key]={k:a1[key][k]+b1[key][k] for k in a1[key]}
 out={'source_revision':REV,'data_sha256':EXPECTED,'noise_sha256':NOISE_SHA,'license':'MIT (CNRS 2022) ONNX package, Zeroth Korean CC BY4.0, bus preview CC0','model_sha256':MODEL_SHA,'model_archive_sha256':ARCHIVE_SHA,'ort_version':ort.__version__,'method':'Two disjoint 5-participant mock sessions, 30 anchors +30 heldout queries each. Existing fixed unknown-count cluster algorithm. Gate is 250ms consecutive model two-active argmax in fully real frames of 10s window 5s hop; no tuning, no waveform separation, no cross-session identity. Clean, paired equal-power overlap controls and additive bus interference (which may contain conversation). Same original 60 query utterances across conditions. All aggregate only.','results':out}
 a.output.write_text(json.dumps(out,indent=2)+'\n');print(json.dumps(out['results'],indent=2))
if __name__=='__main__':main()
