"""Hash-validated synthetic candidate mappings, never human accuracy evidence."""
import argparse,json,hashlib,sqlite3
from pathlib import Path
from normal_tts import inspect
MODES={'normal':'normal.jsonl','whisper':'whisper.jsonl','fast1.5_pitch_preserved':'fast.jsonl'}
SCHEMA="""CREATE TABLE candidate(cp INTEGER NOT NULL,text TEXT NOT NULL,mode TEXT NOT NULL,token TEXT NOT NULL,wav_sha256 TEXT NOT NULL,source_sha256 TEXT NOT NULL,sample_count INTEGER NOT NULL,peak INTEGER NOT NULL,source TEXT NOT NULL,voice TEXT NOT NULL,metadata TEXT NOT NULL,provenance TEXT NOT NULL CHECK(provenance='SYNTHETIC_ONLY'),verified INTEGER NOT NULL CHECK(verified=0),PRIMARY KEY(cp,mode));
CREATE INDEX candidate_token ON candidate(mode,token);
"""
def init(path):
    if path.exists():raise FileExistsError(path)
    c=sqlite3.connect(path);c.executescript(SCHEMA);return c
def ingest(c,root,mode):
    root=root.resolve()
    for line in (root/MODES[mode]).read_text(encoding='utf8').splitlines():
        r=json.loads(line);cp=int(r['cp'])
        if not 44032<=cp<=55203 or r['text']!=chr(cp) or r['mode']!=mode or r['source']!='espeak-ng':raise ValueError('bad fixture identity')
        p=root/'audio'/f'{cp}.wav'
        if r['wav']!=f'audio/{cp}.wav' or p.resolve().parent!=root/'audio' or hashlib.sha256(p.read_bytes()).hexdigest()!=r['wav_sha256']:raise ValueError('wav hash mismatch')
        n,token,peak=inspect(p)
        if peak<32: raise ValueError('silent fixture')
        for key, value in [('sample_count',n),('live_token',token),('peak',peak)]:
            if key in r and r[key]!=value:raise ValueError('stale waveform metadata: '+key)
            r[key]=value
        if mode=='fast1.5_pitch_preserved' and r.get('tempo')!=1.5:raise ValueError('invalid retiming')
        c.execute('INSERT INTO candidate VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',(cp,chr(cp),mode,token,r['wav_sha256'],r['source_sha256'],n,peak,r['source'],r['voice'],json.dumps(r,ensure_ascii=False,sort_keys=True),'SYNTHETIC_ONLY',0))
def aggregate(root,out):
    with init(out) as c:
        for p in sorted(root.glob('**/mapping.sqlite')):
            with sqlite3.connect(p) as src:
                c.executemany('INSERT INTO candidate VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)',src.execute('SELECT * FROM candidate'))
        report=dict(c.execute('SELECT mode,COUNT(*) FROM candidate GROUP BY mode'))
        print(json.dumps({'synthetic_candidates':report,'human_verified':0},sort_keys=True))
        if report!={m:11172 for m in MODES}:raise ValueError('incomplete synthesis: do not mark full coverage')
        assert c.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
        # Multiple syllables can collide at the same token; never select an unverified winner.
        c.execute('CREATE VIEW candidates_by_token AS SELECT mode,token,cp,text,verified FROM candidate')
        print('distinct tokens by mode',c.execute('SELECT mode,count(distinct token) from candidate group by mode').fetchall())
def main():
    p=argparse.ArgumentParser();p.add_argument('--output',type=Path,required=True);p.add_argument('--normal',type=Path);p.add_argument('--whisper',type=Path);p.add_argument('--fast',type=Path);p.add_argument('--aggregate',type=Path);a=p.parse_args()
    if a.aggregate:aggregate(a.aggregate,a.output);return
    with init(a.output) as c:
        for path,mode in [(a.normal,'normal'),(a.whisper,'whisper'),(a.fast,'fast1.5_pitch_preserved')]:
            if path:ingest(c,path,mode)
        print('synthetic mapped',c.execute('SELECT mode,count(*) FROM candidate GROUP BY mode').fetchall())
if __name__=='__main__':main()
