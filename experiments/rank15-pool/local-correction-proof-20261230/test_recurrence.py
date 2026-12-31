import pathlib,re,sqlite3,hashlib,struct,time
p=pathlib.Path(__file__).parent
schema=(p/'Rank15LocalCandidateSchema.kt').read_text()
def string(name):return re.search(r'private val '+name+r' = """(.*?)"""',schema,re.S).group(1)
sql=re.search(r'internal val QUERY = """(.*?)"""',(p/'Rank15LocalRecurrence.kt').read_text(),re.S).group(1)
db=sqlite3.connect(':memory:')
db.execute(string('schema'));db.execute('alter table local_rank15_observation_v2 rename to local_rank15_observation')
db.execute('CREATE INDEX idx_local_rank15_obs_lookup ON local_rank15_observation(mode,label_cp,rate_bucket)')
db.execute(string('statsSchema'));db.execute(string('publicSchema'));db.execute(string('view'))
codes=struct.pack('<H', (1<<12)|(2<<9)|(3<<6)|(4<<3)|5);h=hashlib.sha256(codes).digest()
other=struct.pack('<H', (2<<12)|(1<<9)|(3<<6)|(4<<3)|5)
def unknown(kind,seed,key=h,data=codes):
 db.execute("insert into local_rank15_observation(codes_hash,codes,source,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition,evidence_key,span_samples,correct_hit_count,gain_db) values(?,?,'local',1,0,1,1,?,'UNKNOWN',?,2880,0,?)",(key,data,kind,hashlib.sha256(str(seed).encode()).digest(),24 if kind=='GAIN_RECOVERED_CAPTURE' else 0))
def known(label,mode,rate,confirmed=1):
 db.execute("insert into local_rank15_observation(label_cp,mode,rate_bucket,codes_hash,codes,source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition) values(?,?,?,?,?,'local',1,3,?,1,1,'LEGACY_LABELED','UNMEASURED')",(label,mode,rate,h,codes,confirmed))
def query():return db.execute(sql.replace('HASH_HEX',h.hex()).replace('CODE_HEX',codes.hex())).fetchall()
unknown('UNCLASSIFIED_CAPTURE',1);unknown('UNCLASSIFIED_CAPTURE',2)
unknown('WEAK_VAD_CAPTURE',3);unknown('GAIN_RECOVERED_CAPTURE',4)
unknown('GAIN_RECOVERED_CAPTURE',5,h,other) # hash collision fixture must not contribute
known(44032,0,'1');known(44033,1,'2');known(44034,0,'1',0)
r=query();assert sorted(r)==sorted([('UNCLASSIFIED_CAPTURE',None,None,None,2),('WEAK_VAD_CAPTURE',None,None,None,1),('GAIN_RECOVERED_CAPTURE',None,None,None,1),('LEGACY_LABELED',44032,0,'1',1),('LEGACY_LABELED',44033,1,'2',1)])
assert db.execute('select count(*) from v_rank15_gallery_join').fetchone()==(2,)
print('PASS exact byte+hash, tag split, confirmed only, repetitions counted as occurrences not hits')
for i in range(4096):unknown('UNCLASSIFIED_CAPTURE',100+i,hashlib.sha256(other).digest(),other)
assert query()==[];print('PASS preceding 4096-row cutoff cannot be expanded by matching filter')
assert db.execute('select count(*) from local_rank15_observation').fetchone()==(4104,)
assert db.execute('pragma integrity_check').fetchone()==('ok',)
print('PASS no deletion or promotion; SQLite integrity ok')
print('QUERY PLAN',db.execute('EXPLAIN QUERY PLAN '+sql.replace('HASH_HEX',h.hex()).replace('CODE_HEX',codes.hex())).fetchall())
