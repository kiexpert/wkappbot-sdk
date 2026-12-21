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
print(f"DICTATION SQLITE RESULT {count}/20")
