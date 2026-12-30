"""Copy-only append of exact fresh 39C3 advisory receipt pairs into existing one-table pool."""
import argparse,collections,hashlib,json,pathlib,shutil,sqlite3,sys
import pool_ingest as pool
from pool_candidate_contract import TECH_ORIGIN,TECH_RATE3_ORIGIN,validate_row
from technical_hint_rows import load_rows,check
H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
PINS=('4e2462f4e23f6d422872623fb9df394fc2f3b6d5321e03b825f9915158c5ef52',
      'd82c6f7895c01bf5b41454b34da62927f1a7a1c0284876c39f88e4fffdc9a5b8')
BASE_ROWS=118142
BASE_SHA='6e68f734fe7e4843011d1af14873f9727d8353352a0c5a8d7ca9b4117ae3ddd6'

def read_db(p):return sqlite3.connect(p.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
def ddl(c):return list(c.execute("select type,name,tbl_name,sql from sqlite_master order by type,name"))
def known(c):
    pcm=set();rank=set();source=set();urls=set();keys=set();ords=set()
    for a,b,blob,ex,key,origin,oid in c.execute('select pcm_sha256,frames_sha256,frames_blob,extra,sha256,origin,origin_row from tokens'):
        if a:pcm.add(a)
        actual=H(blob);rank.add(actual);check(b is None or b==actual,'base rank hash mismatch')
        keys.add(key);ords.add((origin,oid))
        try:e=json.loads(ex or '{}')
        except json.JSONDecodeError:continue
        if not isinstance(e,dict):continue
        for k,v in e.items():
            if not isinstance(v,str):continue
            if k in ('source_sha256','source_audio_sha256','source_file_sha256','source_pcm_sha256','source_sha','source_wav_sha256','origin_audio_sha256','source_media_sha256'):source.add(v)
            if k in ('source_url','source_page','source_media_url','source_page_url'):urls.add(v)
    return pcm,rank,source,urls,keys,ords

def run(base,output,base_sha,pager,printing):
    check(base.resolve()!=output.resolve() and not output.exists(),'new output copy only')
    check(base_sha==BASE_SHA and H(base.read_bytes())==base_sha,'base SHA mismatch')
    rows=[r for p,pin in zip((pager,printing),PINS,strict=True)for r in load_rows(p,pin,four_rate=True)]
    check(len(rows)==236,'unexpected actual row count')
    extra=[json.loads(r['extra'])for r in rows];srcs={e['source_sha256']for e in extra};urls={e['source_url']for e in extra}
    check(len(srcs)==len(urls)==2,'source group mismatch')
    check(all(e['confirmed'] is False and e['auto_accept'] is False and e['lexical_join_eligible'] is False
          and e['training_eligible'] is False and e['standard'] is False and e['verified_hit_increment']==0 and e['source_held'] is False
          and e['source_split']=='TRAIN_HINT' for e in extra),'unsafe row promotion')
    check(all(r['canonical_id'] is None and r['codepoint'] is None and r['label'].startswith('human:') for r in rows),'lexical key rejected')
    rate3=[r for r in rows if r['origin']==TECH_RATE3_ORIGIN];parents={r['sha256']:r for r in rows if r['origin']==TECH_ORIGIN and r['rate_requested']==1.}
    check(len(rate3)==len(parents)==59 and len({r['sha256']for r in rows})==len(rows),'parent/key count mismatch')
    for r in rate3:
        e=json.loads(r['extra']);p=parents[e['parent_row_sha256']];pe=json.loads(p['extra'])
        check((e['parent_pcm_sha256'],e['parent_rank_sha256'],e['parent_sample_count'],e['parent_candidate_sha256'])==
              (p['pcm_sha256'],p['frames_sha256'],pe['sample_count'],pe['candidate_sha256']),'new parent identity mismatch')
        check(e['standard'] is False and e['dependent_variant'] is True and e['independent_new_speaker'] is False,'unsafe rate3 flags')
    s=read_db(base);owned=False;c=None
    try:
        check(s.execute('pragma integrity_check').fetchone()==('ok',) and s.execute('pragma foreign_key_check').fetchall()==[],'invalid base')
        check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'unexpected schema')
        n=s.execute('select count(*) from tokens').fetchone()[0];check(n==BASE_ROWS,'base count mismatch')
        pcm,rank,src,url,keys,ords=known(s)
        check(not (srcs&src or urls&url),'existing source or URL overlap')
        check(len({r['pcm_sha256']for r in rows})==len({r['frames_sha256']for r in rows})==len({(r['origin'],r['origin_row'])for r in rows})==len(rows),'within-batch alias')
        check(not any(r['pcm_sha256']in pcm or r['frames_sha256']in rank or r['sha256']in keys or (r['origin'],r['origin_row'])in ords for r in rows),'base duplicate PCM/rank/key/origin')
        with output.open('xb')as f:
            owned=True
            with base.open('rb')as srcfile:shutil.copyfileobj(srcfile,f)
        c=sqlite3.connect(output)
        check(pool.insert_rows(c,rows)==(236,0),'unexpected insert conflict')
        check(pool.insert_rows(c,rows)==(0,236),'repeat not idempotent')
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
        check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior tuple modified')
        check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior meta modified')
        check(ddl(s)==ddl(c),'DDL changed')
        check(c.execute('pragma integrity_check').fetchone()==('ok',) and c.execute('pragma foreign_key_check').fetchall()==[],'invalid output')
        c.row_factory=sqlite3.Row
        inserted=[dict(r)for r in c.execute('select * from tokens where id>? order by id',(maxid,))]
        check(len(inserted)==len(rows),'inserted count mismatch')
        mapped={r['sha256']:r for r in rows}
        for r in inserted:
            r.pop('id');validate_row(r);check(r==mapped[r['sha256']],'stored row mismatch')
        final=c.execute('select count(*) from tokens').fetchone()[0];check(final==n+236,'final count mismatch')
        c.close();c=None;check(H(base.read_bytes())==base_sha,'base changed')
    except BaseException:
        if c is not None:c.close()
        if owned:output.unlink(missing_ok=True)
        raise
    finally:s.close()
    return dict(base_rows=n,inserted=236,repeat_inserted=0,final_rows=final,source_groups=2,source_overlap=0,url_overlap=0,pcm_overlap=0,rank_overlap=0,key_overlap=0,all_prior_rows_equal=True,prior_meta_equal=True,prior_ddl_equal=True,integrity='ok',foreign_key_violations=0,roles=dict(collections.Counter(e['role']for e in extra)),origins=dict(collections.Counter(r['origin']for r in rows)),rates=dict(collections.Counter(r['speed']for r in rows)),rate3_parent_intervals=len(parents),actual_rank_codes=sum(r['code_count']for r in rows),verified_lexical=0,verified_hits=0,training_eligible=0,auto_accept=0,standard=0,production_safe=False,base_sha256=base_sha,copy_sha256=H(output.read_bytes()),receipt_sha256=list(PINS))

def main():
    a=argparse.ArgumentParser(description=__doc__)
    a.add_argument('--run',action='store_true',help='explicitly create a verified new pool copy')
    for n in ('base','output-copy','pager','printing'):a.add_argument('--'+n,type=pathlib.Path)
    a.add_argument('--base-sha256');v=a.parse_args()
    if not v.run:
        a.print_help()
        print('Usage check only; database import NOT run.')
        return 0
    if not all((v.base,v.output_copy,v.base_sha256,v.pager,v.printing)):
        a.error('--run requires --base, --output-copy, --base-sha256, --pager and --printing')
    print(J(run(v.base,v.output_copy,v.base_sha256,v.pager,v.printing)))
    return 0

if __name__=='__main__':
    raise SystemExit(main())
