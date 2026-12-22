#!/usr/bin/env python3
"""Actual production SQLite statements against synthetic full-history fixture."""
import pathlib
import re
import sqlite3
import tempfile

src = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/java/kr/kivilab/appbot/ui/DictationArchiveSql.java"
sql = dict(re.findall(r'static final String (\w+) = "([^"]*)";', src.read_text(encoding="utf-8")))
PAGE = 100
checks=0

def check(value):
    global checks
    assert value
    checks+=1

def key(row):
    return row[0],row[1],row[2]
def params(row):
    s,n,t,*_ = row
    return (t,t,t,s,s,n)
def page(db, anchor=None, older=True):
    if anchor is None:
        raw=db.execute(sql["SELECT_RECENT"],(PAGE+1,)).fetchall()
    else:
        raw=db.execute(sql["SELECT_OLDER" if older else "SELECT_NEWER"],(*params(anchor),PAGE+1)).fetchall()
    out=raw[:PAGE]
    if anchor is not None and not older: out.reverse()
    if not out: return out,False,False
    return (out, db.execute(sql["HAS_OLDER"],params(out[-1])).fetchone() is not None,
            db.execute(sql["HAS_NEWER"],params(out[0])).fetchone() is not None)
def add(db,s,n,t,text="합성 API",eligible=0):
    db.execute(sql["INSERT"],(s,n,t,text,eligible,s,n))
def expected(db):
    return db.execute("SELECT session_key,sentence_seq,spoken_at,original_text,eligible,edit_text,revision FROM transcript_final ORDER BY spoken_at DESC,session_key,sentence_seq DESC").fetchall()
with tempfile.TemporaryDirectory() as tmp:
    path=pathlib.Path(tmp)/"synthetic-history.db"
    with sqlite3.connect(path) as db:
        for name in ("CREATE","ORDER_INDEX","IME_INDEX"): db.execute(sql[name])
        # Many ties across sessions and same-session sequences; no timestamp-only cursor.
        for s in range(8):
            for n in range(720):
                add(db, f"fixture-{s}",n,1000+n//4,eligible=int(n%17==0))
        original=expected(db)
        check(len(original)==5760)
        seen=[];anchor=None;pages=0
        while True:
            rows,older,newer=page(db,anchor)
            check(len(rows)<=PAGE)
            check(newer==(anchor is not None))
            seen.extend(rows); pages+=1
            if not older: break
            anchor=rows[-1]
        check(pages==58 and seen==original)
        check(len(set(map(key,seen)))==5760)
        # Walk in the reverse direction; cursor points to the nearest previous page.
        backwards=rows.copy();anchor=rows[0]
        while True:
            rows,older,newer=page(db,anchor,False)
            backwards=rows+backwards
            if not newer: break
            anchor=rows[0]
        check(backwards==original)
        # Late appends don't move an already anchored older page.
        first,_,_=page(db); anchor=first[-1]
        before,_,_=page(db,anchor)
        for n in range(25): add(db,"new",n,5000+n)
        check(page(db,anchor)[0]==before)
        check(page(db)[0][0][0]=="new")
        # Revision-only editing preserves keyset identity and exact historical text.
        selected=before[-1]
        s,n,t,*_=selected
        check(db.execute(sql["EDIT"],("changed",s,n,0,"changed")).rowcount==1)
        check(db.execute(sql["EDIT"],("stale",s,n,0,"stale")).rowcount==0)
        after=page(db,anchor)[0]
        check([key(x) for x in after]==[key(x) for x in before])
        check(after[-1][3:]==(selected[3],selected[4],"changed",1))
        # Cursor remains safe even if its exact row was deleted.
        db.execute("DELETE FROM transcript_final WHERE session_key=? AND sentence_seq=?",anchor[:2])
        check(page(db,anchor)[0]==after)
        check(len(db.execute(sql["SELECT_IME"]).fetchall())==9)
        check(len(db.execute(sql["SELECT_RECENT"],(9,)).fetchall())==9)
        for name in ("SELECT_OLDER","SELECT_NEWER"):
            query_plan=db.execute("EXPLAIN QUERY PLAN "+sql[name],(*params(anchor),PAGE+1)).fetchall()
            check(any("SEARCH" in row[-1] and "transcript_final_order" in row[-1] for row in query_plan))
    with sqlite3.connect(path) as db:
        check(db.execute("SELECT count(*) FROM transcript_final").fetchone()[0]==5784)
        check(len(page(db)[0])==100)
        check(db.execute("SELECT original_text,edit_text,revision FROM transcript_final WHERE session_key=? AND sentence_seq=?",(s,n)).fetchone()==(selected[3],"changed",1))
print(f"DICTATION HISTORY PAGINATION PASS {checks} checks; 5760 rows, 58 pages both directions, newest append/old edit/delete cursor/reopen/index seek/latest9/IME9")
