import pathlib,json,hashlib,collections,sqlite3
import rank15_core as rank
P=pathlib.Path(__file__).resolve().parent;R=P.parent;H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='70b84c04fbc5de6ddb65b7d47a22342a9dbbfb145a43f7ef87d1e1ef4c786c38'
sel=json.loads((P/'selection-manifest.json').read_text());assert sel['design_sha']==des
mr=json.loads((P/'model-receipt.json').read_text());acq={x['row_idx']:x for x in json.loads((P/'audio-acquisition.json').read_text())}
old=json.loads((R/'zeroth-tech-fallback/utterance-archive.json').read_text())['rows'];deny={x['source_sha'] for x in old};deny_pcm={x['pcm_sha'] for x in old}
for p in (R/'held-recovery/prior.json',R/'held-recovery/new.json',R/'held-recovery/aligned-hints.json'):
 q=json.loads(p.read_text())['hints'];deny|={x['source_sha'] for x in q};deny_pcm|={o['pcm_sha'] for x in q for o in x['observations']}
db=R/'held-recovery/main_pool.sqlite';assert H(db.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);deny_pcm|={x[0] for x in c.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
sources=[];hints=[];seen=set();dups=0
for x in sel['selection']:
 p=P/'checkpoints'/f"{x['row_idx']}.json";q=json.loads(p.read_text());s=q['source'];assert q['design_sha']==des and q['model_sha']==mr['sha256'] and s['source_id_sha']==x['source_id_sha'] and s['source_sha']==acq[x['row_idx']]['source_sha']
 s['checkpoint_sha']=H(p.read_bytes());s['historical_source_overlap']=s['source_sha'] in deny or s['pcm_sha'] in deny_pcm
 for h in q['hints']:
  assert h['source_sha']==s['source_sha'] and h['source_row']==x['row_idx'] and not h['autoaccept'] and h['confirmed_hits']==0
  assert h['term'] in x['eligible_terms'] and 0<=h['start_sample']<h['end_sample']<=s['samples']
  for o in h['observations']:
   assert H(rank.pack_codes(o['codes']))==o['rank_sha'] and bool(rank.valid_sequence(o['codes']))==o['valid']
   o['duplicate_pcm']=o['pcm_sha'] in seen or o['pcm_sha'] in deny_pcm;seen.add(o['pcm_sha']);dups+=o['duplicate_pcm']
   o['candidate_eligible']=o['valid'] and not o['duplicate_pcm'] and not s['historical_source_overlap'];o['confirmed_hits']=0;o['autoaccept']=False
  hints.append(h)
 sources.append(s)
rows=[(h,o) for h in hints for o in h['observations']]
summary=dict(role='TRAIN_HINT_ONLY',actual_source_clips=len(sources),actual_source_groups=len({s['source_group_sha'] for s in sources}),actual_seconds=sum(s['samples'] for s in sources)/16000,historical_source_overlap=sum(s['historical_source_overlap'] for s in sources),actual_word_hints=len(hints),actual_rate_observations=len(rows),valid=sum(o['valid'] for h,o in rows),duplicates=dups,eligible=sum(o['candidate_eligible'] for h,o in rows),eligible_terms=sorted({h['term'] for h,o in rows if o['candidate_eligible'] and o['rate']==1}),term_counts=dict(collections.Counter(h['term'] for h in hints)),hint_groups=len({h['source_group_sha'] for h in hints}),by_rate={str(rate):{'actual':sum(o['rate']==rate for h,o in rows),'eligible':sum(o['rate']==rate and o['candidate_eligible'] for h,o in rows)} for rate in [1,1.5,2]},confirmed_hits=0,score=None,qualification='Actual normal Korean read speech, exact corpus transcript and unconditioned Korean Vosk token/time agreement, possible model/corpus overlap, not technical YouTube or human-adjudicated standalone ground truth. All candidates nonactive; no training/automatic acceptance claim.')
(P/'candidates.json').write_text(json.dumps(dict(design_sha=des,model_sha=mr['sha256'],sources=sources,hints=hints,summary=summary),ensure_ascii=False,indent=2))
(P/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2));print(json.dumps(summary,ensure_ascii=False))
