"""Disposable schema contract only; never uses or creates the canonical pool."""
import hashlib,json,pathlib,sqlite3,struct,subprocess,sys,tempfile
D=pathlib.Path(__file__).resolve().parent;manifest=D/'pool-append-100.jsonl';rows=[json.loads(x) for x in manifest.read_text(encoding='utf-8').splitlines()]
def check(ok,msg):
 if not ok:raise RuntimeError(msg)
check(len(rows)==100 and len({r['sha256'] for r in rows})==100,'row count')
roles=[]
for r in rows:
 b=bytes.fromhex(r['frames_blob_hex']);rate=float(r['speed']);rs=str(int(rate)) if rate.is_integer() else str(rate)
 key='\x1f'.join(map(str,[r['lang'],r['label'],r['mode'],r['noise'],rs,r['stretch_kind'],r['frames_sha256'],r['origin'],r['origin_row']]))
 check(hashlib.sha256(key.encode()).hexdigest()==r['sha256'],'identity')
 check(len(b)==2*r['code_count'] and 1<=r['code_count']<=128 and hashlib.sha256(b).hexdigest()==r['frames_sha256'],'frames')
 for v in struct.unpack('<'+'H'*r['code_count'],b):check(v<32768 and len({v>>i&7 for i in (0,3,6,9,12)})==5,'rank15 code')
 ex=json.loads(r['extra']);roles.append(ex['role']);check(ex['auto_accept']==0 and ex['verified_lexical_hits'] is None and r['canonical_id']==0,'candidate safeguard')
check(roles.count('reference_candidate')==60 and roles.count('speed_query_same_recording')==40,'test role')
with tempfile.TemporaryDirectory() as td:
 pool=pathlib.Path(td)/'disposable-contract.sqlite';c=sqlite3.connect(pool);c.execute('CREATE TABLE observations(id INTEGER PRIMARY KEY,sha256 TEXT UNIQUE,lang TEXT,label TEXT,codepoint INTEGER,mode TEXT,noise TEXT CHECK(noise IN (\'clean\',\'noisy\')),speed REAL,stretch_kind TEXT,source TEXT,synth_ver TEXT,round TEXT,tags TEXT,frames_blob BLOB,created_at TEXT DEFAULT CURRENT_TIMESTAMP,origin TEXT,origin_row INTEGER,code_count INTEGER,frames_sha256 TEXT,pcm_sha256 TEXT,rate_requested REAL,rate_observed REAL,canonical_id INTEGER,extra TEXT)');c.execute('INSERT INTO observations(sha256,label) VALUES(?,?)',('existing-row','preserve'));c.commit();c.close()
 def run(apply):
  cmd=[sys.executable,str(D/'merge_pickle_pool.py'),str(pool),str(manifest)]+(['--apply'] if apply else [])
  return json.loads(subprocess.check_output(cmd,text=True))
 a=run(False);b=run(True);c=run(True);check(a['would_insert_or_inserted']==100 and not a['committed'] and b['before']==1 and b['would_insert_or_inserted']==100 and c['would_insert_or_inserted']==0 and c['before']==101 and c['repeat_inserted']==0,'append idempotence')
 conn=sqlite3.connect(pool);check(conn.execute('SELECT label FROM observations WHERE sha256=?',('existing-row',)).fetchone()==('preserve',),'existing row preservation');check(conn.execute('PRAGMA quick_check').fetchone()==('ok',),'integrity');conn.close()
 missing=pathlib.Path(td)/'missing.sqlite';q=subprocess.run([sys.executable,str(D/'merge_pickle_pool.py'),str(missing),str(manifest),'--apply'],capture_output=True);check(q.returncode!=0 and not missing.exists(),'missing base fail closed')
print('PASS: 100 content/identity records, role split, dry-run rollback, first append100, repeat0, original row preserved, missing base rejected')
