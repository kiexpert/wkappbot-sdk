import sys
if len(sys.argv)==1:
    print("Usage: startup_eval.py OLD NEW PCM_DIRECTORY OUTPUT_JSON"); sys.exit(0)
if len(sys.argv)!=5: raise SystemExit("expected four arguments")
import pathlib,json,subprocess,sys,numpy as np,collections
old,new=map(lambda s:str(pathlib.Path(s).resolve(strict=True)),sys.argv[1:3]);D=pathlib.Path(sys.argv[3]).resolve(strict=True);rows=[]
def run(exe,pcm,adapt):
 p=subprocess.run([exe,'--shorthand','--jsonl','--phase0','--stdin','--fast']+(['--tempo-adapt'] if adapt else []),input=pcm,capture_output=True,check=True,timeout=8); es=[json.loads(s) for s in p.stdout.splitlines()]; a=[e for e in es if e['kind']=='syllable' and e['status']=='active']; return p.stdout,a
for p in sorted(D.glob('*.pcm')):
 for rate,flt in [(1,None),(1.5,'atempo=1.5'),(3.,'atempo=1.5,atempo=2')]:
  raw=p.read_bytes();pcm=raw if flt is None else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,timeout=10)
  a,_=run(old,pcm,False);b,_=run(new,pcm,False);assert a==b
  for name,exe in [('current',old),('warm-start',new)]:
   _,ev=run(exe,pcm,True);valid=sum(0<e.get('t0_ms',0)<len(pcm)/32 for e in ev);rows.append(dict(label=p.stem,rate=rate,arm=name,active=len(ev),one_valid=len(ev)==1 and valid==1))
rng=np.random.default_rng(873);noise=[]
for i in range(20):
 n=16000; white=rng.standard_normal(n);pink=np.convolve(white,np.ones(12)/12,mode='same');tap=np.zeros(n);tap[2000:2400]=rng.standard_normal(400);hum=np.sin(np.arange(n)/16000*2*np.pi*140)
 for kind,x in [('white',white),('smooth',pink),('tap',tap),('hum',hum)]:
  x=x/max(1e-10,np.max(np.abs(x)))*rng.uniform(500,5000);pcm=x.astype('<i2').tobytes()
  for name,exe in [('current',old),('warm-start',new)]:
   _,ev=run(exe,pcm,True);noise.append(dict(kind=kind,arm=name,active=len(ev)))
for rate in [1,1.5,3.]:
 for arm in ['current','warm-start']:
  rs=[r for r in rows if (r['rate'],r['arm'])==(rate,arm)];print(rate,arm,'one_valid',sum(r['one_valid'] for r in rs),'zero',sum(r['active']==0 for r in rs),'multi',sum(r['active']>1 for r in rs))
for arm in ['current','warm-start']:
 rs=[r for r in noise if r['arm']==arm];print(arm,'noise false samples',sum(r['active']>0 for r in rs),'false candidates',sum(r['active'] for r in rs))
pathlib.Path(sys.argv[4]).write_text(json.dumps(dict(rows=rows,noise=noise),ensure_ascii=False,indent=2))
