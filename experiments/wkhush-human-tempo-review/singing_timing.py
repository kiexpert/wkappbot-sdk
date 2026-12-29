import sys
if len(sys.argv)==1:
    print("Usage: python singing_timing.py /path/to/wkhush (see README)"); sys.exit(0)
import csv,io,zipfile,re,hashlib,subprocess,json,time,pathlib,sys,collections,concurrent.futures
p=pathlib.Path('.')
def sha(b):return hashlib.sha256(b).hexdigest()
assert sha((p/'popular.zip').read_bytes())=='f7adf45ac968ece04152e02c0c7b38603686054188bd4e4fc8d6a6b394d7e597'
z=zipfile.ZipFile('popular.zip')
att={re.search(r'jukebox-\d+',n).group():z.read(n).decode() for n in z.namelist() if n.startswith('attributions/') and n.endswith('.txt')}
rows=[];ids=set()
for x in csv.DictReader(io.TextIOWrapper(z.open('excerpts.csv'))):
 j=x['itemId'];a=att[j]
 if j in ids or 'entered public domain on January 1, 2022' not in a or not ('Vocalist' in a or 'Vocal Group' in a):continue
 ids.add(j);b=z.read('excerpts/'+x['clipFilename']);rows.append((dict(item=j,title=x['itemTitle'],source_url=x['itemUrl'],start_ms=int(x['start']),nominal_duration_ms=int(x['dur']),source_sha256=sha(b),credit=a.splitlines()[:3]),b))
assert len(rows)==188
def ff(b,args):return subprocess.run(['ffmpeg','-hide_banner','-loglevel','error']+args,input=b,capture_output=True,check=True).stdout
def decode(row):
 m,b=row;v=ff(b,['-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1']);m['decoded_samples']=len(v)//2;return m,v
with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool: data=list(pool.map(decode,rows))
def tempo(v,r):
 if r==1:return v
 return ff(v,['-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af','atempo=1.5,atempo=2' if r==3 else 'atempo=1.5','-f','s16le','pipe:1'])
single={m['item']:v for m,v in data if m['item'] in ('jukebox-133443','jukebox-133834')}
cases={'all188':bytes(6400).join(v for m,v in data),**single}
result={'source_archive_sha256':sha((p/'popular.zip').read_bytes()),'sources':[m for m,v in data],'source_duration_sec':sum(len(v)//2 for m,v in data)/16000,'evidence_scope':'Actual historical pre-1923 public-domain vocal recordings; independent score provenance only, no verified lyric alignment; acoustic metrics not WER/CER. Composite includes 187*0.2s silence gaps. Vocal credit does not guarantee every moment is voiced.', 'runs':[]}
for exe in sys.argv[1:]:
 exe=str(pathlib.Path(exe).resolve()); digest=sha(pathlib.Path(exe).read_bytes())
 for label,v in cases.items():
  for rate in (1,1.5,3):
   pcm=tempo(v,rate)
   for cfg in ('lattice5_echo_on','tempo_adapt'):
    cmd=[exe,'--shorthand','--jsonl','--fingerprints','--phase0','--stdin','--fast','--config','lattice5_echo_on' if cfg=='tempo_adapt' else cfg]+(['--tempo-adapt'] if cfg=='tempo_adapt' else [])
    t=time.perf_counter();r=subprocess.run(cmd,input=pcm,capture_output=True);elapsed=time.perf_counter()-t
    try:events=[json.loads(x) for x in r.stdout.splitlines()]
    except Exception:events=[]
    active=[e for e in events if e.get('kind')=='syllable' and e.get('status')!='ended']
    hints=collections.Counter(e.get('speaker_hint') for e in active)
    kinds=collections.Counter(e.get('kind') for e in events)
    fields=sorted(set(k for e in events for k in e))
    lexical=sum(bool(e.get('text') or e.get('word') or e.get('transcript') or e.get('label')) for e in events)
    item=dict(binary_sha256=digest,cmd=cmd[1:],case=label,rate=rate,config=cfg,input_s=len(pcm)/32000,input_sha256=sha(pcm),returncode=r.returncode,elapsed_s=elapsed,kinds=kinds,active=len(active),dominant_hint_fraction=max(hints.values(),default=0)/max(len(active),1),fields=fields,lexical_rows=lexical,active_t0_ms=[e['t0_ms'] if e.get('t0_ms',0)>0 else e['ts_ms'] for e in active],sequence_contiguous=all(e.get('seq')==i for i,e in enumerate(events)),time_monotonic=all(a['ts_ms']<=b['ts_ms'] for a,b in zip(events,events[1:])),stdout_sha256=sha(r.stdout),stderr=r.stderr.decode(errors='replace')[-200:])
    print({k:item[k] for k in ('case','rate','config','returncode','active','lexical_rows','elapsed_s')},flush=True)
    result['runs'].append(item)
    (p/'singing-timing-results.json').write_text(json.dumps(result,indent=2,ensure_ascii=False))
