from pathlib import Path
import json,hashlib,subprocess,collections
import numpy as np
import rank15_core as r
D=Path(__file__).resolve().parent;R=D.parent/'held-recovery';MEDIA=D.parent/'tech-rich-actual';H=lambda b:hashlib.sha256(b).hexdigest()
PINS={'prior.json':'544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7','new.json':'bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1'}
for p,h in PINS.items():assert H((R/p).read_bytes())==h
prior=json.loads((R/'prior.json').read_text());new=json.loads((R/'new.json').read_text())
h=[x for x in prior['hints']if x['split']=='TRAIN']+[x for x in new['hints']if x['split']=='TRAIN_HINT']
sources=[x for x in prior['sources']+new['sources']if x['split']in('TRAIN','TRAIN_HINT')]
assert len(h)==201 and len(sources)==18 and set(x['source']for x in sources)=={'fex','xous','asahi','zen','build','manufacture'}
assert all(x['label_role']=='INTERPRETER_AND_CAPTION_AGREEMENT_HINT' and not x.get('autoaccept',False) and x.get('confirmed_hits',0)==0 for x in h)
priorobs=[o for x in h for o in x['observations']];assert len(priorobs)==603
for o in priorobs:assert H(r.pack_codes(o['codes']))==o['rank_sha'] and bool(r.valid_sequence(o['codes']))==o['valid']
def ff(*args,input=None):return subprocess.run(['ffmpeg','-nostdin','-v','error',*args],input=input,capture_output=True,check=True,timeout=60).stdout
oldpcm={o['pcm_sha']for o in priorobs};oldrank={o['rank_sha']for o in priorobs if o['valid']};oldvalues={c for o in priorobs for c in o['codes']}
out=[];seen=set();source_receipts=[]
for s in sources:
    n=s['source'];audio=MEDIA/(n+'.mp3');assert H(audio.read_bytes())==s['audio_sha']
    off=s.get('segment_offset',180);seconds=s['excerpt_samples']/16000
    pcm=ff('-ss',str(off),'-i',str(audio),'-t',str(int(seconds)),'-ac','1','-ar','16000','-f','s16le','pipe:1')
    assert len(pcm)==s['excerpt_samples']*2 and H(pcm)==s['excerpt_pcm_sha']
    group=[x for x in h if x['source']==n and x['start_ms']>=1000*off and x['end_ms']<=1000*(off+seconds)]
    for x in group:
        ident=(n,x['start_ms'],x['end_ms'],x['term']);assert ident not in seen;seen.add(ident)
        start=round((x['start_ms']-1000*off)*16);end=round((x['end_ms']-1000*off)*16);clip=pcm[start*2:end*2]
        orig=x['observations'][0];assert orig['rate']==1 and H(clip)==orig['pcm_sha'] and len(clip)//2==orig['samples']
        codes=r.sketch(clip)if len(clip)>=1024 else [];assert codes==orig['codes'] and H(r.pack_codes(codes))==orig['rank_sha']
        q=ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af','atempo=1.5,atempo=2','-f','s16le','pipe:1',input=clip)
        codes=r.sketch(q)if len(q)>=1024 else [];sha=H(r.pack_codes(codes));valid=bool(r.valid_sequence(codes));ph=H(q)
        out.append(dict(source=n,source_sha=x['source_sha'],start_ms=x['start_ms'],end_ms=x['end_ms'],term=x['term'],parent_pcm_sha=orig['pcm_sha'],parent_rank_sha=orig['rank_sha'],rate=3,recipe='atempo=1.5,atempo=2',samples=len(q)//2,actual_duration_ratio=(len(clip)/len(q))if q else None,pcm_sha=ph,rank_sha=sha,codes=codes,valid=valid,pcm_novel_same_interval=ph not in {o['pcm_sha']for o in x['observations']},rank_novel_same_interval=valid and sha not in {o['rank_sha']for o in x['observations']if o['valid']},pcm_novel_prior_global=ph not in oldpcm,rank_novel_prior_global=valid and sha not in oldrank,role='TRAIN_HINT_DEPENDENT_RATE_VARIANT',label_role=x['label_role'],mode='HUMAN_NORMAL_TECHNICAL_TALK',noise='UNMEASURED',license='CC BY 4.0',confirmed_hits=0,autoaccept=False,standard=False))
    source_receipts.append(dict(source=n,source_audio_sha=s['audio_sha'],excerpt_offset=off,excerpt_samples=s['excerpt_samples'],excerpt_pcm_sha=s['excerpt_pcm_sha'],verified_interval_count=len(group)))
    print(n,off,len(group),len(out),flush=True)
assert len(out)==len(seen)==201
def st(z):
    v=[x for x in z if x['valid']]
    return dict(attempts=len(z),valid=len(v),invalid=len(z)-len(v),unique_pcm=len({x['pcm_sha']for x in z}),unique_valid_rank=len({x['rank_sha']for x in v}),novel_valid_rank_global_count=sum(x['rank_novel_prior_global']for x in v),unique_novel_rank_global=len({x['rank_sha']for x in v if x['rank_novel_prior_global']}),novel_pcm_global_count=sum(x['pcm_novel_prior_global']for x in z),novel_rank_same_interval=sum(x['rank_novel_same_interval']for x in v),novel_pcm_same_interval=sum(x['pcm_novel_same_interval']for x in z),valid_code_positions=sum(len(x['codes'])for x in v),distinct_values=len({c for x in v for c in x['codes']}),new_values_vs_prior=len({c for x in v for c in x['codes']}-oldvalues),terms_with_valid=len({x['term']for x in v}),terms_with_novel_rate_rank=len({x['term']for x in v if x['rank_novel_prior_global']}),median_code_positions=float(np.median([len(x['codes'])for x in v]))if v else None,actual_duration_ratio_range=[min(x['actual_duration_ratio']for x in z),max(x['actual_duration_ratio']for x in z)])
payload=dict(scope='TRAIN_HINT dependent variations only',confirmed_hits=0,autoaccept=False,source_receipts=source_receipts,candidates=out)
(D/'candidates.json').write_text(json.dumps(payload,indent=2,ensure_ascii=False)+'\n')
agg=dict(protocol_sha=H((D/'protocol.json').read_bytes()),prior_receipt_pins=PINS,excerpts_verified=len(source_receipts),source_groups=6,original_intervals=len(h),prior_rate_observations=len(priorobs),prior_valid=sum(o['valid']for o in priorobs),prior_unique_pcm=len(oldpcm),prior_unique_valid_rank=len(oldrank),prior_distinct_values=len(oldvalues),rate3=st(out),by_source={n:st([x for x in out if x['source']==n])for n in sorted(set(x['source']for x in out))},by_old_rate={str(rate):dict(valid=sum(o['valid']for o in priorobs if o['rate']==rate),median_code_positions=float(np.median([len(o['codes'])for o in priorobs if o['rate']==rate and o['valid']])),valid_code_positions=sum(len(o['codes'])for o in priorobs if o['rate']==rate and o['valid']))for rate in (1,1.5,2)},candidate_sha=H((D/'candidates.json').read_bytes()),independent_new_speakers=0,confirmed_hits=0,lexical_score=None)
(D/'aggregate.json').write_text(json.dumps(agg,indent=2)+'\n');print(json.dumps(agg['rate3']),flush=True)
