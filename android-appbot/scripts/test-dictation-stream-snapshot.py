"""Actual host SQLite WAL consistency and stream-scale query, synthetic rows only.
This is not Android framework or device latency proof."""
import pathlib, re, sqlite3, tempfile, threading, time, statistics
src=pathlib.Path(__file__).resolve().parents[1]/"app/src/main/java/kr/kivilab/appbot/ui/DictationArchiveSql.java"
sql=dict(re.findall(r'static final String (\w+) = "([^"]*)";',src.read_text()))
with tempfile.TemporaryDirectory() as d:
    p=pathlib.Path(d)/"source.db";q=pathlib.Path(d)/"snapshot.db"
    db=sqlite3.connect(p);assert db.execute("pragma journal_mode=wal").fetchone()[0]=="wal"
    for key in ("CREATE","ORDER_INDEX","IME_INDEX"):db.execute(sql[key])
    payload="한글abc"*400
    db.executemany("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",(("bulk",i,i,payload+str(i),0,None,0) for i in range(1,20001)))
    for i,corrected in enumerate(("fixed","fixed","different")):
        db.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",(f"review{i}",0,i,"conflict",0,corrected,1))
    for i in range(2):
        db.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",(f"repeat{i}",0,i,"repeat",0,"edited",1))
    db.commit();db.close()
    ready=threading.Event();stop=threading.Event();timeline=[];errors=[]
    def writer():
        try:
            w=sqlite3.connect(p,timeout=5);i=20001
            while not stop.is_set():
                t=time.monotonic_ns();w.execute("INSERT INTO transcript_final VALUES(?,?,?,?,?,?,?)",("bulk",i,i,"writer",0,None,0));w.commit();timeline.append((i,time.monotonic_ns(),(time.monotonic_ns()-t)/1e6));i+=1;ready.set();time.sleep(.001)
            w.close()
        except BaseException as e:errors.append(e);ready.set()
    th=threading.Thread(target=writer);th.start();ready.wait();time.sleep(.03)
    reader=sqlite3.connect(p,timeout=5)
    assert reader.execute("pragma journal_mode").fetchone()[0]=="wal"
    lo=time.monotonic_ns();reader.execute("VACUUM INTO ?",(str(q),));hi=time.monotonic_ns();reader.close()
    time.sleep(.03);stop.set();th.join();assert not errors
    with sqlite3.connect(q) as snap:
        n,lo_id,hi_id=snap.execute("SELECT COUNT(*),MIN(sentence_seq),MAX(sentence_seq) FROM transcript_final WHERE session_key='bulk'").fetchone()
        assert n==hi_id and lo_id==1 and snap.execute("pragma integrity_check").fetchone()[0]=="ok"
        # Exact legacy review behavior for ordinary valid text (conflict abstains).
        assert list(snap.execute(sql["REVIEW_AGGREGATE"]))==[("repeat","edited",2)]
        assert snap.execute("SELECT original_text FROM transcript_final WHERE session_key='bulk' AND sentence_seq=20000").fetchone()[0]==payload+"20000"
    before=max((i for i,t,_ in timeline if t<lo),default=20000)
    after=max((i for i,t,_ in timeline if t<=hi),default=20000)
    during=sum(lo<t<=hi for _,t,_ in timeline);assert before<=hi_id<=after
    assert during>0 and timeline[-1][0]>hi_id
    print("PASS host WAL snapshot consistency", "rows",n,"snapshotMiB",round(q.stat().st_size/2**20,2),"writerCommitsDuring",during,"snapshotMs",round((hi-lo)/1e6,2))
