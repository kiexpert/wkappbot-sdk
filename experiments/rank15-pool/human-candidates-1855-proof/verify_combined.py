"""Verify the exact three-sector human-candidate review-only union."""
import argparse
import collections
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import sys

BASE = '2651a98d2afa8a995bcfe683a29a6af3915d928f647cb625d22eb419119fb4ad'
FINAL = 'a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73'

def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()

def check(ok, message):
    if not ok:
        raise ValueError(message)

def verify(base, final):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    from pool_candidate_contract import validate_row
    check(sha(base) == BASE and sha(final) == FINAL, 'exact copy mismatch')
    with closing(sqlite3.connect(base.resolve().as_uri() + '?mode=ro&immutable=1', uri=True)) as a, closing(sqlite3.connect(final.resolve().as_uri() + '?mode=ro&immutable=1', uri=True)) as b:
        cut, count = a.execute('select max(id),count(*) from tokens').fetchone()
        check(count == 118378, 'base count')
        check(all(x == y for x,y in zip(a.execute('select * from tokens order by id'), b.execute('select * from tokens where id<=? order by id',(cut,)),strict=True)), 'prior tuple mismatch')
        for query in ('select * from pool_meta order by key','select type,name,tbl_name,sql from sqlite_master order by type,name'):
            check(list(a.execute(query)) == list(b.execute(query)), 'metadata or DDL mismatch')
        check(b.execute('pragma integrity_check').fetchone() == ('ok',) and b.execute('pragma foreign_key_check').fetchall() == [], 'integrity')
        old_pcm, old_code, old_source = set(), set(), set()
        for pcm, code, extra in a.execute('select pcm_sha256,frames_blob,extra from tokens'):
            if pcm: old_pcm.add(pcm)
            old_code.add(hashlib.sha256(code).hexdigest())
            e=json.loads(extra or '{}')
            if isinstance(e,dict):
                for k,v in e.items():
                    if isinstance(v,str) and len(v)==64:
                        if 'pcm' in k and 'sha' in k: old_pcm.add(v)
                        if 'source' in k and 'sha' in k: old_source.add(v)
        b.row_factory=sqlite3.Row
        rows=[dict(r) for r in b.execute('select * from tokens where id>? order by id',(cut,))]
        check(len(rows)==192 and b.execute('select count(*) from tokens').fetchone()[0]==118570,'new count')
        pcm,code,source=set(),set(),set()
        rates=collections.Counter(); origins=collections.Counter(); codes=0
        for r in rows:
            validate_row(r); e=json.loads(r['extra'])
            check(not any(e.get(k,False) for k in ('confirmed','auto_accept','lexical_join_eligible','training_eligible','standard')) and e['verified_hit_increment']==0 and r['canonical_id'] is None and r['codepoint'] is None,'unexpected qualification')
            check(r['pcm_sha256'] not in old_pcm | pcm and r['frames_sha256'] not in old_code | code and e['source_sha256'] not in old_source,'overlap')
            pcm.add(r['pcm_sha256']);code.add(r['frames_sha256']);source.add(e['source_sha256']);rates[r['speed']]+=1;origins[r['origin']]+=1;codes+=r['code_count']
        check(codes==5881 and rates=={'1':48,'1.5':48,'2':48,'3':48} and len(source)==13,'aggregate mismatch')
    check(sha(base)==BASE and sha(final)==FINAL,'mutated input')
    return dict(base_rows=count,final_rows=118570,inserted=len(rows),code_positions=codes,source_recordings=len(source),rates=dict(rates),origins=dict(origins),prior_rows_equal=True,prior_metadata_equal=True,prior_ddl_equal=True,integrity='ok',fk_errors=0,known_overlap=0,verified_hits=0,production_qualified=False,base_sha256=BASE,final_sha256=FINAL)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true')
    p.add_argument('--base',type=Path);p.add_argument('--final',type=Path)
    x=p.parse_args()
    if not x.run: p.print_help(); return
    if not x.base or not x.final: p.error('--run needs both paths')
    print(json.dumps(verify(x.base,x.final),indent=2,sort_keys=True))
if __name__=='__main__':main()
