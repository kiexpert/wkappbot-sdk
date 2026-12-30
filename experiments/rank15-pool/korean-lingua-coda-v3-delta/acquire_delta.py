"""One explicit bounded resume of only two previously uncollected CC0 files."""
from pathlib import Path
import argparse,hashlib,json,sqlite3,subprocess,urllib.request,urllib.error,time
from contextlib import closing
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
BASE='a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73'
OLD='61e51bbbd50c991f33b42c111787ace794b585a188738bfe1ccdc0195ac45ff2'
PINS={'source-manifest.json':'d018b281a0a2323a95c03bb538fa1590d3c53aed7763e1a7ef5f850f39209ff1','record-id-proof.json':'f9bb8877bf68a9745b525dc0e40e07f5c390233342552d656e1e172d69022e1f','speaker-group-proof.json':'c39003460ec43a8c057ff5fd57cbda7ddf106cb7131ba0d661390253ee2cbee2',
      'rank15_core.py':'b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'}
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 pronunciation research)'
def check(ok,msg):
    if not ok:raise ValueError(msg)
def ff(*a,input):
    return subprocess.run(['ffmpeg','-nostdin','-v','error',*a],input=input,capture_output=True,check=True,timeout=40).stdout
def main(base,old):
    check(not (D/'candidates.json').exists(),'one attempt only; already has receipt')
    check(H(base.read_bytes())==BASE and H(old.read_bytes())==OLD,'base or historical receipt SHA')
    for name,h in PINS.items():check(H((D/name).read_bytes())==h,'pin mismatch')
    import rank15_core as r
    m=json.loads((D/'source-manifest.json').read_text());oldr=json.loads(old.read_text())
    done={x['source']['source_media_id'] for x in oldr['sources']}
    pending=[x for x in m['sources'] if x['source_media_id'] not in done]
    check(len(done)==10 and oldr['eligible']==40 and [x['source_media_id'] for x in pending]==['M149544473','M149537830'],'not exact original pending pair')
    check(oldr['errors']==[dict(type='HTTPError',status=429,retry_after='600')],'historical stop mismatch')
    with closing(sqlite3.connect(base.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)) as c:
        pcm=set();source=set();frames=set()
        for b,p,e in c.execute('select frames_blob,pcm_sha256,extra from tokens'):
            frames.add(H(b))
            if p:pcm.add(p)
            if e:
                x=json.loads(e)
                if isinstance(x,dict):
                    for k,v in x.items():
                        if isinstance(v,str) and len(v)==64:
                            if 'source'in k and 'sha'in k:source.add(v)
                            if 'pcm'in k and 'sha'in k:pcm.add(v)
        check(c.execute('select count(*) from tokens').fetchone()==(118570,),'wrong base count')
    p0=len(pcm);f0=len(frames);out=[];excluded=[];errors=[];actual=0
    def save():
        valid=[o for x in out for o in x['observations'] if o['valid']]
        eligible=[o for o in valid if o['candidate_eligible']]
        z=dict(scope='CC0 HUMAN_NORMAL_ISOLATED source hints, exact bounded delta, no confirmed',
               prior_receipt_sha=OLD,prior_base_sha=BASE,requested_metadata=m['requested'],metadata_eligible=12,
               pending_source_media_ids=[x['source_media_id'] for x in pending],actual_source_clips=actual,
               completed_source_novel=len(out),actual_observations=sum(len(x['observations']) for x in out),
               valid=len(valid),eligible=len(eligible),confirmed_hits=0,autoaccept=False,excluded=excluded,errors=errors,sources=out)
        p=D/'candidates.json';tmp=p.with_suffix('.tmp');tmp.write_text(json.dumps(z,ensure_ascii=False,indent=2)+'\n');tmp.replace(p)
        agg=dict(actual_sources=actual,novel_sources=len(out),source_groups=len({x['source']['source_group_hint'] for x in out}),
                 seconds=sum(x['source']['samples'] for x in out)/16000,labels=len({x['source']['label'] for x in out}),
                 valid=len(valid),eligible=len(eligible),rank_codes=sum(len(x['codes']) for x in eligible),
                 prior_known_pcm=p0,prior_rank_hashes=f0,errors=errors,confirmed_hits=0,candidate_sha=H(p.read_bytes()))
        (D/'aggregate.json').write_text(json.dumps(agg,indent=2)+'\n')
    save()
    for s in pending:
        try:
            with urllib.request.urlopen(urllib.request.Request(s['audio_url'],headers={'User-Agent':UA}),timeout=45) as z:src=z.read(s['bytes']+1)
            check(len(src)==s['bytes'] and hashlib.sha1(src).hexdigest()==s['source_sha1'] and src[:4]==b'RIFF','source SHA1 mismatch')
            actual+=1;sh=H(src);p=ff('-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1',input=src);ph=H(p)
            if sh in source or ph in pcm:excluded.append([s['title'],'prior_source_duplicate']);save();continue
            check(len(p)>1024,'short PCM');obs=[]
            for rate in (1,1.5,2,3):
                recipe=None if rate==1 else 'atempo=1.5,atempo=2' if rate==3 else f'atempo={rate}'
                q=p if recipe is None else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1',input=p)
                codes=r.sketch(q) if len(q)>=1024 else [];qsha=H(q);rh=H(r.pack_codes(codes));v=bool(r.valid_sequence(codes));dup=qsha in pcm or rh in frames
                obs.append(dict(rate=rate,recipe=recipe,samples=len(q)//2,pcm_sha=qsha,rank_sha=rh,codes=codes,valid=v,candidate_eligible=v and not dup,duplicate_exact_pcm_or_rank=dup,confirmed_hits=0,autoaccept=False,standard=False))
                if v:frames.add(rh)
                pcm.add(qsha)
            out.append(dict(source=s|dict(source_sha=sh,pcm_sha=ph,samples=len(p)//2,mode='HUMAN_NORMAL_ISOLATED',noise='UNMEASURED',role='ARCHIVE_ONLY_SOURCE_LABEL_HINT'),observations=obs))
            source.add(sh);pcm.add(ph);save();print('verified',s['source_media_id'],len(out),flush=True)
            del src,p,q
            time.sleep(2)
        except urllib.error.HTTPError as e:
            errors.append(dict(type='HTTPError',status=e.code,retry_after=e.headers.get('Retry-After')));save();print('STOP',e.code,flush=True);break
        except Exception as e:
            errors.append(dict(type=type(e).__name__));save();print('STOP',type(e).__name__,str(e)[:150],flush=True);break
    save();print((D/'aggregate.json').read_text(),flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');p.add_argument('--base',type=Path);p.add_argument('--old-receipt',type=Path);a=p.parse_args()
    if not a.run:p.print_help()
    elif not(a.base and a.old_receipt):p.error('--run requires explicit base and old receipt')
    else:main(a.base,a.old_receipt)
