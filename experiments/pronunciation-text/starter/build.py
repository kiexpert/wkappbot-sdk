import pathlib,sqlite3,unicodedata,sys,hashlib,tempfile
from contextlib import closing
P=pathlib.Path(__file__).resolve().parent
def build(p):
 p=pathlib.Path(p)
 if p.exists():
  with closing(sqlite3.connect(p)) as db, db:
   assert db.execute('PRAGMA integrity_check').fetchone()==('ok',)
   assert db.execute('SELECT count(*) FROM syllable').fetchone()==(11172,)
   assert db.execute('SELECT count(*) FROM slot').fetchone()==(33516,)
   assert db.execute('SELECT count(*) FROM observation').fetchone()==(0,), 'refuse to overwrite later evidence'
   assert db.execute('SELECT count(*) FROM synthetic_metric').fetchone()==(0,)
  return
 with closing(sqlite3.connect(p)) as db, db:
  db.execute('PRAGMA foreign_keys=ON');db.executescript((P/'schema.sql').read_text(encoding='utf-8'))
  rows=[]
  for cp in range(0xAC00,0xD7A4):
   k=cp-0xAC00;o=k//588;v=(k%588)//28;f=k%28;on=chr(0x1100+o);vo=chr(0x1161+v);fi=chr(0x11A7+f) if f else None
   assert unicodedata.normalize('NFD',chr(cp))==on+vo+(fi or '')
   rows.append((cp,chr(cp),o,v,f,on,vo,fi))
  db.executemany('INSERT INTO syllable VALUES(?,?,?,?,?,?,?,?)',rows)
  db.executemany('INSERT INTO mode VALUES(?,?)',[('normal','일반'),('whisper','속삭임'),('fast1.5_pitch_preserved','1.5배속')])
  db.execute('INSERT INTO slot SELECT cp,id FROM syllable CROSS JOIN mode ORDER BY cp,id')
  db.commit();assert db.execute('PRAGMA integrity_check').fetchone()==('ok',);assert not db.execute('PRAGMA foreign_key_check').fetchall()
if __name__=='__main__':
 if len(sys.argv)>1:
  p=pathlib.Path(sys.argv[1]);build(p);print(hashlib.sha256(p.read_bytes()).hexdigest(),p)
 else:
  with tempfile.TemporaryDirectory() as tmp:
   p=pathlib.Path(tmp)/'hangul-pronunciation-starter.sqlite';build(p);print(hashlib.sha256(p.read_bytes()).hexdigest(),'temporary starter verified')
