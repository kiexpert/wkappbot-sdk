"""One-copy append of exact CC0 isolated source hints, no interpreter was run."""
from pathlib import Path
import argparse,hashlib,json,sqlite3,shutil,struct,collections,sys
from contextlib import closing
import pool_ingest as pool
from pool_candidate_contract import KO_ISOLATED_ORIGIN,validate_row
H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
# Exact source-specific reviewed receipt; explicit base SHA supplied on invocation.
PINS={'candidates.json':'7b9454bf8e748a6cac4fdf0bb10b2129e0015f008335d0a4f15d2c77d1fb19ef','source-manifest.json':'d018b281a0a2323a95c03bb538fa1590d3c53aed7763e1a7ef5f850f39209ff1','record-id-proof.json':'f9bb8877bf68a9745b525dc0e40e07f5c390233342552d656e1e172d69022e1f','speaker-group-proof.json':'c39003460ec43a8c057ff5fd57cbda7ddf106cb7131ba0d661390253ee2cbee2'}

def check(x,m):
    if not x:raise ValueError(m)
def read_db(p):return sqlite3.connect(p.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
def load_rows(directory):
    z={}
    for f,h in PINS.items():
        b=(directory/f).read_bytes();check(H(b)==h,'receipt hash: '+f);z[f]=json.loads(b)
    r=z['candidates.json'];m=z['source-manifest.json'];rec=z['record-id-proof.json']['records'];sp=z['speaker-group-proof.json']['sources']
    check(r['metadata_eligible']==12 and len(r['sources'])==r['completed_source_novel'] and r['eligible']>0,'source count/status')
    check(r['prior_receipt_sha']=='61e51bbbd50c991f33b42c111787ace794b585a188738bfe1ccdc0195ac45ff2'
          and r['prior_base_sha']=='a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73'
          and r['pending_source_media_ids']==['M149544473','M149537830']
          and {x['source']['source_media_id'] for x in r['sources']}==set(r['pending_source_media_ids'])
          and r['eligible']==8 and r['errors']==[],'delta exact pending receipt mismatch')
    check(r['confirmed_hits']==0 and r['autoaccept']is False and len(m['sources'])==12,'candidate scope')
    ms={x['source_media_id']:x for x in m['sources']};rs={x['source_media_id']:x['record_id']for x in rec};gs={x['source_media_id']:x['speaker_group']for x in sp}
    check(len(ms)==12 and len(rs)==len(gs)==12 and set(rs)==set(gs)==set(ms)and set(gs.values())=={'Q1357738'},'speaker/record proof')
    check(len(set(rs.values()))==12,'record alias')
    pcm=set();rank=set();src=set();mids=set();rows=[];observed=valid=eligible=0
    for block in r['sources']:
        s=block['source'];mid=s['source_media_id'];check(mid in rs and mid not in mids and mid in ms,'source identity')
        check(all(s[k]==v for k,v in ms[mid].items())and s['source_sha']not in src,'source metadata/duplicate')
        check(s['license']=='CC0-1.0'and s['source_group_hint']=='호로조'and s['mode']=='HUMAN_NORMAL_ISOLATED'and s['noise']=='UNMEASURED'and s['role']=='ARCHIVE_ONLY_SOURCE_LABEL_HINT'and s['confirmed_hits']==0 and not s['autoaccept'],'source role')
        mids.add(mid);src.add(s['source_sha'])
        check([q['rate']for q in block['observations']]==[1,1.5,2,3],'rate sequence')
        for q in block['observations']:
            observed+=1
            check(type(q['valid'])is bool and type(q['candidate_eligible'])is bool and type(q['duplicate_exact_pcm_or_rank'])is bool
                  and q['confirmed_hits']==0 and q['autoaccept']is False and q['standard']is False,'candidate status')
            c=q['codes'];computed=1<=len(c)<=128 and all(type(v)is int and 0<=v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in c)
            check(q['valid'] is computed and q['candidate_eligible'] is (computed and not q['duplicate_exact_pcm_or_rank']),'valid/eligible mismatch')
            blob=struct.pack('<'+'H'*len(c),*c);check(H(blob)==q['rank_sha'],'rank hash');valid+=computed
            if not q['candidate_eligible']:continue
            eligible+=1
            check(q['pcm_sha']not in pcm and q['rank_sha']not in rank,'exact candidate alias');pcm.add(q['pcm_sha']);rank.add(q['rank_sha'])
            rate=float(q['rate']);speed=format(rate,'g');kind='none'if rate==1 else 'atempo:1.5+2'if rate==3 else 'atempo'
            check(q['recipe']==({1.:None,1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}[rate]),'rate recipe')
            identity=dict(source_sha=s['source_sha'],source_media_id=mid,label_hint=s['label'],rate=rate,pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=PINS['candidates.json'])
            cid=H(J(identity).encode());ordinal=int(cid[:15],16);label='human:'+cid
            extra=dict(candidate_sha256=cid,source_ref=s['source_sha'][:24],source_sha256=s['source_sha'],source_provenance_manifest_sha256=PINS['candidates.json'],source_url=s['source_url'],attribution=s['attribution'],license=s['license'],license_url='https://creativecommons.org/publicdomain/zero/1.0/',derivative_share_alike_required=False,
             modification='actual isolated WAV to mono16k PCM, dependent atempo (3x chained), packed Rank15 only',label_hint_word=s['label'],label_hint_cp=None,label_hint_class='SOURCE_ISOLATED_METADATA_UNVERIFIED',label_hint_provenance=s['label_role'],role='KO_ISOLATED_SOURCE_HINT_ONLY',mode_hint=s['mode'],source_split='SOURCE_HINT',source_held=False,noise_condition=s['noise'],confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,standard=False,verified_hit_increment=0,historical_source_overlap=False,source_group=gs[mid],source_record_id=rs[mid],source_media_id=mid,source_revision=s['source_revision'],source_sha1=s['source_sha1'],source_pcm_sha256=s['pcm_sha'],source_manifest_sha256=PINS['source-manifest.json'],record_proof_sha256=PINS['record-id-proof.json'],speaker_proof_sha256=PINS['speaker-group-proof.json'],source_checkpoint_sha256=H(J(block).encode()),source_metadata_version='commons-metadata-only-v2',source_sample_count=s['samples'],sample_count=q['samples'],interpreter_status='NOT_RUN',dependent_variant=rate!=1.,independent_new_speaker=False)
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('ko',label,'normal','unknown',speed,kind,q['rank_sha'],KO_ISOLATED_ORIGIN,ordinal),lang='ko',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-ko-isolated-review',tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=KO_ISOLATED_ORIGIN,origin_row=ordinal,code_count=len(c),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=rate,rate_observed=s['samples']/q['samples'],canonical_id=None,extra=J(extra))
            validate_row(row);rows.append(row)
    check(mids<=set(rs) and len(rows)==eligible==r['eligible'] and observed==r['actual_observations'] and valid==r['valid'],'coverage');return rows
def run(base,output,directory,base_sha):
    check(base.resolve()!=output.resolve()and not output.exists(),'new copy only')
    check(H(base.read_bytes())==base_sha,'base SHA mismatch')
    rows=load_rows(directory)
    with closing(read_db(base)) as s:
        check(s.execute('pragma integrity_check').fetchone()==('ok',),'base integrity')
        check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'wrong schema')
        n=s.execute('select count(*) from tokens').fetchone()[0];check(n>=114575,'base count')
        pcm=set();source=set();frames=set();keys=set()
        for b,p,e,k in s.execute('select frames_blob,pcm_sha256,extra,sha256 from tokens'):
            frames.add(H(b));keys.add(k)
            if p:pcm.add(p)
            if e:
                x=json.loads(e)
                if isinstance(x,dict):
                    for k,v in x.items():
                        if isinstance(v,str)and len(v)==64:
                            if 'source'in k and 'sha'in k:source.add(v)
                            if 'pcm'in k and 'sha'in k:pcm.add(v)
        e=[json.loads(r['extra'])for r in rows]
        check(not any(x['source_sha256']in source or x['source_pcm_sha256']in pcm for x in e),'source alias')
        check(not any(r['pcm_sha256']in pcm or r['frames_sha256']in frames or r['sha256']in keys for r in rows),'PCM/rank/key alias')
        own=False;c=None
        try:
            with output.open('xb')as f:
                own=True
                with base.open('rb')as b:shutil.copyfileobj(b,f)
            c=sqlite3.connect(output);check(pool.insert_rows(c,rows)==(len(rows),0),'insert');check(pool.insert_rows(c,rows)==(0,len(rows)),'idempotent')
            maxid=s.execute('select max(id) from tokens').fetchone()[0]
            check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior row changed')
            check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior metadata changed')
            check(c.execute('pragma integrity_check').fetchone()==('ok',)and c.execute('pragma foreign_key_check').fetchall()==[],'copy integrity')
            final=c.execute('select count(*) from tokens').fetchone()[0];check(final==n+len(rows),'final count')
            c.close();c=None;check(H(base.read_bytes())==base_sha,'base modified')
        except BaseException:
            if c is not None:c.close()
            if own:output.unlink(missing_ok=True)
            raise
    return dict(base_rows=n,inserted=len(rows),repeat_inserted=0,final_rows=final,actual_sources=len({x['source_sha256'] for x in e}),source_groups=len({x['source_group'] for x in e}),distinct_labels=len({x['label_hint_word'] for x in e}),known_source_overlap=0,known_pcm_overlap=0,frame_hash_overlap=0,prior_rows_equal=True,prior_meta_equal=True,integrity='ok',verified_hits=0,verified_lexical=0,interpreter_status='NOT_RUN',production_safe=False,base_sha256=base_sha,copy_sha256=H(output.read_bytes()),receipt_sha256=PINS['candidates.json'])
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--base',required=True,type=Path);p.add_argument('--base-sha256',required=True)
    p.add_argument('--output-copy',required=True,type=Path);p.add_argument('--receipt-directory',required=True,type=Path)
    if len(sys.argv)==1:p.print_help();raise SystemExit(0)
    a=p.parse_args();print(J(run(a.base,a.output_copy,a.receipt_directory,a.base_sha256)))
