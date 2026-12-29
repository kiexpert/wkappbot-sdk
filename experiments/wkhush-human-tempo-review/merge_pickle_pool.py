import sys
if len(sys.argv)==1:
    print("Usage: python merge_pickle_pool.py EXISTING_POOL MANIFEST [--apply]"); sys.exit(0)
"""Append only to the existing Pickle pool schema. No DDL, deletion, update, or automatic standards."""
import argparse,hashlib,json,pathlib,re,sqlite3,sys
p=argparse.ArgumentParser();p.add_argument('pool',type=pathlib.Path);p.add_argument('rows',type=pathlib.Path);p.add_argument('--apply',action='store_true');args=p.parse_args()
required={'id','sha256','lang','label','codepoint','mode','noise','speed','stretch_kind','source','synth_ver','round','tags','frames_blob','created_at','origin','origin_row','code_count','frames_sha256','pcm_sha256','rate_requested','rate_observed','canonical_id','extra'}
if not args.pool.is_file():raise SystemExit('Missing original main_pool.sqlite; no replacement created')
rows=[json.loads(x) for x in args.rows.read_text().splitlines() if x.strip()];data=[];seen=set()
for r in rows:
 b=bytes.fromhex(r.pop('frames_blob_hex'));r['frames_blob']=b
 if len(b)!=2*r['code_count'] or not 1<=r['code_count']<=128 or hashlib.sha256(b).hexdigest()!=r['frames_sha256'] or r['sha256'] in seen:raise SystemExit('Invalid row or duplicate manifest identity')
 if r['lang'] not in ('ko','en-us') or r['mode'] not in ('normal','whisper') or not r['label'] or r['canonical_id']!=0:raise SystemExit('Unapproved reference identity')
 if json.loads(r['extra']).get('auto_accept')!=0:raise SystemExit('Automatic acceptance forbidden')
 seen.add(r['sha256']);data.append(r)
c=sqlite3.connect(args.pool.resolve().as_uri()+'?mode=rw',uri=True);c.execute('PRAGMA busy_timeout=15000');c.execute('PRAGMA foreign_keys=ON');assert c.execute('PRAGMA quick_check').fetchone()[0]=='ok';tables=[]
for name, in c.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
 if not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*',name):continue
 info={v[1]:v for v in c.execute(f'PRAGMA table_info("{name}")')};
 if required.issubset(info):tables.append((name,info))
if len(tables)!=1:raise SystemExit('Pool schema not uniquely identified; no writes')
t,info=tables[0];unique=False
for ix in c.execute(f'PRAGMA index_list("{t}")').fetchall():
 if ix[2] and re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*',ix[1]):
  names=[v[2] for v in c.execute(f'PRAGMA index_info("{ix[1]}")')];unique|=(names==['sha256'])
if not unique:raise SystemExit('Existing sha256 UNIQUE index missing; no writes')
# Use existing default created_at if any; otherwise supply UTC datetime explicitly.
cols=sorted(data[0]);
if info['created_at'][3] and info['created_at'][4] is None:
 import datetime
 now=datetime.datetime.now(datetime.timezone.utc).isoformat();cols.append('created_at')
 for r in data:r['created_at']=now
for col in cols:
 if col not in info:raise SystemExit(f'Unexpected field {col}; no writes')
q=f'SELECT count(*) FROM "{t}"';before=c.execute(q).fetchone()[0];c.execute('BEGIN IMMEDIATE');inserted=0
try:
 sql=f'INSERT OR IGNORE INTO "{t}"('+','.join('"'+x+'"' for x in cols)+') VALUES('+','.join('?' for _ in cols)+')'
 for r in data:
  n=c.execute(sql,[r[k] for k in cols]).rowcount;inserted+=n
  actual=c.execute(f'SELECT frames_sha256,label,lang,canonical_id FROM "{t}" WHERE sha256=?',(r['sha256'],)).fetchone();
  if actual!=(r['frames_sha256'],r['label'],r['lang'],r['canonical_id']):raise RuntimeError('Existing identity conflicts or row rejected; rollback')
 after=c.execute(q).fetchone()[0];assert after==before+inserted
 # Idempotence test repeats within same transaction without updating any row.
 repeat=sum(c.execute(sql,[r[k] for k in cols]).rowcount for r in data);assert repeat==0
 assert c.execute('PRAGMA quick_check').fetchone()[0]=='ok'
 if args.apply:c.commit()
 else:c.rollback()
 print(json.dumps({'base_table':t,'before':before,'would_insert_or_inserted':inserted,'duplicates':len(data)-inserted,'after_transaction':after,'repeat_inserted':repeat,'committed':args.apply}))
except Exception:
 c.rollback();raise
