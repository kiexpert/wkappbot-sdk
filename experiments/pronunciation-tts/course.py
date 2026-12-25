"""Rebuild a deterministic full course from the pinned FLEURS spelling prior."""
import csv
import sqlite3
from pathlib import Path
import sys
def build(dst):
    dst=Path(dst)
    if dst.exists(): raise FileExistsError(dst)
    rows=list(csv.DictReader(Path(__file__).with_name('priority.csv').open()))
    prior={int(r['cp']): (int(r['frequency_rank']),int(r['token_count'])) for r in rows}
    if len(prior)!=1022 or sum(n for _,n in prior.values())!=59411 or sorted(k for k,_ in prior.values())!=list(range(1,1023)): raise ValueError('invalid spelling prior')
    with sqlite3.connect(dst) as c:
        c.executescript("CREATE TABLE course_priority(cp INTEGER PRIMARY KEY,spelling TEXT UNIQUE,frequency_rank INTEGER UNIQUE, token_count INTEGER); CREATE TABLE mode(id TEXT PRIMARY KEY); INSERT INTO mode VALUES ('normal'),('whisper'),('fast1.5_pitch_preserved'); CREATE VIEW course_by_mode AS SELECT p.*,m.id AS mode FROM course_priority p CROSS JOIN mode m;")
        c.executemany("INSERT INTO course_priority VALUES(?,?,?,?)",[(cp,chr(cp),*prior.get(cp,(None,0))) for cp in range(44032,55204)])
        if c.execute("select count(*) from course_by_mode").fetchone()[0]!=33516: raise ValueError('invalid course')
if __name__=='__main__': build(sys.argv[1])
