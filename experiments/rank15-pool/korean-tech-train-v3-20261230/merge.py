import pathlib,json,hashlib,collections,sqlite3
import rank15_core as rank
P=pathlib.Path(__file__).resolve().parent;R=P.parent;H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='b6cc35d2176d4ed560edf0bf32ca413b8a0b6f408106e759e87012c67be5b77c'
sel=json.loads((P/'selection-manifest.json').read_text());assert sel['design_sha']==des
mr=json.loads((P/'model-receipt.json').read_text());acq={x['row_idx']:x for x in json.loads((P/'audio-acquisition.json').read_text())}
old=json.loads((R/'zeroth-tech-fallback/utterance-archive.json').read_text())['rows'];deny={x['source_sha'] for x in old};deny_pcm={x['pcm_sha'] for x in old}
priorfile=R/'korean-tech-train/candidates.json';assert H(priorfile.read_bytes())==d['prior_candidates_sha']
prior=json.loads(priorfile.read_text());deny|={s['source_sha'] for s in prior['sources']};deny_pcm|={s['pcm_sha'] for s in prior['sources']}|{o['pcm_sha'] for h in prior['hints'] for o in h['observations']}
p2=R/'korean-tech-train-v2/candidates.json';assert H(p2.read_bytes())==d['prior_v2_candidates_sha'];prior2=json.loads(p2.read_text())
deny|={s['source_sha'] for s in prior2['sources']};deny_pcm|={s['pcm_sha'] for s in prior2['sources']}|{o['pcm_sha'] for h in prior2['hints'] for o in h['observations']}
prior_groups={s['source_group_sha'] for s in prior['sources']+prior2['sources']};prior_rows={s['row_idx'] for s in prior['sources']+prior2['sources']}
for p in (R/'held-recovery/prior.json',R/'held-recovery/new.json',R/'held-recovery/aligned-hints.json'):
 q=json.loads(p.read_text())['hints'];deny|={x['source_sha'] for x in q};deny_pcm|={o['pcm_sha'] for x in q for o in x['observations']}
db=R/'held-recovery/main_pool.sqlite';assert H(db.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);deny_pcm|={x[0] for x in c.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
sources=[];hints=[];seen=set();dups=0
for x in sel['selection']:
 p=P/'checkpoints'/f"{x['row_idx']}.json";q=json.loads(p.read_text());s=q['source'];assert q['design_sha']==des and q['model_sha']==mr['sha256'] and s['source_id_sha']==x['source_id_sha'] and s['source_sha']==acq[x['row_idx']]['source_sha']
 assert s['row_idx'] not in prior_rows
 s['checkpoint_sha']=H(p.read_bytes());s['previously_seen_source_group']=s['source_group_sha'] in prior_groups;s['historical_source_overlap']=s['source_sha'] in deny or s['pcm_sha'] in deny_pcm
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
summary=dict(role='TRAIN_HINT_ONLY',actual_source_clips=len(sources),actual_source_groups=len({s['source_group_sha'] for s in sources}),previously_seen_groups=len({s['source_group_sha'] for s in sources if s['previously_seen_source_group']}),new_groups=len({s['source_group_sha'] for s in sources if not s['previously_seen_source_group']}),actual_seconds=sum(s['samples'] for s in sources)/16000,historical_source_overlap=sum(s['historical_source_overlap'] for s in sources),actual_word_hints=len(hints),actual_rate_observations=len(rows),valid=sum(o['valid'] for h,o in rows),duplicates=dups,eligible=sum(o['candidate_eligible'] for h,o in rows),eligible_terms=sorted({h['term'] for h,o in rows if o['candidate_eligible'] and o['rate']==1}),term_counts=dict(collections.Counter(h['term'] for h in hints)),hint_groups=len({h['source_group_sha'] for h in hints}),by_rate={str(rate):{'actual':sum(o['rate']==rate for h,o in rows),'eligible':sum(o['rate']==rate and o['candidate_eligible'] for h,o in rows)} for rate in [1,1.5,2]},weak_rms_word_hints=sum(h['acoustic_diagnostic_1x']['weak_rms_dbfs_le35'] for h in hints),low_periodic_word_hints=sum(h['acoustic_diagnostic_1x']['low_periodic_fraction_le_0_4'] is True for h in hints),confirmed_hits=0,score=None,qualification='Actual normal Korean read speech, exact corpus transcript and unconditioned Korean Vosk token/time agreement, possible model/corpus overlap, not technical YouTube or human-adjudicated standalone ground truth. All candidates nonactive; no training/automatic acceptance claim.')
(P/'candidates.json').write_text(json.dumps(dict(design_sha=des,model_sha=mr['sha256'],sources=sources,hints=hints,summary=summary),ensure_ascii=False,indent=2))
(P/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2));print(json.dumps(summary,ensure_ascii=False))
