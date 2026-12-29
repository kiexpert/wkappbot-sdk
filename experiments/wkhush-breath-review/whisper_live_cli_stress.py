"""Actual pinned WkHush CLI acoustic test on the same real whisper fixtures."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python whisper_live_cli_stress.py --cli FILE --data FILE --breath DIR --manifest FILE --prior-manifest FILE --out FILE');raise SystemExit(0)
import argparse,concurrent.futures,json,pathlib,subprocess,time
import numpy as np
from whisper_phase_stress import select,load_breath,fixture,match,CONDS,sha
def run(exe,x,mode):
 cmd=[str(exe),'--shorthand','--jsonl','--phase0','--stdin','--fast','--config','baseline_echo_off' if mode=='baseline' else 'lattice5_echo_on']
 if mode=='adaptive':cmd+=['--tempo-adapt']
 raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes();t=time.perf_counter()
 p=subprocess.run(cmd,input=raw,capture_output=True,check=True,timeout=15);wall=time.perf_counter()-t
 rows=[json.loads(q) for q in p.stdout.splitlines()]
 assert all(q['seq']==i for i,q in enumerate(rows)) and all(a['ts_ms']<=b['ts_ms'] for a,b in zip(rows,rows[1:]))
 ended=sum(q['status']=='ended' for q in rows)
 assert ended<=1 and (not ended or rows[-1]['status']=='ended')
 es=[q for q in rows if q['kind']=='syllable' and q['status']=='active']
 lex=sum(any(isinstance(q.get(k),str) and q[k].strip() for k in ['text','word','transcript','label']) for q in rows)
 return [q['ts_ms'] for q in es],[q.get('t0_ms',q['ts_ms']) if q.get('t0_ms',0)>0 else q['ts_ms'] for q in es],lex,wall,sha(p.stdout),len(rows),ended
def one(task):
 exe,m,x,bname,b=task;key=int(m['pcm_sha'][:12],16);ref={};out=[]
 for c in CONDS:
  y,ctrl,t0,rate=fixture(x,b,c,key);r=dict(id=m['id'],mode=m['mode'],condition=c,n_samples=len(y),arms={})
  for arm in ('baseline','lattice','adaptive'):
   e,t,lex,wall,h,nrows,ended=run(exe,y,arm);bg=run(exe,ctrl,arm)[0] if np.any(ctrl) else []
   if c=='clean':ref[arm]=[v-t0 for v in e if v>=t0]
   a=[(v-t0)*rate for v in e if v>=t0];rr=ref[arm];n=match(rr,a);eligible=[v for v in e if t0<=v<=t0+350];u=[v for v in eligible if all(abs(v-z)>30 for z in bg)]
   r['arms'][arm]=dict(events=len(e),pre=sum(v<t0 for v in e),control=len(bg),hit120=any(v<=t0+120 for v in eligible),hit350=bool(eligible),unique350=bool(u),delay_ms=min(eligible)-t0 if eligible else None,tzero120=any(t0<=v<=t0+120 for v in t),anchor_ref=len(rr),anchor_count=len(a),anchor_match=n,lexical_rows=lex,wall_s=wall,output_sha256=h,output_rows=nrows,ended=ended)
  out.append(r)
 return out
def main():
 p=argparse.ArgumentParser();p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--breath',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--prior-manifest',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=4);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 exe_hash=sha(a.cli.read_bytes());print('CLI SHA256',exe_hash,flush=True)
 if exe_hash!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned host CLI required')
 items=select(a.data,a.prior_manifest);breath=load_breath(a.breath,a.manifest);pool=[v for v in breath if 'InhaleToExhale' not in v[0]];tasks=[]
 for m,x in items:
  name,b=pool[int(m['pcm_sha'][:12],16)%len(pool)];tasks.append((a.cli,m,x,name,b))
 out=[]
 with concurrent.futures.ProcessPoolExecutor(max_workers=max(1,min(8,a.workers))) as ex:
  for i,rows in enumerate(ex.map(one,tasks,chunksize=1),1):
   out.extend(rows)
   if i%16==0 or i==len(tasks):print(i,'/',len(tasks),flush=True)
 summ={}
 for mode in ('whisper','normal'):
  summ[mode]={}
  for c in CONDS:
   q=[r for r in out if r['mode']==mode and r['condition']==c];summ[mode][c]={}
   for arm in ('baseline','lattice','adaptive'):
    v=[r['arms'][arm] for r in q];n=sum(r['anchor_count']+r['anchor_ref'] for r in v);d=[r['delay_ms'] for r in v if r['delay_ms'] is not None]
    summ[mode][c][arm]=dict(n=len(v),**{k:sum(r[k] for r in v) for k in ['events','pre','control','hit120','hit350','unique350','tzero120','lexical_rows','output_rows','ended']},anchor_f1=2*sum(r['anchor_match'] for r in v)/max(1,n),p95_ms=float(np.percentile(d,95)) if d else None)
   print(mode,c,[(k,v['hit350'],v['unique350'],v['n'],round(v['anchor_f1']*100,1)) for k,v in summ[mode][c].items()],flush=True)
 a.out.write_text(json.dumps(dict(binary_sha=exe_hash,rows=out,summary=summ,scope='Actual pinned WkHush C++ acoustic CLI. Audio timeline timestamps, not physical device latency; no lexical output claim. Digital clip entry and self-reference only.'),indent=2))
if __name__=='__main__':main()
