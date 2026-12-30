"""Optional full-size audit. Only exact immutable public release; creates new fixture copy."""
import argparse,hashlib,json,pathlib,shutil,sqlite3
from contextlib import closing
from pair_hit_proposal_test import PROPOSED_DDL,FIXTURE_VERIFIER_PROOF,fixture_confirm,event,pairs,exact_query_plan,rank_candidates
EXPECTED='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
H=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()

def check(ok,message):
    if not ok:raise ValueError(message)

def run(base,out):
    if not (base.resolve()!=out.resolve() and not out.exists() and H(base)==EXPECTED):
        raise ValueError('exact immutable base and new disposable path required')
    owned=False
    try:
        with out.open('xb') as d:
            owned=True
            with base.open('rb') as s:shutil.copyfileobj(s,d)
        with closing(sqlite3.connect(base.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)) as a, closing(sqlite3.connect(out)) as b:
            cols=[r[1] for r in a.execute('pragma table_info(tokens)')]
            old_tables=a.execute("select name from sqlite_master where type='table' order by name").fetchall()
            n=a.execute('select count(*) from tokens').fetchone()[0]
            check(n==114575,'wrong original row count')
            b.executescript(PROPOSED_DDL)
            historic_zero=b.execute("select count(*) from tokens where row_kind='legacy-observation' and verified_hits=0").fetchone()==(n,)
            check(historic_zero,'historical hits not zero')
            for e in (event(),event(),event(rate=2),event(b'b'),event(b'c','나'),event(b'd',role='candidate-only')):
                fixture_confirm(b,e,FIXTURE_VERIFIER_PROOF)
            observed_pairs=pairs(b)
            check(observed_pairs==[('가',2),('나',1)],'unexpected fixture counts')
            plan=exact_query_plan(b,'ko','whisper',event()['token'])
            check(any('confirmed_exact_search' in p for p in plan) and not any('TEMP B-TREE' in p.upper() for p in plan),'exact search index not used')
            check([(r['answer'],r['verified_hits']) for r in rank_candidates(b,'ko','whisper',token=event()['token'])]==[('가',2),('나',1)],'wrong indexed rank')
            receipt_count=b.execute("select count(*) from tokens where row_kind='confirmed-receipt'").fetchone()[0]
            check(receipt_count==3,'unexpected fixture receipts')
            evidence_count=b.execute("select count(*) from tokens where row_kind='confirmed-evidence'").fetchone()[0]
            check(evidence_count==3,'unexpected fixture evidence')
            pair_count=b.execute("select count(*) from tokens where row_kind='confirmed-pair'").fetchone()[0]
            check(pair_count==2,'unexpected fixture pairs')
            old_fields_equal=all(x==y for x,y in zip(a.execute('select * from tokens order by id'),
                b.execute('select '+','.join(cols)+" from tokens where row_kind='legacy-observation' order by id"),strict=True))
            check(old_fields_equal,'legacy fields changed')
            pool_meta_equal=a.execute('select * from pool_meta order by key').fetchall()==b.execute('select * from pool_meta order by key').fetchall()
            check(pool_meta_equal,'pool_meta changed')
            same_table_names=old_tables==b.execute("select name from sqlite_master where type='table' order by name").fetchall()
            check(same_table_names,'table names changed')
            integrity=b.execute('pragma integrity_check').fetchall()
            fk_errors=len(b.execute('pragma foreign_key_check').fetchall())
            check(integrity==[('ok',)] and fk_errors==0,'database integrity failure')
            total=b.execute('select count(*) from tokens').fetchone()[0];check(total==n+8,'unexpected final count')
        actual_source_sha=H(base)
        check(actual_source_sha==EXPECTED,'original changed')
        return dict(original_rows=n,old_fields_equal=old_fields_equal,pool_meta_equal=pool_meta_equal,same_table_names=same_table_names,
                    historical_verified_hits_initialized_zero=historic_zero,fixture_only_pairs=pair_count,fixture_only_evidence=evidence_count,fixture_only_receipts=receipt_count,
                    fixture_only_pair_counts=observed_pairs,final_fixture_rows=total,actual_human_verified_hits=0,
                    integrity=integrity[0][0],foreign_key_errors=fk_errors,production_qualified=False,exact_search_plan=plan,base_sha256=actual_source_sha,disposable_copy_sha256=H(out))
    except BaseException:
        if owned:out.unlink(missing_ok=True)
        raise


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--base',type=pathlib.Path)
    p.add_argument('--output-fixture-copy',type=pathlib.Path)
    a=p.parse_args()
    if a.base is None and a.output_fixture_copy is None:
        p.print_help();raise SystemExit(0)
    if a.base is None or a.output_fixture_copy is None:p.error('both explicit paths required')
    print(json.dumps(run(a.base,a.output_fixture_copy),ensure_ascii=False,sort_keys=True))
