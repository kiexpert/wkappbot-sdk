"""Score the already frozen successful direction-discovery cases using exact Tiny."""
import sys as _sys
if __name__ == "__main__":
 if "--run" not in _sys.argv[1:]:
  print("Review-only: explicit --run required; no work performed.")
  raise SystemExit(0)
 _sys.argv.remove("--run")
from residual_peak import *
def main():
 assert sha(ROOT/'ggml-tiny.bin')==MODEL_SHA
 meta={m['row']:m for m in json.loads((ROOT/'meta.json').read_text())+json.loads((ROOT/'heldout_meta.json').read_text())}
 m=Model(str(ROOT/'ggml-tiny.bin'),n_threads=2,language='ko',no_context=True,no_timestamps=True,temperature=0.,print_progress=False,print_realtime=False,print_timestamps=False,redirect_whispercpp_logs_to='/dev/null')
 def decode(x):
  t=time.perf_counter();v=''.join(p.text for p in m.transcribe(np.asarray(x,np.float32))).strip();return v,time.perf_counter()-t
 results=[]
 for c in json.loads(pathlib.Path('residual_results.json').read_text()):
  if not c['add']:continue
  spec=c['spec'];mix,refs=fixture(spec['rows'],spec['start'],spec['gains_db'],spec['lags'],spec['music']);r,_=periodic_residual(mix)
  old=c['baseline'];new=c['candidate'];assert extend(r,old)[0]==new
  ys=separate(r,old);zs=separate(r,new);a,_=assignment(ys,refs);b,_=assignment(zs,refs)
  raw,raw_wall=decode(mix[0]);out=dict(name=c['name'],rows=[],raw_wall_s=raw_wall)
  for i,row in enumerate(spec['rows']):
   ref=meta[row]['reference'];x,xt=decode(ys[a[i]]) if i in a else ('',0.);y,yt=decode(zs[b[i]]) if i in b else ('',0.)
   clean,ct=decode(refs[i]) if i not in a else ('',0.)
   out['rows'].append(dict(row=row,gain_db=spec['gains_db'][i],baseline=metrics(ref,x),candidate=metrics(ref,y),raw=metrics(ref,raw),clean_weak=metrics(ref,clean) if i not in a else None,decode_wall_s=dict(baseline=xt,candidate=yt,clean_weak=ct)))
   print(c['name'],out['rows'][-1],flush=True)
  results.append(out);pathlib.Path('residual_asr_results.json').write_text(json.dumps(dict(model_sha256=MODEL_SHA,cases=results),indent=2))
if __name__=='__main__':main()
