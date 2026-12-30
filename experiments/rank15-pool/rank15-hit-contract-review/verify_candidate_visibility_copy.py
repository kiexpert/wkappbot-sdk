"""Optional immutable V5 disposable-copy review. No DB writes or raw output."""
import argparse, hashlib, json, pathlib, sqlite3
from contextlib import closing
from candidate_visibility_review_test import (
    candidate_review, lexical_label, rank_candidates,
)

EXPECTED='0222cee7bde5872032768cbb20400a1e0930560d5583083310b704e79ad48454'


def digest(path):
    h=hashlib.sha256()
    with path.open('rb') as f:
        for b in iter(lambda:f.read(1024*1024),b''):
            h.update(b)
    return h.hexdigest()


def run(path):
    before=digest(path)
    if before!=EXPECTED:
        raise ValueError('exact disposable V5 fixture required')
    result=[]
    with closing(sqlite3.connect(path.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)) as c:
        c.execute('pragma temp_store=memory');c.execute('pragma query_only=ON')
        query_only=c.execute('pragma query_only').fetchone()==(1,)
        # Zero-row main-database update is harmless even if the guard regresses.
        readonly_refused=False
        try:
            c.execute('UPDATE tokens SET verified_hits=verified_hits WHERE 0')
        except sqlite3.OperationalError as ex:
            readonly_refused=(ex.sqlite_errorcode & 255)==sqlite3.SQLITE_READONLY
        finally:
            if c.in_transaction:c.rollback()
        if not query_only or not readonly_refused:
            raise ValueError('read-only enforcement not verified')
        groups=c.execute("""select lang,mode,frames_sha256,count(distinct label) n
          from tokens where row_kind='legacy-observation' group by lang,mode,frames_sha256
          having n>1 order by n desc,frames_sha256 limit 8""").fetchall()
        named=c.execute("""select lang,mode,frames_sha256,count(distinct label) n
          from tokens where row_kind='legacy-observation' and label in ('쇰','쉠','쐼','쒬')
          group by lang,mode,frames_sha256 having n=4 limit 1""").fetchall()
        if len(groups)!=8 or len(named)!=1:
            raise ValueError('unexpected historic group set')
        for lang,mode,fh,n in groups+named:
            data=c.execute("""select distinct frames_blob,label,noise from tokens
              where row_kind='legacy-observation' and lang=? and mode=? and frames_sha256=?""",
              (lang,mode,fh)).fetchall()
            blob=data[0][0]
            if any(b!=blob for b,l,noise in data):
                raise ValueError('token collision')
            expected={lexical_label(lang,label) for b,label,noise in data if noise in ('clean','noisy')}-{None}
            rows=candidate_review(c,lang,mode,token=blob,allow_unindexed_audit=True)
            approx=candidate_review(c,lang,mode,distances={fh:0},allow_unindexed_audit=True)
            all_zero_hits=all(r['verified_hits']==0 for r in rows)
            if ({r['answer'] for r in rows}!=expected or rows!=approx or
                not all_zero_hits or any(r['product_qualified'] or r['status']!='legacy-advisory' for r in rows)
                or rank_candidates(c,lang,mode,token=blob)!=[] or c.in_transaction):
                raise ValueError('review candidate mismatch')
            result.append(dict(legacy_distinct=n,admissible_visible=len(rows),
                               nonlexical_ids_excluded=n-len(rows),all_zero_hits=all_zero_hits))
        if result[-1]['admissible_visible']!=4 or c.execute('pragma integrity_check').fetchone()!=('ok',):
            raise ValueError('named four-way or integrity mismatch')
    after=digest(path)
    read_only=query_only and readonly_refused and before==after
    if not read_only:
        raise ValueError('fixture changed or read-only enforcement failed')
    return dict(disposable_sha256=after,read_only=read_only,groups=result,
                group_count=len(result),named_group_visible=4,production_qualified=False)


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--fixture-copy',type=pathlib.Path)
    a=p.parse_args()
    if a.fixture_copy is None:
        p.print_help()
    else:
        print(json.dumps(run(a.fixture_copy),sort_keys=True))
