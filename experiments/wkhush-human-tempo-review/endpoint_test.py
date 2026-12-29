import sys
if len(sys.argv)==1:
    print("Usage: python endpoint_test.py /path/to/wkhush (see README)"); sys.exit(0)
import json,pathlib,subprocess,sys,itertools,collections
D=pathlib.Path(__file__).parent;BIN=sys.argv[1];rows=[]
for p in sorted(D.glob('*.pcm')):
 for rate,flt in [(1.5,'atempo=1.5'),(3.,'atempo=1.5,atempo=2')]:
  pcm=subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=p.read_bytes(),timeout=10)
  for config,adapt,lead,tail in itertools.product(['lattice5_echo_on','baseline_echo_off'],[False,True],[0,120],[0,300]):
   buf=bytes(lead*32)+pcm+bytes(tail*32)
   cmd=[BIN,'--shorthand','--jsonl','--phase0','--stdin','--fast','--config',config]+(['--tempo-adapt'] if adapt else [])
   out=subprocess.run(cmd,input=buf,capture_output=True,check=True,timeout=5);ev=[json.loads(line) for line in out.stdout.splitlines()];active=[e for e in ev if e['kind']=='syllable' and e['status']=='active'];rejected=[e for e in ev if e['status']=='rejected' or e['kind']=='reject'];valid=[e for e in active if e.get('t0_ms',0)>lead and e['t0_ms']<lead+len(pcm)/32];rows.append(dict(label=p.stem,rate=rate,config=config,adapt=adapt,lead=lead,tail=tail,duration=len(pcm)/32000,active=len(active),valid=len(valid),reject=len(rejected),one_valid=(len(active)==1 and len(valid)==1)))
(D/'endpoint-results.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2));
for rate,config,adapt,lead,tail in itertools.product([1.5,3.],['lattice5_echo_on','baseline_echo_off'],[False,True],[0,120],[0,300]):
 r=[x for x in rows if (x['rate'],x['config'],x['adapt'],x['lead'],x['tail'])==(rate,config,adapt,lead,tail)];print(rate,config,adapt,lead,tail,'one',sum(x['one_valid'] for x in r),'zero',sum(x['active']==0 for x in r),'multi',sum(x['active']>1 for x in r))
