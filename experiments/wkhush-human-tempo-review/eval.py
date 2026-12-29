import sys
if len(sys.argv)==1:
    print("Usage: python eval.py --run (see README)"); sys.exit(0)
if sys.argv[1:] != ["--run"]: raise SystemExit("expected --run")
import json, pathlib, subprocess, time, hashlib
import numpy as np
import sys
root=pathlib.Path(__file__).resolve().parent
sys.path[:0]=[str(root.parent/"rank15-expansion"),str(root.parent/"rank15-dtw-native")]
import rank15_core as c
from native_batch import NativeBatch
D=pathlib.Path(__file__).parent
native=NativeBatch(D/'libdtw.so')
base=c.parse_can2((D/'can.bin').read_bytes()); ext=c.parse_exp_bin((D/'exp.bin').read_bytes())['rows']
assert len(base)==4770 and len(ext)==26370
banks={}
for name,rows in [('public',base),('expanded',base+ext)]:
 labels=np.array(sorted({r['spelling'] for r in rows}));ix={v:i for i,v in enumerate(labels)}
 banks[name]=(labels,np.array([ix[r['spelling']] for r in rows]),np.array([c.sampled(r['codes'],8) for r in rows],np.uint16),np.array([c.sampled(r['codes'],24) for r in rows],np.uint16))
def trim(raw):
 x=np.frombuffer(raw,dtype='<i2'); frame=160; n=len(x)//frame
 if n==0:return raw,0
 r=np.sqrt(np.mean(x[:n*frame].astype(float).reshape(n,frame)**2,axis=1)); threshold=max(8,np.percentile(r,95)*10**(-30/20)); active=np.flatnonzero(r>=threshold)
 if len(active)==0:return raw,0
 gaps=int(np.count_nonzero(np.diff(active)>12))+1
 lo=max(0,(active[0]-2)*frame);hi=min(len(x),(active[-1]+3)*frame)
 return x[lo:hi].tobytes(),gaps
def scores(bank,code,short):
 labels,ix,r8,r24=banks[bank]; q8=np.array(c.sampled(code,8),np.uint16); q24=np.array(c.sampled(code,24),np.uint16)
 if short:
  cr=np.full(len(labels),30000,np.int32);np.minimum.at(cr,ix,c.POPCOUNT[q8^r8].sum(1).astype(np.int32));cutoff=np.sort(cr)[min(23,len(labels)-1)];selected=cr<=cutoff
  if selected.sum()>40:return None,0
 else: selected=np.ones(len(labels),bool)
 mask=selected[ix];f=np.full(len(labels),30000,np.int32);t=time.perf_counter();np.minimum.at(f,ix[mask],native.dtw24_batch(q24,r24[mask]));elapsed=(time.perf_counter()-t)*1e3
 ordered=np.lexsort((labels,f));valid=ordered[f[ordered]<30000];ranked=[(str(labels[i]),int(f[i])) for i in valid]
 return ranked,elapsed
rows=[]
for p in sorted(D.glob('*.pcm')):
 raw=p.read_bytes(); label=p.stem
 for rate,flt in [('1',None),('1.5','atempo=1.5'),('3','atempo=1.5,atempo=2')]:
  audio=raw if not flt else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,timeout=10)
  trimmed,gaps=trim(audio)
  for mode,sample in [('raw',audio),('trim',trimmed)]:
   codes=c.sketch(sample); assert c.valid_sequence(codes), (label,rate,mode,len(codes))
   for b in banks:
    for short in [True,False]:
     ranked,ms=scores(b,codes,short);known=label in banks[b][0]
     if not ranked: row=dict(status='OVERFLOW',top1=None,top5=False,unique=False,strict=False)
     else:
      top1=ranked[0][0];unique=len(ranked)==1 or ranked[0][1]<ranked[1][1];cut=ranked[min(4,len(ranked)-1)][1];top5=label in [k for k,v in ranked if v<=cut]
      row=dict(status='CANDIDATE_ONLY',top1=top1,top5=top5,unique=unique,strict=(unique and top1==label),best=ranked[0][1])
     rows.append(dict(label=label,rate=rate,span=mode,bank=b,search='short' if short else 'full',known=bool(known),frames=len(codes),groups=gaps,ms=ms,**row))
(D/'results.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2));print('queries',len(rows))
for b in banks:
 for rate in ['1','1.5','3']:
  for mode in ['raw','trim']:
   for method in ['short','full']:
    rs=[r for r in rows if (r['bank'],r['rate'],r['span'],r['search'])==(b,rate,mode,method)]; k=[r for r in rs if r['known']];print(b,rate,mode,method,'known',len(k),'strict',sum(r['strict'] for r in k),'top5',sum(r['top5'] for r in k),'overflow',sum(r['status']=='OVERFLOW' for r in rs),'unknown-candidate',sum(not r['known'] and r['status']=='CANDIDATE_ONLY' for r in rs),'p95-ms',round(float(np.percentile([r['ms'] for r in rs],95)),2))
