"""Untuned extra Korean speaker pair, different repeat period/geometry/quiet gain."""
import sys as _sys
if __name__ == "__main__":
 if "--run" not in _sys.argv[1:]:
  print("Review-only: explicit --run required; no work performed.")
  raise SystemExit(0)
 _sys.argv.remove("--run")
from benchmark import *
def main():
 meta=json.loads((ROOT/'heldout_meta.json').read_text());assert sha(ROOT/'ggml-tiny.bin')==MODEL_SHA
 for m in meta:assert sha(ROOT/f"{m['row']}.f32")==m['pcm_sha256']
 assert [m['speaker_id'] for m in meta]==[105,112]
 spec=dict(rows=[30,300],start=[.35,.9],gain_db=[0,-9],lag=[-3,5],duration=13.5,music_period_samples=21600,music_r_delay=1)
 n=round(spec['duration']*FS);refs=[]
 for m,start,db in zip(meta,spec['start'],spec['gain_db']):
  x=np.fromfile(ROOT/f"{m['row']}.f32",dtype='<f4').astype(np.float64);x-=x.mean();x=x/max(rms(x),1e-9)*.10*10**(db/20);z=np.zeros(n);i=round(start*FS);assert i+len(x)<=n;z[i:i+len(x)]=x;refs.append(z)
 # A different 1.35s loop, phase shifted in the mixture, no algorithm parameter changes.
 mleft=signal.resample_poly(music(int(np.ceil((n+21600)*8/9))),9,8)[4371:4371+n];mleft*=.16/rms(mleft);mr=.85*delay(mleft,1)
 speech=np.array([sum(refs),sum(delay(x,l) for x,l in zip(refs,spec['lag']))]);noise=np.array([mleft,mr]);mix=speech+noise;gain=min(1.,.9/max(np.max(np.abs(mix)),np.max(np.abs(speech)),np.max(np.abs(refs))));refs=np.array(refs)*gain;mix*=gain;speech*=gain
 t=time.perf_counter();res,diag=periodic_residual(mix);lags,bdiag=blind_lags(res);oracle=separate(res,spec['lag']);blind=separate(res,lags);assign,matrix=assignment(blind,refs);wall=time.perf_counter()-t
 m=Model(str(ROOT/'ggml-tiny.bin'),n_threads=2,language='ko',no_context=True,no_timestamps=True,temperature=0.,print_progress=False,print_realtime=False,print_timestamps=False,redirect_whispercpp_logs_to='/dev/null')
 def decode(x):
  t=time.perf_counter();z=''.join(s.text for s in m.transcribe(x.astype(np.float32))).strip();return z,time.perf_counter()-t
 btext,bdt=decode(mix[0]);rtext,rdt=decode(res[0]);nt,ndt=decode(speech[0]);out=dict(spec=spec,metadata=[{k:v for k,v in r.items() if k!='reference'} for r in meta],model_sha256=MODEL_SHA,period=diag,blind_lags=lags,blind_peak=bdiag,assign=assign,assignment_sisdr=matrix,music_SDR_before=sisdr(mix[0],speech[0]),music_SDR_after=sisdr(res[0],speech[0]),filter_wall_s=wall,shared_decode_wall_s={'raw':bdt,'recurrence':rdt,'nomusic':ndt},rows=[])
 for i,z in enumerate(refs):
  ref=meta[i]['reference'];id=assign.get(i);ct,ctm=decode(z);ot,otm=decode(oracle[i]);bt,btm=('',0.) if id is None else decode(blind[id]);candidate=np.zeros_like(z) if id is None else blind[id];_,cdiag=periodic_residual(np.array([z,delay(z,spec['lag'][i])]))
  out['rows'].append(dict(row=meta[i]['row'],speaker_id=meta[i]['speaker_id'],gain_db=spec['gain_db'][i],true_lag=spec['lag'][i],assigned_blind_lag=None if id is None else lags[id],raw=metrics(ref,btext),recurrence=metrics(ref,rtext),nomusic=metrics(ref,nt),clean=metrics(ref,ct),oracle=metrics(ref,ot),blind=metrics(ref,bt),si_sdr={'raw':sisdr(mix[0],z),'recurrence':sisdr(res[0],z),'oracle':sisdr(oracle[i],z),'blind':None if id is None else sisdr(candidate,z)},activity={'raw':activity(mix[0],z),'oracle':activity(oracle[i],z),'blind':activity(candidate,z)},clean_guard=cdiag,decode_wall_s={'clean':ctm,'oracle':otm,'blind':btm}));print(out['rows'][-1],flush=True)
 pathlib.Path('heldout_results.json').write_text(json.dumps(out,ensure_ascii=False,indent=2));print('period',diag,'blind',lags,'speech music SDR',out['music_SDR_before'],out['music_SDR_after'],flush=True)
if __name__=='__main__':main()
