import pathlib,json,hashlib,gzip,sqlite3,collections
import rank15_core as rank
P=pathlib.Path(__file__).resolve().parent;R=P.parent;H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c'
m=json.loads((P/'source-manifest.json').read_text());assert m['design_sha']==des
old=[]
for p in [R/'public-pool-import-proof/experiments/human-rank15-candidates/20261230/source-provenance.json.gz',R/'public-pool-import-proof/experiments/human-rank15-candidates/20261230/delta-10/source-provenance.json.gz']:
 old+=list(json.load(gzip.open(p,'rt')).values())
assert len(old)==97
deny={x['source_sha256'] for x in old};deny_pcm=set()
for p in [R/'korean-tech-train/candidates.json',R/'korean-tech-train-v2/candidates.json']:
 j=json.loads(p.read_text());deny|={x['source_sha'] for x in j['sources']};deny_pcm|={x['pcm_sha'] for x in j['sources']}|{o['pcm_sha'] for x in j['hints'] for o in x['observations']}
for x in json.loads((R/'zeroth-tech-fallback/utterance-archive.json').read_text())['rows']:deny.add(x['source_sha']);deny_pcm.add(x['pcm_sha'])
for p in [R/'held-recovery/prior.json',R/'held-recovery/new.json',R/'held-recovery/aligned-hints.json']:
 j=json.loads(p.read_text())['hints'];deny|={x['source_sha'] for x in j};deny_pcm|={o['pcm_sha'] for x in j for o in x['observations']}
db=R/'public-pool-import-proof/ko-word-117761.sqlite';c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);assert c.execute('select count(*) from tokens').fetchone()[0]==117761
deny_pcm|={x[0] for x in c.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
seen=set();sources=[]
for s in m['sources']:
 p=P/'checkpoints'/(s['source_media_id']+'.json')
 if not p.exists():continue
 q=json.loads(p.read_text());x=q['source'];assert q['design_sha']==des and x['source_media_id']==s['source_media_id'] and x['source_sha1']==s['source_sha1'] and x['source_group']==s['source_group'] and x['source_record_id']==s['source_record_id'] and not x['autoaccept'] and not x['confirmed_hits']
 x['checkpoint_sha']=H(p.read_bytes());x['historical_source_overlap']=x['source_sha'] in deny or x['pcm_sha'] in deny_pcm
 assert [o['rate'] for o in q['observations']]==d['rate']
 for o in q['observations']:
  assert H(rank.pack_codes(o['codes']))==o['rank_sha'] and bool(rank.valid_sequence(o['codes']))==o['valid']
  o['duplicate_pcm']=o['pcm_sha'] in seen or o['pcm_sha'] in deny_pcm;seen.add(o['pcm_sha'])
  o['candidate_eligible']=o['valid'] and not o['duplicate_pcm'] and not x['historical_source_overlap']
 sources.append(q)
rows=[(x,o) for x in sources for o in x['observations']]
summary=dict(status='COMPLETE' if len(sources)==len(m['sources']) else 'PARTIAL_ACTUAL_ONLY',actual_source_recordings=len(sources),planned_recordings=len(m['sources']),source_groups=len({x['source']['source_group'] for x in sources}),actual_unique_labels=len({x['source']['label'] for x in sources}),historical_source_overlap=sum(x['source']['historical_source_overlap'] for x in sources),actual_rate_observations=len(rows),valid=sum(o['valid'] for x,o in rows),duplicate_pcm=sum(o['duplicate_pcm'] for x,o in rows),eligible=sum(o['candidate_eligible'] for x,o in rows),audio_only_exact_label_matches=sum(x['interpreter']['exact_label_match'] for x in sources),eligible_by_rate={str(rate):sum(o['candidate_eligible'] for x,o in rows if o['rate']==rate) for rate in d['rate']},confirmed_hits=0,score=None,qualification='Actual public CC0 isolated human normal recordings, source structured transcription only advisory; supplementary unconditioned interpreter match not independent human adjudication. No true whisper, no automatic acceptance, no recognition accuracy.')
(P/'candidates.json').write_text(json.dumps(dict(design_sha=des,sources=sources,summary=summary),ensure_ascii=False,indent=2))
(P/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2));print(json.dumps(summary,ensure_ascii=False))
