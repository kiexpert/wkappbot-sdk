"""Copy-only import of signed-off public manifest files; never a lexical promotion."""
import argparse
import base64
import collections
import gzip
import hashlib
import json
import pathlib
import shutil
import sqlite3
import struct
import sys

import pool_ingest as pool
from pool_candidate_contract import validate_row

H = lambda b: hashlib.sha256(b).hexdigest()
J = lambda x: json.dumps(x, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
SCHEMA = 'Rank15 candidate source append manifest v1; noncanonical'
TRANSCRIPTION_HINTS = {
    'Lingua Libre explicit transcription field or Commons P9533; no separate human-audited playback',
    'explicit Lingua Libre transcript/P9533 not independently human-playback adjudicated',
    'Lingua Libre explicit transcription in structured metadata; no separate human audit',
    'exact source P9533/wikitext transcript, no separate human playback adjudication',
}
CHART_HINT = 'original printed chart order + explicit row announcement evidence + exactly paired isolated teacher events; chart-derived aligned candidate, not human audited gold'


def hint_class(r):
    if r['label_hint_cp'] is None:
        return 'UNALIGNED'
    if r['label_hint_provenance'] in TRANSCRIPTION_HINTS:
        return 'SOURCE_TRANSCRIPTION_NOT_AUDIO_ADJUDICATED'
    if r['label_hint_provenance'] == CHART_HINT:
        return 'CHART_POSITION_NOT_AUDIO_ADJUDICATED'
    return 'OTHER_UNVERIFIED_HINT'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def safe_name(path, name):
    require(isinstance(name, str) and pathlib.Path(name).name == name, 'unsafe filename')
    return path / name


def clean(obj):
    if isinstance(obj, dict):
        return all(clean(k) and clean(v) for k, v in obj.items())
    if isinstance(obj, list):
        return all(map(clean, obj))
    if isinstance(obj, str):
        return not any(x in obj for x in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
    return True


def license_group(license_name):
    return ('cc0' if license_name.startswith('CC0') else 'cc-by-sa-4'
            if 'SA' in license_name else 'cc-by-3' if '3.0' in license_name
            else 'cc-by-4' if 'CC' in license_name else 'us-public-domain')


def verified_manifest(path, expected_sha):
    raw = path.read_bytes()
    require(H(raw) == expected_sha, 'manifest SHA mismatch')
    m = json.loads(raw)
    require(clean(m) and m['schema'] == SCHEMA
            and m['raw_audio_included'] is False
            and m['confirmed_hits'] == 0 and m['lexical_join_eligible'] == 0,
            'manifest is not public unconfirmed-only')
    b = safe_name(path.parent, m['source_manifest_file']).read_bytes()
    require(H(b) == m['source_manifest_gzip_sha256'], 'source compressed SHA mismatch')
    b = gzip.decompress(b)
    require(H(b) == m['source_manifest_sha256'], 'source SHA mismatch')
    sources = json.loads(b)
    require(clean(sources) and len(sources) == m['source_entries'], 'invalid source provenance')
    count = collections.Counter()
    seen = set()
    ids = set()
    for part in m['parts']:
        b = safe_name(path.parent, part['file']).read_bytes()
        require(len(b) == part['bytes'] and H(b) == part['sha256'], 'part SHA or size mismatch')
        records = [json.loads(line) for line in gzip.decompress(b).splitlines()]
        require(len(records) == part['rows'], 'part row count mismatch')
        for r in records:
            s = sources[r['source_ref']]
            require(clean(r) and license_group(s['license']) == part['license_group']
                    and s['derivative_share_alike_required'] == ('SA' in s['license']),
                    'invalid row or source terms')
            require(r['label'] is None and r['canonical_id'] is None
                    and all(r[k] is False for k in ('confirmed','auto_accept','lexical_join_eligible'))
                    and type(r['verified_hit_increment']) is int and r['verified_hit_increment'] == 0,
                    'manifest attempted lexical promotion')
            cp = r['label_hint_cp']
            require(cp is None or type(cp) is int and 44032 <= cp <= 55203, 'invalid hint')
            cid = r['candidate_sha256']
            require(H(J({k:v for k,v in r.items() if k != 'candidate_sha256'}).encode()) == cid,
                    'candidate identity mismatch')
            b = base64.b64decode(r['frames_base64'],validate=True)
            require(H(b)==r['frames_sha256'] and len(b)==2*r['code_count']
                    and 1<=r['code_count']<=128
                    and all(v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5
                            for v, in struct.iter_unpack('<H',b)), 'invalid packed code')
            require(cid not in ids and r['pcm_sha256'] not in seen,'manifest duplicate')
            ids.add(cid); seen.add(r['pcm_sha256']); count[part['license_group']]+=1
            yield r,s,b
    require(len(seen)==len(ids)==m['total_rows']==m['unique_pcm']
            and dict(count)==m['license_groups'], 'manifest count mismatch')


def map_row(r, s, blob, manifest_sha):
    cid = r['candidate_sha256']
    label = 'human:' + cid
    speed = format(float(r['rate_schedule']), 'g')
    kind = 'none' if speed=='1' else 'atempo'
    origin = 'HUMAN_PUBLIC_CANDIDATE_V1'
    # Deterministic signed 60-bit origin ordinal, independent of package order.
    ordinal = int(cid[:15],16)
    extra = dict(candidate_sha256=cid,source_ref=r['source_ref'],
                 source_sha256=s['source_sha256'],
                 source_provenance_manifest_sha256=manifest_sha,
                 license=s['license'],license_url=s['license_url'],
                 source_url=s['source_url'],attribution=s['attribution'],
                 modification=s['modification'],derivative_share_alike_required=s['derivative_share_alike_required'],
                 label_hint_class=hint_class(r),label_hint_cp=r['label_hint_cp'],
                 label_hint_provenance=r['label_hint_provenance'],role=r['role'],
                 noise_condition=r['noise_condition'],mode_hint=r['mode_hint'],
                 verified_hit_increment=0,confirmed=False,auto_accept=False,lexical_join_eligible=False,
                 start_sample=r.get('start_sample'),end_sample_exclusive=r.get('end_sample_exclusive'))
    require(r['mode_hint'].startswith('human_normal'), 'unsupported human mode')
    tags = pool.tags_for('unknown',['human','candidate-only','no-lexical-join',
                                    'no-auto-accept','license:'+s['license']])
    row = dict(sha256=pool.sha_key('ko',label,'normal','unknown',speed,kind,r['frames_sha256'],origin,ordinal),
               lang='ko',label=label,codepoint=None,mode='normal',noise='unknown',
               speed=speed,stretch_kind=kind,source='human-public',synth_ver='none-human',
               round='human-public-review',tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',
               origin=origin,origin_row=ordinal,code_count=r['code_count'],frames_sha256=r['frames_sha256'],
               pcm_sha256=r['pcm_sha256'],rate_requested=float(speed),rate_observed=None,
               canonical_id=None,extra=J(extra))
    validate_row(row)
    return row


def read_db(path):
    c = sqlite3.connect(path.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
    c.execute('pragma temp_store=memory')
    return c


def run(base, output, base_sha, manifest_specs, technical_specs=()):
    require(base.resolve()!=output.resolve() and not output.exists(),'refuse existing output or base overwrite')
    require(H(base.read_bytes())==base_sha,'base SHA mismatch')
    s=read_db(base)
    require(s.execute('pragma integrity_check').fetchone()==('ok',),'corrupt base')
    require(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'unexpected schema')
    base_count=s.execute('select count(*) from tokens').fetchone()[0]
    known_pcm={x for x, in s.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
    known_frame={x for x, in s.execute('select frames_sha256 from tokens where frames_sha256 is not null')}
    rows=[]; seen=set(); ids=set(); ordinals=set(); aliases=0; overlaps=0; roles=collections.Counter()
    hints=0; source_refs=set(); manifest_hashes=set(); hint_classes=collections.Counter()
    for path,sha in manifest_specs:
        require(sha not in manifest_hashes,'duplicate manifest')
        manifest_hashes.add(sha)
        for r,z,blob in verified_manifest(path,sha):
            row=map_row(r,z,blob,sha)
            require(row['sha256'] not in ids and row['origin_row'] not in ordinals,'duplicate key/ordinal')
            ids.add(row['sha256']);ordinals.add(row['origin_row'])
            ph=row['pcm_sha256'];require(ph not in seen,'cross-manifest PCM alias')
            seen.add(ph);hints+=r['label_hint_cp'] is not None;roles[r['role']]+=1;source_refs.add(r['source_ref']);hint_classes[hint_class(r)]+=1
            if ph in known_pcm:
                aliases+=1
                continue
            overlaps+=row['frames_sha256'] in known_frame
            rows.append(row)
    technical_count=0; technical_roles=collections.Counter(); technical_terms=set(); technical_sources={}
    from technical_hint_rows import load_rows
    for path,sha in technical_specs:
        require(sha not in manifest_hashes,'duplicate technical receipt')
        manifest_hashes.add(sha)
        for row in load_rows(path,sha):
            require(row['sha256'] not in ids and row['origin_row'] not in ordinals,'duplicate technical key/ordinal')
            ids.add(row['sha256']);ordinals.add(row['origin_row'])
            ph=row['pcm_sha256'];require(ph not in seen,'cross-receipt PCM alias')
            seen.add(ph);technical_count+=1
            e=json.loads(row['extra']);require(technical_sources.setdefault(e['source_sha256'],sha)==sha,'cross-receipt technical source overlap');technical_roles[e['role']]+=1;technical_terms.add(e['label_hint_word'])
            hints+=1;roles[e['role']]+=1;hint_classes[e['label_hint_class']]+=1;source_refs.add(e['source_ref'])
            if ph in known_pcm:
                aliases+=1
                continue
            overlaps+=row['frames_sha256'] in known_frame
            rows.append(row)
    # Reserve destination exclusively; delete only our failed copy.
    owned=False
    c=None
    try:
        with output.open('xb') as f:
            owned=True
            with base.open('rb') as src:
                shutil.copyfileobj(src,f)
        c=sqlite3.connect(output)
        inserted,skipped=pool.insert_rows(c,rows)
        require(inserted==len(rows) and skipped==0,'unexpected insert conflict')
        replay=pool.insert_rows(c,rows)
        require(replay==(0,len(rows)),'replay not idempotent')
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
        require(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
                    c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),
                'prior rows modified')
        require(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior metadata modified')
        require(c.execute('pragma integrity_check').fetchone()==('ok',),'copy corrupt')
        require(c.execute('pragma foreign_key_check').fetchall()==[],'copy foreign key violation')
        final=c.execute('select count(*) from tokens').fetchone()[0]
        require(final==base_count+inserted,'count mismatch')
        c.close();c=None
        require(H(base.read_bytes())==base_sha,'source mutated')
    except BaseException:
        if c is not None:
            c.close()
        if owned:
            output.unlink(missing_ok=True)
        raise
    finally:
        s.close()
    return dict(base_rows=base_count,actual_candidates=len(seen),sources=len(source_refs),
                exact_existing_pcm_aliases=aliases,known_base_pcm_distinct=len(known_pcm),
                frame_hash_overlap_retained=overlaps,inserted=inserted,repeat_inserted=0,final_rows=final,
                source_label_hints=hints,verified_lexical=0,verified_hit_increment=0,
                roles=dict(roles),technical_candidates=technical_count,technical_roles=dict(technical_roles),technical_terms=len(technical_terms),hint_classes=dict(hint_classes),original_sha256=base_sha,copy_sha256=H(output.read_bytes()),
                production_safe=False,all_prior_rows_equal=True)


if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--base',type=pathlib.Path,required=True)
    ap.add_argument('--base-sha256',required=True)
    ap.add_argument('--output-copy',type=pathlib.Path,required=True)
    ap.add_argument('--manifest',nargs=2,action='append',metavar=('PATH','SHA256'),required=True)
    ap.add_argument('--technical-receipt',nargs=2,action='append',metavar=('PATH','SHA256'),default=[])
    a=ap.parse_args()
    print(J(run(a.base,a.output_copy,a.base_sha256,[(pathlib.Path(p),h) for p,h in a.manifest],[(pathlib.Path(p),h) for p,h in a.technical_receipt])))
