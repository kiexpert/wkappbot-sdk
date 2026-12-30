"""Review-only append of two exact licensed self-recorded public-player previews."""
import argparse, hashlib,json,pathlib,sqlite3,shutil,struct
from contextlib import closing
H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda o:json.dumps(o,sort_keys=True,ensure_ascii=False,separators=(',',':'))
RECEIPT='d2dd2b9c341800673e57baf9f52e443788c2b90b5cf5d20e5c43681e9dd63614'
R={1.:None,1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}
ORIGIN='HUMAN_PUBLIC_WHISPER_UTTERANCE_V1'
def check(ok,msg):
    if not ok:raise ValueError(msg)
def rows(path):
    data=path.read_bytes();check(H(data)==RECEIPT,'exact receipt only');d=json.loads(data)
    src={s['id']:s for s in d['sources']}
    check(d['source_count']==2 and len(src)==2 and d['valid']==8 and d['confirmed_hits']==0 and not d['raw_retained'],'receipt')
    for q in d['candidates']:
        s=src[q['source_id']];rate=float(q['rate']);speed=format(rate,'g');kind='none' if rate==1 else 'atempo:1.5+2' if rate==3 else 'atempo'
        codes=q['codes'];blob=struct.pack('<'+'H'*len(codes),*codes)
        check(0<len(codes)<=128 and all(type(v) is int and 0<=v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes) and H(blob)==q['rank_sha'],'invalid rank')
        check(q['valid'] is True and q['label'] is None and not q['standard'] and not q['autoaccept'] and not q['training_eligible'] and not q['lexical_join_eligible'] and q['confirmed_hits']==0 and q['dependent_variant']==(rate!=1),'bad status')
        ident=dict(source_sha=s['source_sha'],source_row=s['id'],revision=s['page_sha'],rate=rate,pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=RECEIPT)
        cid=H(J(ident).encode());label='human:'+cid;ordinal=int(cid[:15],16)
        license='CC-BY-3.0' if s['license']=='CC BY 3.0' else s['license']
        extra=dict(candidate_sha256=cid,source_ref=s['source_sha'][:24],source_sha256=s['source_sha'],
          source_provenance_manifest_sha256=RECEIPT,source_manifest_sha256=RECEIPT,source_url=s['site'],source_preview_url=s['preview_url'],
          attribution=s['creator'],license=license,license_url=s['license_url'],modification='official public lossy MP3 preview (not original); decode mono16k; dependent atempo; packed Rank15 only',
          label_hint_word=None,label_hint_cp=None,label_hint_provenance='UNALIGNED_NO_LEXICAL_LABEL',source_scope='UTTERANCE_ONLY_UNALIGNED',
          role='PUBLIC_PLAYER_PREVIEW_ARCHIVE_ONLY',mode_hint=s['mode'],mode_evidence='SOURCE_DESCRIPTION_NOT_CLASSIFIER',source_held=True,
          noise_condition='UNMEASURED',confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,verified_hit_increment=0,standard=False,
          source_row=s['id'],source_revision=s['page_sha'],source_pcm_sha256=s['source_pcm_sha'],source_sample_count=s['source_samples'],
          parent_rank_sha256=next(z['rank_sha'] for z in d['candidates'] if z['source_id']==s['id'] and z['rate']==1),
          sample_count=q['samples'],sample_rate=16000,recipe=R[rate],dependent_variant=rate!=1.,independent_new_speaker=False,prior_original_exact_pin=False,
          source_kind=s['source_kind'])
        key=H('\x1f'.join(map(str,('en-us',label,'whisper','unknown',speed,kind,q['rank_sha'],ORIGIN,ordinal))).encode())
        yield dict(sha256=key,lang='en-us',label=label,codepoint=None,mode='whisper',noise='unknown',speed=speed,stretch_kind=kind,source='human-public',
          synth_ver='none-human',round='human-public-whisper-preview-review',tags=J(['candidate-only','human','license:'+license,'no-auto-accept','no-lexical-join','noise:unmeasured']),
          frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=ORIGIN,origin_row=ordinal,code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],
          rate_requested=rate,rate_observed=s['source_samples']/q['samples'],canonical_id=None,extra=J(extra))
def run(base,sha,output,receipt):
    import pool_ingest as pool
    check(base.resolve()!=output.resolve() and not output.exists(),'new output only');check(H(base.read_bytes())==sha,'base SHA')
    rec=list(rows(receipt));check(len(rec)==8,'row count')
    with closing(sqlite3.connect(base.resolve().as_uri()+'?mode=ro',uri=True)) as a:
        check(a.execute('pragma integrity_check').fetchone()==('ok',),'base integrity')
        n=a.execute('select count(*) from tokens').fetchone()[0]
        pcm={x for x, in a.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
        frames={x for x, in a.execute('select frames_sha256 from tokens where frames_sha256 is not null')}
        known_src={x for x, in a.execute("select json_extract(extra,'$.source_sha256') from tokens where json_valid(extra)=1")}
        known_srcpcm={x for x, in a.execute("select json_extract(extra,'$.source_pcm_sha256') from tokens where json_valid(extra)=1")}
        for r in rec:
            e=json.loads(r['extra'])
            check(r['pcm_sha256'] not in pcm|known_srcpcm and e['source_pcm_sha256'] not in pcm|known_srcpcm and r['frames_sha256'] not in frames and e['source_sha256'] not in known_src,'existing source/PCM/frame alias')
        check(len({r['frames_sha256'] for r in rec})==len({r['pcm_sha256'] for r in rec})==8,'batch alias')
        owned=False
        try:
            with output.open('xb') as f:
                owned=True
                with base.open('rb') as b:shutil.copyfileobj(b,f)
            with closing(sqlite3.connect(output)) as c:
                check(pool.insert_rows(c,rec)==(8,0),'insert')
                check(pool.insert_rows(c,rec)==(0,8),'replay')
                check(all(x==y for x,y in zip(a.execute('select * from tokens order by id'),c.execute('select * from tokens where id <= ? order by id',(a.execute('select max(id) from tokens').fetchone()[0],)),strict=True)),'prior rows')
                check(list(a.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'metadata')
                check(list(a.execute('select * from sqlite_master order by name'))==list(c.execute('select * from sqlite_master order by name')),'DDL')
                check(c.execute('pragma integrity_check').fetchone()==('ok',) and c.execute('pragma foreign_key_check').fetchall()==[],'integrity')
                check(c.execute('select count(*) from tokens').fetchone()==(n+8,),'final count')
            check(H(base.read_bytes())==sha,'base changed')
        except BaseException:
            if owned:output.unlink(missing_ok=True)
            raise
    return dict(base_rows=n,final_rows=n+8,inserted=8,repeat_inserted=0,prior_rows_equal=True,prior_meta_equal=True,prior_ddl_equal=True,known_overlap=0,integrity='ok',fk_errors=0,verified_hits=0,production_qualified=False,copy_sha256=H(output.read_bytes()),base_sha256=sha,receipt_sha256=RECEIPT)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output','receipt'):p.add_argument('--'+n,type=pathlib.Path)
    p.add_argument('--base-sha');p.add_argument('--run',action='store_true');a=p.parse_args()
    if not a.run:p.print_help()
    else:
        if not all((a.base,a.output,a.receipt,a.base_sha)):p.error('explicit base/output/receipt/base-sha required')
        print(J(run(a.base,a.base_sha,a.output,a.receipt)))
