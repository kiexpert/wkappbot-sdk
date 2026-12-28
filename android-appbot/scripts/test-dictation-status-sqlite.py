"""Read only the exact bounded status query against synthetic text, no real transcript."""
import pathlib, re, sqlite3
src=pathlib.Path(__file__).resolve().parents[1]/"app/src/main/java/kr/kivilab/appbot/ui/DictationArchiveSql.java"
sql=dict(re.findall(r'static final String (\w+) = "([^"]*)";',src.read_text()))
db=sqlite3.connect(":memory:")
for key in ("CREATE","ORDER_INDEX","IME_INDEX"): db.execute(sql[key])
def counts(): return db.execute(sql["STATUS_COUNTS"]).fetchone()
assert counts()==(0,0,0)
for i in range(12):
    db.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",("synthetic",i,i,"test-only",int(i%2==0),None,0))
assert counts()==(9,5,6)
db.execute("UPDATE transcript_final SET edit_text='test edit' WHERE sentence_seq=11")
assert counts()==(9,4,7)
db.execute("UPDATE transcript_final SET eligible=1 WHERE sentence_seq=9")
assert counts()==(9,3,8)
for i in range(12,40):
    db.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",("synthetic",i,i,"test-only",1,None,0))
assert counts()==(9,0,9)
assert all("original_text" not in (x[0] or "") for x in db.execute(sql["STATUS_COUNTS"]).description)
assert any("transcript_final_order" in row[-1] for row in db.execute("EXPLAIN QUERY PLAN "+sql["STATUS_COUNTS"]))
print("DICTATION STATUS SQLITE RESULT 7/7")
