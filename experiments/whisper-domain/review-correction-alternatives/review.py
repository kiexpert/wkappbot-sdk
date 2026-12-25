#!/usr/bin/env python3
"""Synthetic-only correction alternative review. No live provider, audio, export or persistence."""
import sys
if sys.argv[1:]!=["--test"]:
    print("Usage: python3 review.py --test")
    raise SystemExit(0 if not sys.argv[1:] else 2)
import sqlite3,json
# Exact current archive row schema read from official-main snapshot.
CREATE="CREATE TABLE IF NOT EXISTS transcript_final (session_key TEXT NOT NULL, sentence_seq INTEGER NOT NULL CHECK(sentence_seq>=0), spoken_at INTEGER NOT NULL CHECK(spoken_at>=0), original_text TEXT NOT NULL CHECK(length(original_text) BETWEEN 1 AND 4000), eligible INTEGER NOT NULL CHECK(eligible IN (0,1)), edit_text TEXT CHECK(edit_text IS NULL OR length(edit_text) BETWEEN 1 AND 4000), revision INTEGER NOT NULL DEFAULT 0 CHECK(revision>=0), PRIMARY KEY(session_key,sentence_seq))"
EDIT="UPDATE transcript_final SET edit_text=?,revision=revision+1 WHERE session_key=? AND sentence_seq=? AND revision=? AND coalesce(edit_text,original_text)<>?"
APPROVE="UPDATE transcript_final SET eligible=1,revision=revision+1 WHERE session_key=? AND sentence_seq=? AND revision=? AND eligible=0 AND edit_text IS NULL AND original_text=?"
# Use current revision only. Repeated same session supplies at most one vote.
# Explicit reviewed unchanged rows are counter-evidence; automatic eligible revision=0 excluded.
COMMON="""WITH reviewed AS (
 SELECT session_key, COALESCE(edit_text,original_text) AS alternative, spoken_at
 FROM transcript_final
 WHERE original_text=? AND revision>0
   AND (edit_text IS NOT NULL OR eligible=1)
), sessions AS (
 SELECT session_key, MIN(alternative) AS alternative, COUNT(DISTINCT alternative) AS n,
        MAX(spoken_at) AS latest_spoken
 FROM reviewed GROUP BY session_key
) """
TOTAL=COMMON+"SELECT COUNT(*),COALESCE(SUM(n<>1),0) FROM sessions"
RANK=COMMON+"""SELECT alternative,COUNT(*) AS support,MAX(latest_spoken) AS last_spoken
 FROM sessions WHERE n=1 GROUP BY alternative
 ORDER BY support DESC,last_spoken DESC,alternative COLLATE BINARY"""
def rank(db,original):
    if not original or len(original)>4000:return None
    # Single local read transaction, no new retention, no persisted mappings.
    # In a live app use one immutable existing archive snapshot; not wired.
    assert not db.in_transaction
    db.execute("BEGIN")
    try:
        total,conflicts=db.execute(TOTAL,(original,)).fetchone()
        rows=db.execute(RANK,(original,)).fetchall()
        assert sum(x[1] for x in rows)<=total-conflicts
        candidates=[dict(alternative=a,sessions=s,latest_spoken=t,support_fraction=s/total) for a,s,t in rows]
        # Descriptive support, not acoustic correctness or probability. Recency only presentation tie-break.
        suggested=(candidates[0]["alternative"] if candidates and candidates[0]["sessions"]>=2 and candidates[0]["sessions"]*2>total else None)
        return dict(total_sessions=total,conflicted_sessions=conflicts,candidates=candidates,review_suggestion=suggested)
    finally:db.rollback()
db=sqlite3.connect(":memory:");db.execute(CREATE)
def add(s,q,t,original="가",eligible=0,edited=None,revision=0):
    db.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",(s,q,t,original,eligible,edited,revision));db.commit()
def edit(s,q,rev,a):
    n=db.execute(EDIT,(a,s,q,rev,a)).rowcount;db.commit();return n
def approve(s,q,rev,o):
    n=db.execute(APPROVE,(s,q,rev,o)).rowcount;db.commit();return n
def check(v):assert v
checks=0
def ck(v):
    global checks;check(v);checks+=1
add("auto",0,1,eligible=1);ck(rank(db,"가")["total_sessions"]==0)
for s,q,t,a in [("one",0,2,"나"),("one",1,3,"나"),("two",0,4,"나"),("three",0,5,"다"),("mixed",0,6,"다"),("mixed",1,7,"나")]:
    add(s,q,t);ck(edit(s,q,0,a)==1)
add("retain",0,8);ck(approve("retain",0,0,"가")==1)
x=rank(db,"가")
ck(x["total_sessions"]==5 and x["conflicted_sessions"]==1)
ck([(a["alternative"],a["sessions"]) for a in x["candidates"]]==[("나",2),("가",1),("다",1)])
ck(x["review_suggestion"] is None and x["candidates"][0]["support_fraction"]==.4)
for s,t in [("four",9),("five",10)]:
    add(s,0,t);ck(edit(s,0,0,"나")==1)
x=rank(db,"가")
ck(x["review_suggestion"]=="나" and x["candidates"][0]["sessions"]==4 and x["total_sessions"]==7)
# Stale UI edit fails, real revised correction replaces old vote, does not accumulate.
ck(edit("five",0,0,"다")==0)
ck(edit("five",0,1,"다")==1)
x=rank(db,"가")
ck(x["review_suggestion"] is None and x["total_sessions"]==7 and x["candidates"][0]["sessions"]==3)
# Explicit edit back to original counts unchanged as alternative, not new evidence.
ck(edit("five",0,2,"가")==1)
ck(rank(db,"가")["candidates"][0]["sessions"]==3)
# Revision deletion / archive removal reflected immediately, no stale aggregate storage.
db.execute("DELETE FROM transcript_final WHERE session_key='mixed'");db.commit()
ck(rank(db,"가")["total_sessions"]==6 and rank(db,"가")["conflicted_sessions"]==0)
# Same-session repetition cannot manufacture an independent majority.
for q in range(2,7):add("one",q,20+q,edited="나",revision=1)
ck(rank(db,"가")["candidates"][0]["sessions"]==3 and rank(db,"가")["review_suggestion"] is None)
# Tie by recency only display. No preference from that tie.
for s,t,a in [("a",100,"가"),("b",101,"나"),("c",102,"가"),("d",103,"나")]:add(s,0,t,original="다",edited=a,revision=1)
x=rank(db,"다")
ck(x["candidates"][0]["alternative"]=="나" and x["review_suggestion"] is None)
ck(rank(db,"미상")["candidates"]==[])
# No additional database rows, tables, acoustic labels, or text values returned to output.
ck(db.execute("SELECT COUNT(*) FROM sqlite_master WHERE type='table'").fetchone()==(1,))
print(json.dumps(dict(assertions=checks,live_provider=False,stores_new_evidence=False,exported_text=False,
    policy="review only; whole text alternatives, not pronunciation/phonetic mappings")))
