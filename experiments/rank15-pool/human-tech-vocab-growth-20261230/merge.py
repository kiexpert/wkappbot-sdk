import pathlib,json,hashlib,collections,sqlite3
import rank15_core as r
P=pathlib.Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());sha=H((P/'design.json').read_bytes())
prior=P.parent/'tech-align-diverse/aligned-hints.json';assert H(prior.read_bytes())==d['prior_train_test_receipt_sha']
old=json.loads(prior.read_text());oldsrc={x['source_sha'] for x in old['hints']};oldpcm={o['pcm_sha'] for x in old['hints'] for o in x['observations']}
db=P.parent/'public-pool-import-proof/main_pool.sqlite';assert H(db.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
pool=c.execute("select label,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK'").fetchall();assert len(pool)==3580
poollabs={x[0] for x in pool};poolpcm={x[1] for x in pool if x[1]}
srcs=[];h=[];seen=set();dups=0
for n in sorted(d['sources']):
 for off in d['segments']:
  f=P/'segments'/f'{n}-{off}.json';z=json.loads(f.read_text());s=z['source'];assert z['design_sha']==sha and z['model_sha']==d['model_sha']
  assert s['source']==n and s['segment_offset']==off and s['excerpt_samples']==1920000 and s['split']=='TRAIN_HINT'
  assert s['audio_sha'] not in oldsrc
  for x in z['hints']:
   assert x['source']==n and x['split']=='TRAIN_HINT' and x['source_sha']==s['audio_sha'] and x['term'] in d['terms'] and x['confirmed_hits']==0 and not x['autoaccept']
   assert off*1000<=x['start_ms']<x['end_ms']<=(off+120)*1000
   assert [q['rate'] for q in x['observations']]==[1,1.5,2]
   for q in x['observations']:
    assert H(r.pack_codes(q['codes']))==q['rank_sha'] and bool(r.valid_sequence(q['codes']))==q['valid']
    q['duplicate_pcm']=q['pcm_sha'] in seen or q['pcm_sha'] in oldpcm or q['pcm_sha'] in poolpcm
    dups+=q['duplicate_pcm'];seen.add(q['pcm_sha'])
    q['candidate_eligible']=q['valid'] and not q['duplicate_pcm'];q['confirmed_hits']=0;q['autoaccept']=False
   h.append(x)
  s['checkpoint_sha']=H(f.read_bytes());srcs.append(s)
assert len({(x['source'],x['start_ms'],x['end_ms']) for x in h})==len(h)
assert len(srcs)==10
for name in ('build','manufacture'):
 assert len({s['audio_sha'] for s in srcs if s['source']==name})==1
rows=[(x,q) for x in h for q in x['observations']]
labs={x['term'] for x,q in rows if q['rate']==1 and q['candidate_eligible']}
oldlabs={x['term'] for x in old['hints'] if x['split']=='TRAIN'}
summary=dict(status='TRAIN_HINT_CANDIDATE_ONLY',completed_segments=len(srcs),actual_source_seconds=sum(s['excerpt_samples'] for s in srcs)/16000,hints=len(h),observations=len(rows),valid=sum(q['valid'] for x,q in rows),duplicate_pcm=dups,candidate_eligible=sum(q['candidate_eligible'] for x,q in rows),unique_terms=len(labs),terms=sorted(labs),new_vs_official_en_terms=sorted(labs-poollabs),new_vs_prior77_terms=sorted(labs-oldlabs),source_counts={s:dict(collections.Counter(x['term'] for x in h if x['source']==s)) for s in d['sources']},by_rate={str(rate):dict(observations=sum(q['rate']==rate for x,q in rows),valid=sum(q['rate']==rate and q['valid'] for x,q in rows),eligible=sum(q['rate']==rate and q['candidate_eligible'] for x,q in rows)) for rate in [1,1.5,2]},eligible_sources=len({x['source_sha'] for x,q in rows if q['candidate_eligible']}),confirmed_hits=0,score=None,qualification='Actual recorded speech + interpreter/caption advisory agreement, source-level separation only, no human verified transcription, no recognition accuracy, no auto acceptance or active DB insertion.')
(P/'candidates.json').write_text(json.dumps(dict(design_sha=sha,model_sha=d['model_sha'],sources=srcs,hints=h,summary=summary),indent=2))
(P/'summary.json').write_text(json.dumps(summary,indent=2));print(json.dumps(summary))
