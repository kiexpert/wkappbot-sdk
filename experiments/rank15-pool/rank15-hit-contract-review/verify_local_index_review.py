import argparse,pathlib,re,sqlite3,hashlib,struct,itertools
from contextlib import closing
def check(ok,message):
    if not ok:raise ValueError(message)
def run(schema,query):
    check(hashlib.sha256(schema.read_bytes()).hexdigest()=='ede260861b6310e3022b96f45523831e9496915c9becf175d6e82743d8e84d1f','exact schema source required')
    check(hashlib.sha256(query.read_bytes()).hexdigest()=='21962d806e7d684c475a0b0c704df44b53fbcefc461c6d11bb45e89753d637a1','exact query source required')
    sc=schema.read_text()
    src=query.read_text()

    def string(name):return re.search(r'private val '+name+r' = """(.*?)"""',sc,re.S).group(1)
    q=re.search(r'"""(SELECT CASE WHEN length\(codes\).*?LIMIT 20)"""',src,re.S).group(1)
    q=re.sub(r'\$\{if \(schemaVersion == 2\).*?\}',"AND evidence_kind='LEGACY_LABELED'",q)
    with closing(sqlite3.connect(':memory:')) as db:
        db.execute(string('schema'));db.execute('alter table local_rank15_observation_v2 rename to local_rank15_observation')
        db.execute('CREATE INDEX idx_local_rank15_obs_lookup ON local_rank15_observation(mode,label_cp,rate_bucket)')
        db.execute(string('statsSchema'));db.execute(string('publicSchema'));db.execute(string('view'));db.execute('pragma user_version=2')
        def fp():
         rows=db.execute("SELECT type,name,coalesce(sql,'') FROM sqlite_master ORDER BY type,name")
         return hashlib.sha256('\n'.join(f"{t}\t{n}\t{re.sub(r'\s+',' ',s).strip()}" for t,n,s in rows).encode()).hexdigest()
        # The source SHA should be exact before adding test data.
        v2=re.search(r'private const val V2 = "([a-f0-9]+)"',sc).group(1)
        check(fp()==v2,"exact schema fingerprint")
        ins="INSERT INTO local_rank15_observation(label_cp,mode,rate_bucket,codes_hash,codes,source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition) VALUES(44032,0,'1',?,?,'local',?,?,1,1,?,'LEGACY_LABELED','UNMEASURED')"
        codes=[]
        for a in itertools.islice(itertools.permutations(range(8),5),1000):
         x=0
         for k in a:x=x*8+k
         codes.append(struct.pack('<H',x))
        for i,b in enumerate(codes):
         db.execute(ins,(hashlib.sha256(b).digest(),b,(i%7)/7+0.01,i%11+1,i))
        db.commit()
        def plan():return db.execute('EXPLAIN QUERY PLAN '+q,('0','44032','1')).fetchall()
        a=plan();before=db.execute(q,('0','44032','1')).fetchall()
        print('current',a,'rows',len(before),'fingerprint',fp())
        check(any('TEMP B-TREE' in x[3] for x in a),'expected baseline sort')
        db.execute("""CREATE INDEX idx_local_rank15_review_order ON local_rank15_observation(mode,label_cp,rate_bucket,confidence DESC,obs_count DESC,updated_at DESC,codes_hash ASC) WHERE source='local' AND confirmed=1 AND obs_count>=1 AND evidence_kind='LEGACY_LABELED'""")
        b=plan();after=db.execute(q,('0','44032','1')).fetchall()
        print('proposed index',b,'rows',len(after),'fingerprint',fp())
        check(before==after and not any('TEMP B-TREE' in x[3] for x in b),'index parity')
        check(fp()!=v2,"fingerprint must change")
        db.execute('DROP INDEX idx_local_rank15_review_order')
        check(fp()==v2,"fingerprint cleanup")
        db.execute('ANALYZE')
        print('ANALYZE fingerprint',fp(),'stat1',db.execute("SELECT count(*) FROM sqlite_master WHERE name='sqlite_stat1'").fetchone())
        check(fp()!=v2,"fingerprint must change")
        check(db.execute('pragma integrity_check').fetchone()==('ok',),'integrity')
        print('PASS exact query temp sort reproduced; candidate index eliminates sort with byte-identical top20; unreviewed index or ANALYZE invalidates current v2 fingerprint; no production changes')

if __name__=='__main__':
    p=argparse.ArgumentParser(description="Review-only exact local query/index fingerprint test")
    p.add_argument('--run',action='store_true')
    p.add_argument('--schema',type=pathlib.Path);p.add_argument('--query',type=pathlib.Path)
    a=p.parse_args()
    if not a.run:p.print_help()
    elif not a.schema or not a.query:p.error('--run requires --schema and --query')
    else:run(a.schema,a.query)
