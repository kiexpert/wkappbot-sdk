"""Explicit CC0 isolated pronunciation acquisition, prior receipt deny and no raw retention."""
from pathlib import Path
import argparse,base64,gzip,hashlib,json,struct,subprocess,urllib.request,urllib.error,time
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 pronunciation research)'
PINS={'prior87/manifest.json':'58d7174b56c295c8839047f6c6e558263066a1a796c80f391cf4c5fe85736f6b',
      'prior10/manifest.json':'b2ad43560cb5ee75533599c6e09e4dd253b65bf5848a1b0da121fc84910b29cf',
      'prior11/candidates.json':'e933f3bd37b32f3eeed0f1e4abe51363be9e9919ba1451d93e674c927b1e26e8',
      'priorv2/candidates.json':'fd59d9fff4f77aa6c826838db15a212bdf10aa1df94ca774c225e345a7d007f6',
      'source-manifest.json':'d018b281a0a2323a95c03bb538fa1590d3c53aed7763e1a7ef5f850f39209ff1',
      'record-id-proof.json':'f9bb8877bf68a9745b525dc0e40e07f5c390233342552d656e1e172d69022e1f',
      'speaker-group-proof.json':'c39003460ec43a8c057ff5fd57cbda7ddf106cb7131ba0d661390253ee2cbee2',
      'rank15_core.py':'b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'}
def check(ok,msg):
    if not ok:raise ValueError(msg)
def exact(name,sha):
    b=(D/name).read_bytes();check(H(b)==sha,'SHA mismatch '+str(name));return b
def deny(r):
    source=set();sha1=set();mid=set();pcm=set();frames=set();n=0;files=[]
    for p in ('prior87','prior10'):
        name=p+'/manifest.json';m=json.loads(exact(name,PINS[name]));files.append(dict(name=name,sha=PINS[name]))
        name=p+'/'+m['source_manifest_file'];h=m['source_manifest_gzip_sha256'];a=json.loads(gzip.decompress(exact(name,h)))
        check(len(a)==m['source_entries'],'prior source count')
        files.append(dict(name=name,sha=h))
        for x in a.values():source.add(x['source_sha256']);sha1.add(x.get('source_sha1'));mid.add(x.get('source_media_id'))
        for x in m['parts']:
            name=p+'/'+x['file'];rows=[json.loads(z) for z in gzip.decompress(exact(name,x['sha256'])).splitlines()]
            check(len(rows)==x['rows'],'prior observation count');n+=len(rows);files.append(dict(name=name,sha=x['sha256']))
            for z in rows:
                check(H(base64.b64decode(z['frames_base64']))==z['frames_sha256'],'prior packed hash')
                frames.add(z['frames_sha256']);pcm.update(z.get(k) for k in ('pcm_sha256','source_pcm_sha256','source_variant_sha256'))
    check(n==2328 and len(source)==96,'historical deny mismatch')
    for p in ('prior11','priorv2'):
        name=p+'/candidates.json';z=json.loads(exact(name,PINS[name]));files.append(dict(name=name,sha=PINS[name]))
        check(len(z['sources'])==11,'prior cohort count')
        for x in z['sources']:
            s=x['source'];source.add(s['source_sha']);sha1.add(s['source_sha1']);mid.add(s['source_media_id']);pcm.add(s['pcm_sha'])
            for o in x['observations']:
                n+=1;check(H(r.pack_codes(o['codes']))==o['rank_sha'],'prior rank hash')
                frames.add(o['rank_sha']);pcm.add(o['pcm_sha'])
    check(len(source)==118 and n==2416,'full prior count')
    return source,sha1,mid,pcm,frames,files
def ff(*a,input):
    return subprocess.run(['ffmpeg','-nostdin','-v','error',*a],input=input,capture_output=True,check=True,timeout=40).stdout
