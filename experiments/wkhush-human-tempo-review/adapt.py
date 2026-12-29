import sys
if len(sys.argv)==1:
    print("Usage: python adapt.py --run (see README)"); sys.exit(0)
if sys.argv[1:] != ["--run"]: raise SystemExit("expected --run")
import json,pathlib,subprocess,time
import numpy as np
import sys
root=pathlib.Path(__file__).resolve().parent
sys.path[:0]=[str(root.parent/"rank15-expansion"),str(root.parent/"rank15-dtw-native")]
import rank15_core as c
from native_batch import NativeBatch
D=pathlib.Path(__file__).parent;native=NativeBatch(D/'libdtw.so')
base=c.parse_can2((D/'can.bin').read_bytes())+c.parse_exp_bin((D/'exp.bin').read_bytes())['rows']
files=sorted(D.glob('*.pcm'))
def atempo(raw,rate):
 flt={1.0:'',1.25:'atempo=1.25',1.5:'atempo=1.5',2.0:'atempo=2',3.0:'atempo=1.5,atempo=2'}[rate]
 return raw if not flt else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,timeout=10)
# All variants of a recording form ONE source family; no claim of independent heldout speaker or utterance.
observed=[];queries=[]
for p in files:
 raw=p.read_bytes()
 for rate in [1.,1.25,1.5,2.,3.]:
  pcm=atempo(raw,rate);codes=c.sketch(pcm);assert c.valid_sequence(codes)
  row=dict(spelling=p.stem,codes=codes,rate=rate,source_family=p.stem,pcm_sha256=c.sha256(pcm),tag='CC-BY-SA-4.0-title-labeled-human-rate-transform',confirmed_hit=0)
  if rate in (1.,1.25,2.):observed.append(row)
  else:queries.append(row)
(D/'tagged-candidates.json').write_text(json.dumps(observed+queries,ensure_ascii=False,indent=2))
res=[]
for name,learned in [('base',[]),('enrolled1',[r for r in observed if r['rate']==1.]),('enrolled3',observed)]:
 rows=base+learned;labels=np.array(sorted({r['spelling'] for r in rows}));index={v:i for i,v in enumerate(labels)};ix=np.array([index[r['spelling']] for r in rows]);ref=np.array([c.sampled(r['codes'],24) for r in rows],np.uint16)
 for q in queries:
  q24=np.array(c.sampled(q['codes'],24),np.uint16); t=time.perf_counter();scores=native.dtw24_batch(q24,ref); f=np.full(len(labels),30000,np.int32);np.minimum.at(f,ix,scores);ms=(time.perf_counter()-t)*1e3;order=np.lexsort((labels,f));top=order[0];unique=f[order[0]]<f[order[1]];cut=f[order[4]];ans=q['spelling'];res.append(dict(arm=name,rate=q['rate'],expected=ans,actual=str(labels[top]),strict=bool(unique and labels[top]==ans),top5=bool(any(labels[j]==ans and f[j]<=cut for j in order[:min(len(order),int(np.sum(f<=cut)))])),ms=ms))
(D/'adapt-results.json').write_text(json.dumps(res,ensure_ascii=False,indent=2))
for name in ['base','enrolled1','enrolled3']:
 for rate in [1.5,3.]:
  rs=[r for r in res if (r['arm'],r['rate'])==(name,rate)];print(name,rate,len(rs),'strict',sum(r['strict'] for r in rs),'top5',sum(r['top5'] for r in rs),'p95',np.percentile([r['ms'] for r in rs],95))
