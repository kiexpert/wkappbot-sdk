"""Read-only official index audit and isolated in-memory lookup benchmark. No release or write."""
import argparse, hashlib, json, shutil, sqlite3, tempfile, time
from pathlib import Path
from statistics import median
def plan(c,q,p): return [r[3] for r in c.execute('EXPLAIN QUERY PLAN '+q,p)]
def run(c,q,params,rounds=3):
    out=[]; ms=[]
    for _ in range(rounds):
        for p in params:
            start=time.perf_counter_ns()
            out.append(c.execute(q,p).fetchall())
            ms.append((time.perf_counter_ns()-start)/1e6)
    return out,{'n':len(ms),'median_ms':median(ms),'p95_ms':sorted(ms)[int(.95*(len(ms)-1))]}
def disk_review(src,c,q,params,expected):
    # Clone official V1 only to an isolated temporary file. Never write the release.
    with tempfile.TemporaryDirectory(prefix='rank15-index-review-') as td:
        path=Path(td)/'review.sqlite'
        shutil.copyfile(src,path)
        with sqlite3.connect(path.as_uri(),uri=True) as d:
            before_plan=plan(d,q,params[0]); before,ta=run(d,q,params)
            assert before==expected
            index_sql='CREATE INDEX review_exact_lookup ON tokens(frames_sha256,lang,mode,label,id)'
            d.execute(index_sql); d.commit()
            after_plan=plan(d,q,params[0]); after,tb=run(d,q,params)
            assert before==after
            # Exact rows, metadata and table definitions, both directions, no table added.
            d.execute('ATTACH DATABASE ? AS orig',(src.as_uri()+'?mode=ro&immutable=1',))
            differences={}
            for t in ('tokens','pool_meta','sqlite_sequence'):
                differences[t]=[d.execute(f'SELECT count(*) FROM (SELECT * FROM {a}.{t} EXCEPT SELECT * FROM {b}.{t})').fetchone()[0]
                    for a,b in (('main','orig'),('orig','main'))]
            tables=lambda ns:d.execute(f"SELECT name,sql FROM {ns}.sqlite_master WHERE type='table' ORDER BY name").fetchall()
            assert tables('main')==tables('orig')
            assert all(x==[0,0] for x in differences.values())
            assert d.execute('PRAGMA integrity_check').fetchone()==('ok',)
            assert not d.execute('PRAGMA foreign_key_check').fetchall()
            return dict(index_sql=index_sql,before_plan=before_plan,after_plan=after_plan,
                before_timing=ta,after_timing=tb,timing_scope='same disk-backed SQLite connection; OS cache not flushed; no cold-cache claim',
                rows_identical=True,differences=differences,tables=[n for n,_ in tables('main')],integrity='ok',fk_errors=0,
                no_original_mutation=True,disposable_index_only=True)
def main():
    p=argparse.ArgumentParser();p.add_argument('--run',type=Path);a=p.parse_args()
    if a.run is None:return p.print_help()
    src=a.run.resolve()
    sha=hashlib.file_digest(src.open('rb'),'sha256').hexdigest()
    assert sha=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
    c=sqlite3.connect(src.as_uri()+'?mode=ro&immutable=1',uri=True)
    ddl=c.execute("select sql from sqlite_master where name='tokens'").fetchone()[0]
    indices=c.execute("select name,sql from sqlite_master where type='index' and tbl_name='tokens'").fetchall()
    groups=c.execute("""select frames_sha256,lang,mode,frames_blob,count(*) n,count(distinct label) k
      from tokens where frames_sha256 is not null group by frames_sha256,lang,mode,frames_blob
      order by k desc,n desc,frames_sha256 limit 24""").fetchall()
    params=[r[:4] for r in groups]
    q="select id,label from tokens where frames_sha256=? and lang=? and mode=? and frames_blob=? order by label,id"
    source_plan=plan(c,q,params[0])
    m=sqlite3.connect(':memory:')
    m.execute('create table tokens (id integer primary key,frames_sha256 text,lang text,mode text,frames_blob blob,label text,noise text)')
    m.executemany('insert into tokens values (?,?,?,?,?,?,?)',c.execute('select id,frames_sha256,lang,mode,frames_blob,label,noise from tokens'))
    m.execute('create index idx_tokens_label_mode on tokens(lang,label,mode)')
    m.execute('create index idx_tokens_mode on tokens(lang,mode,noise)')
    m.execute('analyze'); before_plan=plan(m,q,params[0])
    a,ta=run(m,q,params)
    m.execute('create index fixture_exact_lookup on tokens(frames_sha256,lang,mode,label,id)')
    m.execute('analyze'); after_plan=plan(m,q,params[0])
    b,tb=run(m,q,params)
    assert a==b
    fake_hash,lang,mode,blob=params[0]
    assert not m.execute(q,(fake_hash,lang,mode,blob+b'\x00\x00')).fetchall()
    assert all(len(x)>0 for x in b)
    print(json.dumps({'source_sha':sha,'sqlite':sqlite3.sqlite_version,'source_rows':m.execute('select count(*) from tokens').fetchone()[0],
      'source_exact_plan':source_plan,'source_indices':indices,'source_query':q,
      'replay_groups':len(params),'selected_group_rule':'24 highest distinct answer counts then row counts then SHA',
      'timing_scope':'actual rows projected into same RAM table for both arms; no verified counts or ranking change',
      'baseline_plan':before_plan,'baseline_timing':ta,'index_plan':after_plan,'index_timing':tb,
      'all_results_identical':a==b,'wrong_bytes_rejected':True,'unique_answers_max':max(r[5] for r in groups),
      'disk_review':disk_review(src,c,q,params,a),'source_untouched':hashlib.file_digest(src.open('rb'),'sha256').hexdigest()==sha},indent=2))
if __name__=='__main__':main()
