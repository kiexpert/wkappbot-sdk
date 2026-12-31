"""Verify the exact Korean v2 append, including all noncontributing source clips."""
import argparse
import collections
import hashlib
import json
import pathlib

from import_korean_word_candidates import check,load_rows,read_db

H=lambda b:hashlib.sha256(b).hexdigest()

def proof(prior,final,v1,v2,design):
    hashes=['503142a5803502159541f0a3b28142edf9decbbe3b8386774fbdd6cf01b247f2',
            'd2ed09687afe74a2473f37915970041e5b53d7e02e50dcc7e02b7a0d55b89da3',
            '35b906835c5ab903d9aa92bd4598b102ef29292004361fab4866d546ed34ef44',
            '5c9e1a7f5fc3f1ec0ff2ecb6cd0c08adf33c37fa305872b51378ff249a9aa249',
            '95b4030435a3b5b87fdf8af93d3712bae54ca6f22fcf5685476e3a07821a51dc']
    for p,h in zip((prior,final,v1,v2,design),hashes,strict=True):
        check(H(p.read_bytes())==h,'exact input SHA mismatch')
    old=json.loads(v1.read_bytes());new=json.loads(v2.read_bytes())
    rows=list(load_rows(v2,hashes[3],design))
    check(len(rows)==183,'unexpected imported count')
    def source_sets(r):
        return ({s['source_sha'] for s in r['sources']},
                {s['pcm_sha'] for s in r['sources']}|{q['pcm_sha'] for h in r['hints'] for q in h['observations']},
                {s['source_id_sha'] for s in r['sources']},
                {s['row_idx'] for s in r['sources']})
    oldsrc,oldpcm,oldid,oldrow=source_sets(old)
    newsrc,newpcm,newid,newrow=source_sets(new)
    check(not(oldsrc&newsrc or oldpcm&newpcm or oldid&newid or oldrow&newrow),'v1 source overlap')
    with read_db(prior) as s,read_db(final) as c:
        prior_db_pcm={v for v, in s.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
        prior_sources={v for v, in s.execute("select json_extract(extra,'$.source_sha256') from tokens where json_valid(extra)=1") if v}
        prior_source_pcm={v for v, in s.execute("select json_extract(extra,'$.source_pcm_sha256') from tokens where json_valid(extra)=1") if v}
        check(not (newsrc&prior_sources or newpcm&(prior_db_pcm|prior_source_pcm)),'prior DB source overlap')
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
        check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
                    c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),
                'prior tuple mismatch')
        check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),
              'metadata mismatch')
        cols=[x[1] for x in c.execute('pragma table_info(tokens)') if x[1]!='id']
        actual={r[0]:r for r in c.execute('select '+','.join(cols)+' from tokens where id>?',(maxid,))}
        check(len(actual)==len(rows),'unexpected append count')
        for r in rows:
            a=actual[r['sha256']]
            check(a==tuple(r.get(k) for k in cols),'new row mismatch')
        check(c.execute('pragma integrity_check').fetchone()==('ok',)
              and c.execute('pragma foreign_key_check').fetchall()==[],'final DB corrupt')
        check(s.execute('select count(*) from tokens').fetchone()[0]==117578 and
              c.execute('select count(*) from tokens').fetchone()[0]==117761,'total mismatch')
    return dict(prior_sha=hashes[0],final_sha=hashes[1],receipt_sha=hashes[3],design_sha=hashes[4],
                appended=183,intervals=len(new['hints']),acquired_source_clips=len(new['sources']),
                contributing_source_clips=len({h['source_sha'] for h in new['hints']}),
                acquired_source_groups=len({s['source_group_sha'] for s in new['sources']}),
                contributing_groups=len({h['source_group_sha'] for h in new['hints']}),
                source_group_overlap_v1=len({s['source_group_sha'] for s in new['sources']}&{s['source_group_sha'] for s in old['sources']}),
                all_source_pcm_id_row_overlaps_v1=0,all_known_db_source_pcm_overlaps=0,
                all_rows_exact=True,prior_meta_equal=True,integrity_ok=True,foreign_key_violations=0,
                verified_lexical=0,verified_hits=0,production_safe=False)

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    for n in ('prior','final','v1','v2','design'):p.add_argument('--'+n,type=pathlib.Path,required=True)
    a=p.parse_args();print(json.dumps(proof(a.prior,a.final,a.v1,a.v2,a.design),sort_keys=True))
