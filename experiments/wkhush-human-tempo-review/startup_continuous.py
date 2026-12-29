import sys
if len(sys.argv)==1:
    print("Usage: startup_continuous.py NEW TECH_FIXTURE_DIRECTORY OUTPUT_JSON"); sys.exit(0)
if len(sys.argv)!=4: raise SystemExit("expected three arguments")
import json,pathlib,subprocess,sys,wave
D=pathlib.Path(sys.argv[2]).resolve(strict=True);new=str(pathlib.Path(sys.argv[1]).resolve(strict=True));old=json.load(open(D/'compare-results.json'));results=[]
def f1(a,b,t=.05):
 a,b=sorted(a),sorted(b);i=j=m=0
 while i<len(a) and j<len(b):
  if abs(a[i]-b[j])<=t:m+=1;i+=1;j+=1
  elif a[i]<b[j]:i+=1
  else:j+=1
 return 2*m/(len(a)+len(b)) if len(a)+len(b) else 1
for name in ['python','crypto','data']:
 for cfg in ['lattice5_echo_on','baseline_echo_on']:
  ref=next(r for r in old if r['source']==name and r['config']==cfg and r['rate']=='1' and not r['adapt'])
  for rate in ['1','1.5','3-chain']:
   prev=next(r for r in old if r['source']==name and r['config']==cfg and r['rate']==rate and r['adapt']);p=D/f'{name}-{rate}.wav';
   with wave.open(str(p)) as w:n=w.getnframes()
   proc=subprocess.run([new,'--shorthand','--jsonl','--fingerprints','--phase0','--config',cfg,'--fast','--wav',str(p),'--tempo-adapt'],capture_output=True,check=True,timeout=10);r=[json.loads(x) for x in proc.stdout.splitlines()];on=[x['t0_ms']/1000*(120*16000)/n for x in r if x['kind']=='syllable' and x['status']=='active'];f=f1(on,ref['onsets']);results.append(dict(source=name,config=cfg,rate=rate,old=prev['F1']['0.05'],new=f,old_count=len(prev['onsets']),new_count=len(on)));print(results[-1])
pathlib.Path(sys.argv[3]).write_text(json.dumps(results,indent=2))
