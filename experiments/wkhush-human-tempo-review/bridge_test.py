import sys
if len(sys.argv)==1:
    print("Usage: python bridge_test.py /path/to/wkhush (see README)"); sys.exit(0)
import pathlib,json,subprocess,hashlib,sys,collections,time
import numpy as np
import sys
root=pathlib.Path(__file__).resolve().parent
sys.path[:0]=[str(root.parent/"rank15-expansion"),str(root.parent/"rank15-dtw-native")]
import rank15_core as c
from native_batch import NativeBatch
D=pathlib.Path(__file__).parent;BIN=sys.argv[1];native=NativeBatch(D/'libdtw.so'); files=sorted(D.glob('*.pcm'))
base=c.parse_can2((D/'can.bin').read_bytes())+c.parse_exp_bin((D/'exp.bin').read_bytes())['rows']
filters={1.:None,1.25:'atempo=1.25',1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}
# Research-only contract: accept a candidate span only if exactly one active syllable has a known t0.
# Preserve the leading 0/40/80ms in separate fixed arms; do not tune on the same records.
variants=[]
for p in files:
 for rate,flt in filters.items():
  raw=p.read_bytes(); pcm=raw if flt is None else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,timeout=10)
  for adapt in [False,True]:
   cmd=[BIN,'--shorthand','--jsonl','--phase0','--stdin','--fast']+(['--tempo-adapt'] if adapt else [])
   run=subprocess.run(cmd,input=pcm,capture_output=True,check=True,timeout=10);events=[json.loads(x) for x in run.stdout.splitlines()];active=[r for r in events if r['kind']=='syllable' and r['status']=='active'];t0=active[0].get('t0_ms') if len(active)==1 else None
   for pre in [0,40,80]:
    codes=[] if t0 is None or t0<=0 else c.sketch(pcm[max(0,int((t0-pre)*16))*2:]) if len(pcm)-max(0,int((t0-pre)*16))*2>=1024 else []
    variants.append(dict(label=p.stem,rate=rate,adapt=adapt,pre_ms=pre,active=len(active),t0_ms=t0,codes=codes if c.valid_sequence(codes) else [],role='same_source_training' if rate in (1.,1.25,2.) else 'same_source_query'))
(D/'bridge-spans.json').write_text(json.dumps(variants,ensure_ascii=False,indent=2))
results=[]
for adapt in [False,True]:
 for pre in [0,40,80]:
  arm=[x for x in variants if x['adapt']==adapt and x['pre_ms']==pre]; training=[dict(spelling=x['label'],codes=x['codes']) for x in arm if x['role']=='same_source_training' and x['codes']];rows=base+training; labels=np.array(sorted({r['spelling'] for r in rows})); idx={v:i for i,v in enumerate(labels)};ix=np.array([idx[r['spelling']] for r in rows]);ref=np.array([c.sampled(r['codes'],24) for r in rows],np.uint16)
  for q in [r for r in arm if r['role']=='same_source_query']:
   if not q['codes']:results.append(dict(adapt=adapt,pre=pre,rate=q['rate'],label=q['label'],status='UNRESOLVED',strict=False,top5=False,actual=None));continue
   q24=np.array(c.sampled(q['codes'],24),np.uint16);d=native.dtw24_batch(q24,ref);f=np.full(len(labels),30000,np.int32);np.minimum.at(f,ix,d);o=np.lexsort((labels,f)); strict=bool(f[o[0]]<f[o[1]] and labels[o[0]]==q['label']);top5=bool(np.any((labels==q['label'])&(f<=f[o[4]])));results.append(dict(adapt=adapt,pre=pre,rate=q['rate'],label=q['label'],status='CANDIDATE_ONLY',strict=strict,top5=top5,actual=str(labels[o[0]])))
(D/'bridge-results.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
for adapt in [False,True]:
 for pre in [0,40,80]:
  for rate in [1.5,3.]:
   rs=[r for r in results if (r['adapt'],r['pre'],r['rate'])==(adapt,pre,rate)];print('adapt',adapt,'pre',pre,'rate',rate,'strict',sum(r['strict'] for r in rs),'top5',sum(r['top5'] for r in rs),'spans',sum(r['status']!='UNRESOLVED' for r in rs),'total',len(rs))