def main():
    exact('rank15_core.py',PINS['rank15_core.py'])
    import rank15_core as r
    source,sha1,mid,pcm,frames,files=deny(r)
    m=json.loads(exact('source-manifest.json',PINS['source-manifest.json']))
    rec=json.loads(exact('record-id-proof.json',PINS['record-id-proof.json']))
    sp=json.loads(exact('speaker-group-proof.json',PINS['speaker-group-proof.json']))
    ms={x['source_media_id'] for x in m['sources']}
    check(len(ms)==12 and ms=={x['source_media_id'] for x in rec['records']}=={x['source_media_id'] for x in sp['sources']},'proof coverage')
    check(all(x['speaker_group']=='Q1357738' for x in sp['sources']),'speaker group')
    p0=set(pcm);f0=set(frames);out=[];excluded=list(m['excluded']);errors=[];actual=0
    def save():
        valid=[o for x in out for o in x['observations'] if o['valid']]
        eligible=[o for o in valid if o['candidate_eligible']]
        z=dict(scope='HUMAN_NORMAL_ISOLATED, not whisper; source label advisory, no confirmed',prior_receipts=files,
               requested_metadata=m['requested'],metadata_eligible=len(m['sources']),prior_source_entries=119,
               prior_unique_source_hashes=118,prior_observation_count=2416,actual_source_clips=actual,
               completed_source_novel=len(out),actual_observations=sum(len(x['observations']) for x in out),
               valid=len(valid),eligible=len(eligible),confirmed_hits=0,autoaccept=False,excluded=excluded,errors=errors,sources=out)
        p=D/'candidates.json';q=p.with_suffix('.tmp');q.write_text(json.dumps(z,ensure_ascii=False,indent=2)+'\n');q.replace(p)
        agg=dict(actual_source_clips=actual,novel_source_clips=len(out),source_groups=len({x['source']['source_group_hint'] for x in out}),
                 actual_seconds=sum(x['source']['samples'] for x in out)/16000,labels=len({x['source']['label'] for x in out}),
                 actual_observations=z['actual_observations'],valid=len(valid),eligible=len(eligible),
                 distinct_new_pcm=len({o['pcm_sha'] for o in eligible}),distinct_new_rank=len({o['rank_sha'] for o in eligible}),
                 positions=sum(len(o['codes']) for o in eligible),errors=errors,prior_source_entries=119,prior_unique_source_hashes=118,
                 prior_observation_count=2416,prior_deny_pcm_count=len(p0-{None}),prior_deny_frames_count=len(f0),
                 confirmed_hits=0,lexical_score=None,candidate_sha=H(p.read_bytes()))
        (D/'aggregate.json').write_text(json.dumps(agg,indent=2)+'\n')
    for s in m['sources']:
        if s['source_sha1'] in sha1 or s['source_media_id'] in mid:
            excluded.append([s['title'],'prior_source_duplicate']);save();continue
        try:
            with urllib.request.urlopen(urllib.request.Request(s['audio_url'],headers={'User-Agent':UA}),timeout=45) as z:src=z.read(s['bytes']+1)
            check(len(src)==s['bytes'] and hashlib.sha1(src).hexdigest()==s['source_sha1'] and src[:4]==b'RIFF','source bytes mismatch')
            actual+=1;sh=H(src);p=ff('-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1',input=src);ph=H(p)
            if sh in source or ph in pcm:excluded.append([s['title'],'prior_source_duplicate']);save();continue
            check(len(p)>1024,'short PCM')
            obs=[]
            for rate in (1,1.5,2,3):
                recipe=None if rate==1 else 'atempo=1.5,atempo=2' if rate==3 else f'atempo={rate}'
                q=p if recipe is None else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1',input=p)
                codes=r.sketch(q) if len(q)>=1024 else [];qsha=H(q);rh=H(r.pack_codes(codes));v=bool(r.valid_sequence(codes));dup=qsha in pcm or rh in frames
                obs.append(dict(rate=rate,recipe=recipe,samples=len(q)//2,pcm_sha=qsha,rank_sha=rh,codes=codes,valid=v,
                                candidate_eligible=v and not dup,duplicate_exact_pcm_or_rank=dup,confirmed_hits=0,autoaccept=False,standard=False))
                if v:frames.add(rh)
                pcm.add(qsha)
            out.append(dict(source=s|dict(source_sha=sh,pcm_sha=ph,samples=len(p)//2,mode='HUMAN_NORMAL_ISOLATED',noise='UNMEASURED',role='ARCHIVE_ONLY_SOURCE_LABEL_HINT'),observations=obs))
            source.add(sh);sha1.add(s['source_sha1']);mid.add(s['source_media_id']);pcm.add(ph);save();print('verified',s['source_media_id'],len(out),flush=True)
            del src,p,q
            time.sleep(2)
        except urllib.error.HTTPError as e:
            errors.append(dict(type='HTTPError',status=e.code,retry_after=e.headers.get('Retry-After')));save();print('STOP',e.code,flush=True);break
        except Exception as e:
            errors.append(dict(type=type(e).__name__));save();print('STOP',type(e).__name__,str(e)[:150],flush=True);break
    save();print((D/'aggregate.json').read_text(),flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:main()
    else:p.print_help()
