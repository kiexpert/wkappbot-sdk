import pathlib,json,subprocess,concurrent.futures,hashlib,gzip,shutil
P=pathlib.Path(__file__).resolve().parent;root=P.parent/'tech-vocab-growth-transient';root.mkdir(exist_ok=True)
d=json.loads((P/'design.json').read_text());expected=json.loads((P/'source-hashes.json').read_text());out=P/'acquisition';out.mkdir(exist_ok=True)
def f(item):
 n,u=item
 p=(P/n if n=='main_pool.sqlite.gz' else root/n);r=out/(n+'.json')
 h=expected.get(n,'0489e9e94a60249fba4ac0e39f9cd90e6d925fee6fac6013dcc969ab51490c12')
 if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest()!=h:
  q=p.with_suffix(p.suffix+'.part');subprocess.run(['curl','-fsSL','--max-time','180','-o',str(q),u],check=True)
  assert hashlib.sha256(q.read_bytes()).hexdigest()==h;q.replace(p)
 z={'url':u,'sha256':h,'bytes':p.stat().st_size};tmp=r.with_suffix('.tmp');tmp.write_text(json.dumps(z));tmp.replace(r);print(n,h,flush=True)
items=[(n+'.'+s,v[key]) for n,v in d['sources'].items() for s,key in [('mp3','audio'),('vtt','caption')]]+[('model.zip','https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip'),('main_pool.sqlite.gz','https://github.com/kiexpert/wkappbot-sdk/releases/download/rank15-main-pool-v1-20261230/main_pool.sqlite.gz')]
with concurrent.futures.ThreadPoolExecutor(max_workers=6) as e:list(e.map(f,items))
db=P/'main_pool.sqlite'
if not db.exists():
 with gzip.open(P/'main_pool.sqlite.gz','rb') as z,open(db.with_suffix('.tmp'),'wb') as q:shutil.copyfileobj(z,q)
 db.with_suffix('.tmp').replace(db)
assert hashlib.sha256(db.read_bytes()).hexdigest()==d['official_db_sha']
