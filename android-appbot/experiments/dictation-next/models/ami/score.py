import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
"""Anonymous calibrated direction activity proxy; no voice biometric or ASR."""
from fetch import *
from scipy import signal
GRID=np.arange(-5,5.01,.25)
def feature(i,meta):
 entries=[e for e in meta["entries"] if e["span"]==i];xs=[]
 for e in entries:
  raw=(ROOT/f"span{i}-ch{e['ch']}.pcm").read_bytes();assert sha(raw)==e["sha256"];xs.append(np.frombuffer(raw,dtype='<i2').astype(float)/32768)
 # Causal 200ms blocks; 512/256 Fourier windows, no padding outside block
 x=np.array(xs); n=x.shape[1]//3200;blocks=x[:,:n*3200].reshape(2,n,3200)
 w=np.hanning(512)
 t=np.lib.stride_tricks.sliding_window_view(blocks,512,axis=-1)[:,:,::256,:]
 F=np.fft.rfft(t*w,axis=-1);g=np.fft.rfftfreq(512,1/FS);g=(g>=500)&(g<=5000); f=np.fft.rfftfreq(512,1/FS)[g]
 L,R=F[0][:,:,g],F[1][:,:,g]
 p=np.angle(L*np.conj(R));e=np.sqrt(abs(L)*abs(R));den=e.sum((1,2))
 c=np.cos(p[None,:,:,:]-2*np.pi*GRID[:,None,None,None]*f[None,None,None,:]/FS)
 scores=(c*e[None]).sum((2,3))/np.maximum(den,1e-20)
 return dict(p=p,e=e,den=den,score=scores,energy=np.sqrt((blocks[0]**2).mean(1)),f=f)
def proxy(feat,lags):
 c=np.stack([np.cos(feat["p"]-2*np.pi*d*feat["f"][None,None,:]/FS) for d in lags])
 m=np.exp(4*(c-1));m=m/(m.sum(0)+.20)
 # Spatial masked magnitude relative to original; absolute amplitude available via rms.
 return ((m*feat["e"][None]).sum((2,3))/np.maximum(feat["den"],1e-20)).T
def counts(y,h):
 tp=int((y&h).sum());fp=int((~y&h).sum());fn=int((y&~h).sum())
 return dict(tp=tp,fp=fp,fn=fn,f1=2*tp/max(1,2*tp+fp+fn))
def score(y,h):
 result=counts(y,h);result["overlap"]=counts(y[y.sum(1)>=2],h[y.sum(1)>=2]);result["exact_frame"]=float((y==h).all(1).mean())
 # Time from annotated proxy onset to first predicted activity while interval active, censored misses.
 delays=[];miss=0;onsets=0
 for j in range(4):
  z=y[:,j];starts=np.where(z & ~np.r_[False,z[:-1]])[0]
  for a in starts:
   ends=np.where(~z[a:])[0];b=a+(ends[0] if len(ends) else len(z)-a)
   if b-a<2:continue
   onsets+=1;hits=np.where(h[a:b,j])[0]
   if len(hits):delays.append(float((hits[0]+1)*.2))
   else:miss+=1
 result["onsets"]=onsets;result["missed_onsets"]=miss;result["conditional_median_delay_s"]=float(np.median(delays)) if delays else None
 return result
def main():
 meta=json.loads(Path("inputs.json").read_text());labels=ann()
 features=[feature(i,meta) for i in range(6)]
 cal=[labels[a*5:b*5] for a,b in meta["calibration"]];lags=[]
 for j,(q,y) in enumerate(zip(features,cal)):
  solo=y[:,j]&(y.sum(1)==1);assert solo.sum()>10
  lag=GRID[np.argmax(q["score"][:,solo].mean(1))];lags.append(float(lag))
 # Direction collisions are explicit, no claiming these as independent speaker IDs.
 distinct=[all(abs(lags[j]-lags[k])>=.75 for k in range(4) if k!=j) for j in range(4)]
 all_y=np.concatenate(cal);all_e=np.concatenate([q["energy"] for q in features[:4]])
 # Calibration gate shared by both approaches, chosen on calibration only.
 candidates=np.unique(np.percentile(all_e,np.linspace(0,100,51)))
 def bal(y,p):return float((y&p).sum()/max(1,y.sum())+(~y&~p).sum()/max(1,(~y).sum()))
 gate=max(candidates,key=lambda v:bal(all_y.any(1),all_e>=v))
 all_p=np.concatenate([proxy(q,lags) for q in features[:4]]);threshold=[]
 for j in range(4):
  vv=np.linspace(.05,.65,61)
  threshold.append(float(max(vv,key=lambda v:bal(all_y[:,j],(all_p[:,j]>=v)&(all_e>=gate)))))
 out=dict(lags=lags,distinct=distinct,calibration_energy_gate=float(gate),activity_threshold=threshold,cases=[])
 for k,(a,b) in enumerate(meta["test"],4):
  q=features[k];y=labels[a*5:b*5];en=q["energy"]>=gate
  nearest=[np.argmin(abs(GRID-d)) for d in lags];win=np.argmax(q["score"][nearest],axis=0)
  raw=np.zeros_like(y);raw[np.arange(len(y)),win]=en
  p=proxy(q,lags);cand=np.zeros_like(y);smooth=np.zeros(4)
  for i,v in enumerate(p):
   smooth=.6*v+.4*smooth
   th=np.array(threshold)*np.where(cand[i-1] if i else np.zeros(4,bool),.85,1.)
   cand[i]=(smooth>=th)&en[i]&distinct
  item=dict(span=[a,b],reference_active_frames=y.sum(0).tolist(),reference_overlap_frames=int((y.sum(1)>=2).sum()),raw=score(y,raw),raw_collision_guard=score(y,raw&np.array(distinct)),candidate=score(y,cand))
  out["cases"].append(item); print(item)
 Path("phase_results.json").write_text(json.dumps(out,indent=2));print(out)
if __name__=="__main__":main()
