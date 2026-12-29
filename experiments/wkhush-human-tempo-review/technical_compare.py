import sys
if len(sys.argv)==1:
    print("Usage: python technical_compare.py --cli /path/to/wkhush --input-dir /path/to/fixtures"); sys.exit(0)
import argparse,collections,hashlib,json,pathlib,statistics,subprocess,time,wave
import numpy as np
parser=argparse.ArgumentParser();parser.add_argument('--cli',required=True);parser.add_argument('--input-dir',default='.');args=parser.parse_args()
P=pathlib.Path(args.input_dir);FS=16000
CLI=str(pathlib.Path(args.cli).resolve(strict=True))
def sha(b):return hashlib.sha256(b).hexdigest()
def read(p):
 with wave.open(str(p)) as w:
  assert (w.getframerate(),w.getnchannels(),w.getsampwidth())==(FS,1,2)
  return np.frombuffer(w.readframes(w.getnframes()),'<i2').copy()
def wav(p,x):
 with wave.open(str(p),'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(FS);w.writeframes(x.astype('<i2').tobytes())
def tempo(x,recipe):
 if recipe=='1':return x.copy()
 af={'1.5':'atempo=1.5','3-chain':'atempo=1.5,atempo=2','3-single':'atempo=3'}[recipe]
 q=subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar',str(FS),'-ac','1','-i','pipe:0','-af',af,'-f','s16le','pipe:1'],input=x.astype('<i2').tobytes(),capture_output=True,check=True)
 return np.frombuffer(q.stdout,'<i2').copy()
def pt(s):
 a=list(map(float,s.replace(',','.').split(':')));return sum(v*60**i for i,v in enumerate(a[::-1]))
def cues(name,start):
 out=[]
 for l in (P/(name+'.vtt')).read_text().splitlines():
  if '-->' in l:
   a,b=l.split('-->');u,v=pt(a.strip()),pt(b.strip().split()[0]);
   if u>=start and v<=start+120:out.append((u-start,v-start))
 return out
def match(u,v,tol=.05):
 u=sorted(u);v=sorted(v);i=j=m=0
 while i<len(u) and j<len(v):
  if abs(u[i]-v[j])<=tol:m+=1;i+=1;j+=1
  elif u[i]<v[j]:i+=1
  else:j+=1
 return m,2*m/(len(u)+len(v)) if len(u)+len(v) else None
def evaluate(name,start,rate,config,adapt,ref=None):
 x=read(P/(name+'.wav')); y=tempo(x,rate); path=P/f'{name}-{rate}.wav';wav(path,y);times=[];raw=[]
 args=[CLI,'--shorthand','--jsonl','--fingerprints','--phase0','--config',config,'--fast','--wav',str(path)] + (['--tempo-adapt'] if adapt else [])
 for i in range(3):
  t=time.perf_counter();p=subprocess.run(args,capture_output=True,check=True);times.append(time.perf_counter()-t);raw.append(p.stdout)
 assert raw[0]==raw[1]==raw[2];rows=[json.loads(s) for s in raw[0].splitlines()];assert all(r['seq']==i for i,r in enumerate(rows));assert all(a['ts_ms']<=b['ts_ms'] for a,b in zip(rows,rows[1:]))
 assert all('word' not in r and 'text' not in r for r in rows)
 on=[r['t0_ms']/1000*len(x)/len(y) for r in rows if r['kind']=='syllable' and r['status']=='active'];cc=cues(name,start);hits=sum(any(a<=t<=b for t in on) for a,b in cc);counts=collections.Counter(r['kind'] if r['status']!='ended' else 'ended' for r in rows)
 score={str(t):match(on,ref,t)[1] if ref is not None else 1.0 for t in [.025,.05,.1]}
 return dict(source=name,rate=rate,config=config,adapt=adapt,source_sha=sha((P/(name+'.wav')).read_bytes()),input_sha=sha(path.read_bytes()),duration=len(y)/FS,onsets=on,counts=dict(counts),cue_hits=hits,cues=len(cc),F1=score,median_s=statistics.median(times),ndjson_sha=sha(raw[0]))
records=[]
# Predeclared DEV python+crypto, heldout data. Primary adaptation comparison within each config against fixed unadapted 1x anchor. Both 3x recipes separate.
for subset in [('dev',[('python',240),('crypto',120)]),('heldout',[('data',120)])]:
 for name,start in subset[1]:
  for config in ['lattice5_echo_on','baseline_echo_on']:
   ref=evaluate(name,start,'1',config,False);ref['split']=subset[0];records.append(ref)
   for rate in ['1','1.5','3-chain','3-single']:
    for adapt in [False,True]:
     if rate=='1' and not adapt:continue
     r=evaluate(name,start,rate,config,adapt,ref['onsets']);r['split']=subset[0];records.append(r)
     print(name,rate,config,adapt,'active',len(r['onsets']),'F1',round(r['F1']['0.05'],4),'cues',r['cue_hits'],r['cues'],flush=True)
 (P/'compare-results.json').write_text(json.dumps(records,indent=2))
 if subset[0]=='dev':
  lock={}
  for cfg in ['lattice5_echo_on','baseline_echo_on']:
   def metric(flag):
    a=[r for r in records if r['config']==cfg and r['rate'] in ['1.5','3-chain'] and r['adapt']==flag];return [statistics.mean(r['F1']['0.05'] for r in a),sum(r['cue_hits'] for r in a)/sum(r['cues'] for r in a)]
   off,on=metric(False),metric(True);lock[cfg]={'off':off,'on':on,'adopt':on[0]>=off[0]+.01 and on[1]>=off[1]}
  (P/'dev-lock.json').write_text(json.dumps(lock,indent=2));print('DEV locked',lock,flush=True)
