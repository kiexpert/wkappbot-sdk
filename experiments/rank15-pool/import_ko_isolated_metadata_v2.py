"""One-copy append of exact CC0 isolated source hints, no interpreter was run."""
from pathlib import Path
import argparse,hashlib,json,sqlite3,shutil,struct,collections
from contextlib import closing
import pool_ingest as pool
from pool_candidate_contract import KO_ISOLATED_ORIGIN,validate_row
H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
BASE_SHA='6dea28cc4a180836f87fbf03bf20ba8c71ff07f2b8f0486877be8916df38984c'
PINS={'candidates.json':'fd59d9fff4f77aa6c826838db15a212bdf10aa1df94ca774c225e345a7d007f6','source-manifest.json':'0cd17a1709d383420426fce6bcc3dc847247b1a713a001505793310413568499','record-id-proof.json':'a646835b138c1a343c3d7456114a9d5dfe0df93c0e81a825f664791f7a4a90b6','speaker-group-proof.json':'1f7c000057be3c5d4cec37081d031c14589d453d7f56e781e47ec65a454255ce'}
def check(x,m):
    if not x:raise ValueError(m)
def read_db(p):return sqlite3.connect(p.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
def load_rows(directory):
    z={}
    for f,h in PINS.items():
        b=(directory/f).read_bytes();check(H(b)==h,'receipt hash: '+f);z[f]=json.loads(b)
    r=z['candidates.json'];m=z['source-manifest.json'];rec=z['record-id-proof.json']['records'];sp=z['speaker-group-proof.json']['sources']
    check(r['metadata_eligible']==14 and len(r['sources'])==11 and r['eligible']==44 and r['errors']==[],'source count/status')
    check(r['confirmed_hits']==0 and r['autoaccept']is False and len(m['sources'])==14,'candidate scope')
    ms={x['source_media_id']:x for x in m['sources']};rs={x['source_media_id']:x['record_id']for x in rec};gs={x['source_media_id']:x['speaker_group']for x in sp}
    check(len(ms)==14 and len(rs)==len(gs)==11 and set(rs)==set(gs)and set(gs.values())=={'Q1357738'},'speaker/record proof')
    check(len(set(rs.values()))==11,'record alias')
    pcm=set();rank=set();src=set();mids=set();rows=[]
    for block in r['sources']:
        s=block['source'];mid=s['source_media_id'];check(mid in rs and mid not in mids and mid in ms,'source identity')
        check(all(s[k]==v for k,v in ms[mid].items())and s['source_sha']not in src,'source metadata/duplicate')
        check(s['license']=='CC0-1.0'and s['source_group_hint']=='호로조'and s['mode']=='HUMAN_NORMAL_ISOLATED'and s['noise']=='UNMEASURED'and s['role']=='ARCHIVE_ONLY_SOURCE_LABEL_HINT'and s['confirmed_hits']==0 and not s['autoaccept'],'source role')
        mids.add(mid);src.add(s['source_sha'])
        check([q['rate']for q in block['observations']]==[1,1.5,2,3],'rate sequence')
        for q in block['observations']:
            check(q['valid']is True and q['candidate_eligible']is True and q['duplicate_exact_pcm_or_rank']is False and q['confirmed_hits']==0 and q['autoaccept']is False and q['standard']is False,'ineligible candidate')
            check(q['pcm_sha']not in pcm and q['rank_sha']not in rank,'exact candidate alias');pcm.add(q['pcm_sha']);rank.add(q['rank_sha'])
            c=q['codes'];check(1<=len(c)<=128 and all(type(v)is int and 0<=v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in c),'rank code')
            blob=struct.pack('<'+'H'*len(c),*c);check(H(blob)==q['rank_sha'],'rank hash')
            rate=float(q['rate']);speed=format(rate,'g');kind='none'if rate==1 else 'atempo:1.5+2'if rate==3 else 'atempo'
            check(q['recipe']==({1.:None,1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}[rate]),'rate recipe')
            identity=dict(source_sha=s['source_sha'],source_media_id=mid,label_hint=s['label'],rate=rate,pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=PINS['candidates.json'])
            cid=H(J(identity).encode());ordinal=int(cid[:15],16);label='human:'+cid
            extra=dict(candidate_sha256=cid,source_ref=s['source_sha'][:24],source_sha256=s['source_sha'],source_provenance_manifest_sha256=PINS['candidates.json'],source_url=s['source_url'],attribution=s['attribution'],license=s['license'],license_url='https://creativecommons.org/publicdomain/zero/1.0/',derivative_share_alike_required=False,
             modification='actual isolated WAV to mono16k PCM, dependent atempo (3x chained), packed Rank15 only',label_hint_word=s['label'],label_hint_cp=None,label_hint_class='SOURCE_ISOLATED_METADATA_UNVERIFIED',label_hint_provenance=s['label_role'],role='KO_ISOLATED_SOURCE_HINT_ONLY',mode_hint=s['mode'],source_split='SOURCE_HINT',source_held=False,noise_condition=s['noise'],confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,standard=False,verified_hit_increment=0,historical_source_overlap=False,source_group=gs[mid],source_record_id=rs[mid],source_media_id=mid,source_revision=s['source_revision'],source_sha1=s['source_sha1'],source_pcm_sha256=s['pcm_sha'],source_manifest_sha256=PINS['source-manifest.json'],record_proof_sha256=PINS['record-id-proof.json'],speaker_proof_sha256=PINS['speaker-group-proof.json'],source_checkpoint_sha256=H(J(block).encode()),source_metadata_version='commons-metadata-only-v2',source_sample_count=s['samples'],sample_count=q['samples'],interpreter_status='NOT_RUN',dependent_variant=rate!=1.,independent_new_speaker=False)
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('ko',label,'normal','unknown',speed,kind,q['rank_sha'],KO_ISOLATED_ORIGIN,ordinal),lang='ko',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-ko-isolated-review',tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=KO_ISOLATED_ORIGIN,origin_row=ordinal,code_count=len(c),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=rate,rate_observed=s['samples']/q['samples'],canonical_id=None,extra=J(extra))
            validate_row(row);rows.append(row)
    check(mids==set(rs)and len(rows)==44,'coverage');return rows
def run(base,output,directory):
    check(base.resolve()!=output.resolve()and not output.exists(),'new copy only')
    check(H(base.read_bytes())==BASE_SHA,'base SHA mismatch')
    rows=load_rows(directory)
    with closing(read_db(base)) as s:
        check(s.execute('pragma integrity_check').fetchone()==('ok',),'base integrity')
        check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'wrong schema')
        n=s.execute('select count(*) from tokens').fetchone()[0];check(n==118098,'base count')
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
            c=sqlite3.connect(output);check(pool.insert_rows(c,rows)==(44,0),'insert');check(pool.insert_rows(c,rows)==(0,44),'idempotent')
            maxid=s.execute('select max(id) from tokens').fetchone()[0]
            check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior row changed')
            check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior metadata changed')
            check(c.execute('pragma integrity_check').fetchone()==('ok',)and c.execute('pragma foreign_key_check').fetchall()==[],'copy integrity')
            final=c.execute('select count(*) from tokens').fetchone()[0];check(final==118142,'final count')
            c.close();c=None;check(H(base.read_bytes())==BASE_SHA,'base modified')
        except BaseException:
            if c is not None:c.close()
            if own:output.unlink(missing_ok=True)
            raise
    return dict(base_rows=n,inserted=44,repeat_inserted=0,final_rows=final,actual_sources=11,source_groups=1,distinct_labels=11,known_source_overlap=0,known_pcm_overlap=0,frame_hash_overlap=0,prior_rows_equal=True,prior_meta_equal=True,integrity='ok',verified_hits=0,verified_lexical=0,interpreter_status='NOT_RUN',production_safe=False,base_sha256=BASE_SHA,copy_sha256=H(output.read_bytes()),receipt_sha256=PINS['candidates.json'])
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--base',type=Path);p.add_argument('--output-copy',type=Path);p.add_argument('--receipt-directory',type=Path);a=p.parse_args()
    if not (a.base and a.output_copy and a.receipt_directory):p.print_help()
    else:print(J(run(a.base,a.output_copy,a.receipt_directory)))
