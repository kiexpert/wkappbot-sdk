"""Execute the exact Android query strings against a private, temporary SQLite DB."""
import pathlib
import re
import sqlite3
import tempfile
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing

root = pathlib.Path(__file__).resolve().parents[1]
src = root / "app/src/main/java/kr/kivilab/appbot/ui/DictationArchiveSql.java"
sql = dict(re.findall(r'static final String (\w+) = "([^"]*)";', src.read_text(encoding="utf-8")))
count = 0

def check(expect, condition):
    global count
    assert condition, expect
    count += 1

with tempfile.TemporaryDirectory() as directory:
    path = pathlib.Path(directory) / "transcript.db"
    # The transaction context commits/rolls back; closing also releases the Windows file handle.
    with closing(sqlite3.connect(path)) as conn, conn:
        for key in ("CREATE", "ORDER_INDEX", "IME_INDEX"):
            conn.execute(sql[key])
        def add(s, n, at, text, eligible):
            return conn.execute(sql["INSERT"], (s, n, at, text, eligible, s, n)).rowcount
        def edit(s, n, revision, text):
            return conn.execute(sql["EDIT"], (text, s, n, revision, text)).rowcount
        check("append", add("a", 1, 100, "원문 API", 0) == 1)
        check("duplicate no-op", add("a", 1, 400, "덮어쓰기 금지", 1) == 0)
        check("same sequence in another session", add("b", 1, 101, "정확한 CI", 1) == 1)
        check("uncertain excluded from IME", len(conn.execute(sql["SELECT_IME"]).fetchall()) == 1)
        check("archive preserves order and original", conn.execute(sql["SELECT_RECENT"], (7,)).fetchall()[-1][2:4] == (100, "원문 API"))
        check("no-op edit", edit("a", 1, 0, "원문 API") == 0)
        check("explicit edit saved", edit("a", 1, 0, "수정한 API") == 1)
        check("stale edit refused", edit("a", 1, 0, "옛 편집창") == 0)
        check("owner edit now eligible", conn.execute(sql["SELECT_IME"]).fetchall()[-1][3:] == ("원문 API", 0, "수정한 API", 1))
    with closing(sqlite3.connect(path)) as conn, conn:
        check("reopen retains correction", conn.execute(sql["SELECT_RECENT"], (7,)).fetchall()[-1][-2:] == ("수정한 API", 1))

    def compete(text):
        with closing(sqlite3.connect(path)) as db, db:
            return db.execute(sql["EDIT"], (text, "a", 1, 1, text)).rowcount
    with ThreadPoolExecutor(max_workers=2) as pool:
        check("exactly one concurrent edit wins", sorted(pool.map(compete, ("수정 A", "수정 B"))) == [0, 1])
    with closing(sqlite3.connect(path)) as conn, conn:
        for i in range(2, 18):
            add("a", i, 100+i, "한국어 GPU", 1)
        values = conn.execute(sql["SELECT_IME"]).fetchall()
        check("at most nine newest eligible", len(values) == 9 and values[0][1] == 17 and values[-1][1] == 9)
        check("older archive retained", len(conn.execute(sql["SELECT_RECENT"], (100,)).fetchall()) == 18)
        conn.execute(sql["DELETE_SESSION"], ("a",))
        check("delete scoped to one session", [row[0] for row in conn.execute(sql["SELECT_RECENT"], (100,))] == ["b"])
        check("stale revision after deletion cannot recreate", edit("a", 1, 2, "복구 시도") == 0)
    with closing(sqlite3.connect(path)) as conn, conn:
        add("approval", 1, 200, "확인한 문장", 0)
        add("approval", 2, 201, "확인 안 한 문장", 0)
        approve = lambda key, rev, text: conn.execute(sql["APPROVE"], ("approval", key, rev, text)).rowcount
        check("wrong revision cannot approve", approve(1, 2, "확인한 문장") == 0)
        check("different original cannot approve", approve(1, 0, "다른 문장") == 0)
        check("explicit approval", approve(1, 0, "확인한 문장") == 1)
        check("approval idempotent", approve(1, 1, "확인한 문장") == 0)
        check("only approved original is exposed, correct revision",
              [row[1:7] for row in conn.execute(sql["SELECT_IME"]) if row[0] == "approval"] ==
              [(1, 200, "확인한 문장", 1, None, 1)])
# Exact production query: selected row gate, current revisions, per-session votes and bounded read.
with closing(sqlite3.connect(":memory:")) as db, db:
    db.execute(sql["CREATE"])
    def row(session, seq, spoken, original="가", eligible=0):
        db.execute(sql["INSERT"], (session, seq, spoken, original, eligible, session, seq))
    def change(session, seq, rev, text):
        return db.execute(sql["EDIT"], (text, session, seq, rev, text)).rowcount
    def read(rev=0, original="가", spoken=1):
        return db.execute(sql["REVIEW_ALTERNATIVES"], ("selected",0,spoken,rev,original)).fetchall()
    row("selected",0,1)
    row("automatic",0,2,eligible=1)
    check("automatic caption is not evidence", read()==[(0,0,None,None)])
    check("exact selected key and original required", read(original="나")==[] and read(spoken=2)==[])
    for session,seq,spoken,text in [("one",0,3,"나"),("one",1,4,"나"),("two",0,5,"나"),
                                    ("three",0,6,"다"),("conflict",0,7,"다"),("conflict",1,8,"나")]:
        row(session,seq,spoken)
        assert change(session,seq,0,text)==1
    row("retain",0,9)
    db.execute(sql["APPROVE"], ("retain",0,0,"가"))
    check("one session vote, conflict denominator, unchanged approval", read()==[(5,1,"나",2),(5,1,"가",1),(5,1,"다",1)])
    row("unrelated",0,10,"아")
    change("unrelated",0,0,"어")
    check("other original excluded", read()==[(5,1,"나",2),(5,1,"가",1),(5,1,"다",1)])
    # Additional equal frequency alternatives are bounded deterministically by latest spoken time.
    for s,t,a in [("b4",11,"라"),("b5",12,"마"),("b6",13,"바")]:
        row(s,0,t);change(s,0,0,a)
    check("top three bounded with deterministic recency tie-break", read()==[(8,1,"나",2),(8,1,"바",1),(8,1,"마",1)])
    check("stale edit rejected", change("two",0,5,"다")==0)
    check("current revision replaces evidence", change("two",0,1,"다")==1 and read()[0][2:] == ("다",2))
    # A selected row's own revision change invalidates older query; selection must be current.
    change("selected",0,0,"나")
    check("stale selected revision excluded", read()==[] and len(read(1))==3)
    db.execute(sql["DELETE_SESSION"], ("selected",))
    check("deleted selection excluded", read(1)==[])
    # Interrupt an actual SQLite query without touching committed evidence.
    row("selected",0,20)
    before=db.execute("SELECT COUNT(*) FROM transcript_final").fetchone()
    db.set_progress_handler(lambda:1,1)
    try:
        read(spoken=20)
    except sqlite3.OperationalError as exc:
        check("query interruption is surfaced", "interrupt" in str(exc).lower())
    else:
        raise AssertionError("expected interruption")
    finally:
        db.set_progress_handler(None,0)
    check("interrupt leaves existing rows intact", db.execute("SELECT COUNT(*) FROM transcript_final").fetchone()==before)
print(f"DICTATION SQLITE RESULT {count}/31")
