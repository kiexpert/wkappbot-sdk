import sqlite3,tempfile,pathlib,hashlib,unicodedata
from build import build
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
with tempfile.TemporaryDirectory() as t:
 p=pathlib.Path(t)/'a.sqlite';q=pathlib.Path(t)/'b.sqlite';build(p);h=sha(p);build(p);assert sha(p)==h;build(q);assert sha(q)==h
 db=sqlite3.connect(p);db.execute('PRAGMA foreign_keys=ON')
 assert db.execute('PRAGMA integrity_check').fetchone()==('ok',);assert not db.execute('PRAGMA foreign_key_check').fetchall()
 rows=db.execute('SELECT * FROM syllable ORDER BY cp').fetchall();assert len(rows)==11172
 for cp,s,o,v,f,on,vo,fi in rows:
  assert ord(s)==cp==0xAC00+(o*21+v)*28+f
  assert unicodedata.normalize('NFD',s)==on+vo+(fi or '')
  assert unicodedata.normalize('NFC',on+vo+(fi or ''))==s
 assert db.execute('SELECT count(*) FROM slot').fetchone()==(33516,)
 assert sorted(db.execute('SELECT mode,count(*) FROM slot GROUP BY mode').fetchall())==[('fast1.5_pitch_preserved',11172),('normal',11172),('whisper',11172)]
 assert db.execute("SELECT count(*) FROM coverage WHERE status='UNVERIFIED' AND match_sessions=0 AND mismatch_sessions=0").fetchone()==(33516,)
 assert db.execute('SELECT count(*) FROM observation').fetchone()==(0,);assert db.execute('SELECT count(*) FROM synthetic_metric').fetchone()==(0,)
 def deny(row):
  try:db.execute('INSERT INTO observation VALUES(?,?,?,?,?,?,?,?,?,?,?)',row)
  except sqlite3.IntegrityError:return
  raise AssertionError('expected integrity rejection')
 e=['o1','fixture-sample','fixture-session','fixture-transcript',1,'normal',44032,'align1','MATCH','OWNER_CONFIRMED_ALIGNED','fixture-receipt']
 db.execute('INSERT INTO observation VALUES(?,?,?,?,?,?,?,?,?,?,?)',e);deny(e)
 def alter(**kw):
  names=['id','sample','session','transcript_ref','revision','mode','cp','alignment','outcome','provenance','receipt']
  d=dict(zip(names,e));d.update(kw);return list(d.values())
 deny(alter(id='o2',mode='whisper',alignment='align2',receipt='r2'))
 deny(alter(id='o3',sample='different',cp=55204,receipt='r3'))
 deny(alter(id='o4',sample='different',provenance='SYNTHETIC_ONLY',receipt='r4'))
 deny(alter(id='o5',sample='different'))
 db.execute("INSERT INTO synthetic_metric VALUES('fixture-generated','whisper',10,2,'SYNTHETIC_ONLY')")
 assert db.execute("SELECT match_sessions,status FROM coverage WHERE cp=44032 AND mode='normal'").fetchone()==(1,'OBSERVED_REVIEW_ONLY')
 assert db.execute("SELECT match_sessions,status FROM coverage WHERE cp=44032 AND mode='whisper'").fetchone()==(0,'UNVERIFIED')
 db.commit();db.close()
 try:build(p)
 except AssertionError:pass
 else:raise AssertionError('existing evidence must not be overwritten')
 print('PASS: 11172 Unicode NFC/NFD round trips, 33516 zero-evidence slots, deterministic/idempotent seed, integrity/FK/unique/sample/mode isolation, synthetic excluded, existing evidence preserved')
