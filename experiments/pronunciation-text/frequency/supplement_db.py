#!/usr/bin/env python3
"""Add standalone spelling-priority metadata to an exact starter-copy; never modify original."""
import sys,sqlite3,json,hashlib,shutil,tempfile
from pathlib import Path
if len(sys.argv)!=5 or sys.argv[1]!="--run":
    print("Usage: python3 supplement_db.py --run EXACT_STARTER SYLLABUS_JSON NEW_DB")
    raise SystemExit(0 if len(sys.argv)==1 else 2)
src,sy,out=map(Path,sys.argv[2:])
hashfile=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
# Physical SQLite page bytes may vary across runner SQLite versions; pin exact logical
# starter builder/schema and compare to its deterministic fresh output on this runtime.
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"starter"))
from build import build as build_starter
starter_hash=hashfile(src)
with tempfile.TemporaryDirectory() as t:
    fresh=Path(t)/"fresh.sqlite";build_starter(fresh);assert hashfile(fresh)==starter_hash
assert hashfile(sy)=="4f46bda8e442ce7f219cd8395f4c5eafb3a687841a5c176d8938868d6b23ee22"
r=json.loads(sy.read_text(encoding='utf-8'));assert not r["acoustic_evidence"] and not r["error_evidence"]
assert out.resolve()!=src.resolve() and not out.exists()
def open_ro(p):return sqlite3.connect(p.resolve().as_uri()+"?mode=ro",uri=True)
def snapshot(db):
    defs=db.execute("SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name").fetchall()
    tabs={name:db.execute('SELECT * FROM "'+name+'" ORDER BY 1,2').fetchall() if name not in ["mode","sample_binding"] else db.execute('SELECT * FROM "'+name+'" ORDER BY 1').fetchall() for t,name,_,_ in defs if t=="table"}
    return defs,tabs
orig=open_ro(src)
try:defs,tables=snapshot(orig)
finally:orig.close()
def build(p):
    assert not p.exists()
    shutil.copyfile(src,p)
    d=sqlite3.connect(p)
    try:
        d.execute("PRAGMA foreign_keys=ON")
        d.executescript("""
        CREATE TABLE course_source(id TEXT PRIMARY KEY, corpus TEXT NOT NULL, revision TEXT NOT NULL, source_path TEXT NOT NULL,
            license TEXT NOT NULL, source_sha256 TEXT NOT NULL, sentence_count INTEGER NOT NULL,
            recording_rows INTEGER NOT NULL, hangul_tokens INTEGER NOT NULL, observed_syllables INTEGER NOT NULL,
            metadata_json TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE course_priority(spelling TEXT PRIMARY KEY REFERENCES syllable(spelling),
            source_id TEXT NOT NULL REFERENCES course_source(id), frequency_rank INTEGER UNIQUE,
            token_count INTEGER NOT NULL CHECK(token_count>=0), sentence_count INTEGER NOT NULL CHECK(sentence_count>=0 AND sentence_count<=token_count),
            course_stage TEXT NOT NULL, cumulative_fraction REAL,
            CHECK((frequency_rank IS NULL AND token_count=0 AND sentence_count=0 AND cumulative_fraction IS NULL)
               OR (frequency_rank>0 AND token_count>0 AND sentence_count>0 AND cumulative_fraction>0 AND cumulative_fraction<=1))) WITHOUT ROWID;
        CREATE VIEW course_by_mode AS SELECT s.cp,p.spelling,x.mode,p.frequency_rank,p.token_count,p.sentence_count,p.course_stage,p.source_id
          FROM course_priority p JOIN syllable s USING(spelling) JOIN slot x USING(cp);
        """)
        q=r["source"]
        d.execute("INSERT INTO course_source VALUES(?,?,?,?,?,?,?,?,?,?,?)",("fleurs_ko_train",q["repo"],q["revision"],q["path"],q["license"],q["sha256"],q["independent_sentence_ids"],q["recording_rows"],r["hangul_tokens"],r["observed_syllables"],json.dumps(q,sort_keys=True,separators=(',',':'))))
        d.executemany("INSERT INTO course_priority VALUES(?,?,?,?,?,?,?)",[(x["syllable"],"fleurs_ko_train",x["frequency_rank"],x["token_count"],x["sentence_count"],x["course_stage"],x["cumulative_fraction"]) for x in r["course"]])
        d.commit()
        assert d.execute("PRAGMA integrity_check").fetchone()==("ok",)
        assert not d.execute("PRAGMA foreign_key_check").fetchall()
        defs2,tables2=snapshot(d)
        assert all(z in defs2 for z in defs)
        assert all(tables2[k]==v for k,v in tables.items())
        assert d.execute("SELECT count(*) FROM syllable").fetchone()==(11172,)
        assert d.execute("SELECT count(*) FROM slot").fetchone()==(33516,)
        assert d.execute("SELECT count(*) FROM coverage WHERE status='UNVERIFIED' AND match_sessions=0 AND mismatch_sessions=0").fetchone()==(33516,)
        for t in ("observation","sample_binding","synthetic_metric"):assert d.execute("SELECT count(*) FROM "+t).fetchone()==(0,)
        assert d.execute("SELECT count(*) FROM course_priority").fetchone()==(11172,)
        assert d.execute("SELECT count(*),sum(token_count) FROM course_priority WHERE frequency_rank IS NOT NULL").fetchone()==(1022,59411)
        assert d.execute("SELECT count(*) FROM course_priority WHERE frequency_rank IS NULL").fetchone()==(10150,)
        assert d.execute("SELECT count(*) FROM course_by_mode").fetchone()==(33516,)
        assert sorted(d.execute("SELECT mode,count(*),count(frequency_rank) FROM course_by_mode GROUP BY mode").fetchall())==[('fast1.5_pitch_preserved',11172,1022),('normal',11172,1022),('whisper',11172,1022)]
        assert d.execute("SELECT spelling,token_count,sentence_count FROM course_priority ORDER BY frequency_rank NULLS LAST LIMIT 10").fetchall()==[(x["syllable"],x["token_count"],x["sentence_count"]) for x in r["course"][:10]]
        assert dict(d.execute("SELECT course_stage,count(*) FROM course_priority GROUP BY course_stage").fetchall())==r["stage_counts"]
    finally:d.close()
build(out)
with tempfile.TemporaryDirectory() as z:
    duplicate=Path(z)/"duplicate.sqlite";build(duplicate);assert hashfile(duplicate)==hashfile(out)
assert hashfile(src)==starter_hash
print("PASS: original schema/tables identical, integrity/FK, 11172/33516 zero evidence, shared 3-mode course, 1022 ranked/10150 null, exact deterministic copy",hashfile(out))
