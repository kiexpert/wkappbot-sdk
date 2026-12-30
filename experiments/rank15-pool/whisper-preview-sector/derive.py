"""Explicitly licensed self-recorded public Freesound player previews; no originals or raw retention."""
from pathlib import Path
import hashlib,json,re,subprocess,urllib.request,argparse,html
H=lambda x:hashlib.sha256(x).hexdigest()
D=Path(__file__).resolve().parent
PINS=[
 dict(id=131267,creator='bettsashl',title='didyou.aiff',site='https://freesound.org/people/bettsashl/sounds/131267/',license='CC BY 3.0',license_url='https://creativecommons.org/licenses/by/3.0/',source_hint='Did you see that.',self_statement='Recorded by myself on an iMac built in microphone',duration=0.986),
 dict(id=252653,creator='OnlyTheGhosts',title='Listen_whisper_vocal_by_OnlyTheGhosts.wav',site='https://freesound.org/people/OnlyTheGhosts/sounds/252653/',license='CC BY 4.0',license_url='https://creativecommons.org/licenses/by/4.0/',source_hint='Listen',self_statement='My voice using a cheap microphone',duration=8.459)
]
R={1:None,1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
def fetch(url,limit):
    with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':'Mozilla/5.0'}),timeout=25) as r:
        if r.status!=200:raise ValueError('not public HTTP200')
        b=r.read(limit+1)
    if len(b)>limit:raise ValueError('size bound')
    return b
def ff(raw,tempo=None):
    cmd=['ffmpeg','-nostdin','-v','error']
    if tempo:cmd+=['-f','s16le','-ar','16000','-ac','1']
    cmd+=['-i','pipe:0']
    if tempo:cmd+=['-af',tempo]
    return subprocess.run(cmd+['-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=15).stdout
def main(only=None):
    import rank15_core as core
    if H((D/'rank15_core.py').read_bytes())!='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a':raise ValueError('extractor SHA')
    prior=json.loads((D/'candidates.json').read_text()) if only else {}
    srcs=[x for x in prior.get('sources',[]) if x['id']!=only];rows=[x for x in prior.get('candidates',[]) if x['source_id']!=only];fail=[x for x in prior.get('failures',[]) if x['source_id']!=only]
    for p in PINS:
        if only and p['id']!=only:continue
        try:
            page=fetch(p['site'],1024*1024)
            t=html.unescape(page.decode('utf-8'))
            if p['self_statement'] not in t or p['license_url'].replace('https://','://') not in t:raise ValueError('author or license evidence missing')
            urls=re.findall(r'data-mp3="(https://cdn\.freesound\.org/previews/\d+/\d+_\d+-lq\.mp3)"',t)
            urls={u for u in urls if '/'+str(p['id'])+'_' in u}
            if len(urls)!=1:raise ValueError('explicit player rendition ambiguous')
            url=urls.pop()
            raw=fetch(url,1024*1024);pcm=ff(raw)
            if abs(len(pcm)/32000-p['duration'])>.2:raise ValueError('preview duration mismatch')
            src=dict(p,preview_url=url,page_sha=H(page),source_sha=H(raw),source_bytes=len(raw),source_pcm_sha=H(pcm),source_samples=len(pcm)//2,
                     source_kind='OFFICIAL_PUBLIC_PLAYER_MP3_PREVIEW_NOT_ORIGINAL',mode='SOURCE_DESCRIBED_SELF_RECORDED_HUMAN_WHISPER',license_scope=p['license'],noise='UNMEASURED')
            new=[]
            for rate,recipe in R.items():
                b=ff(pcm,recipe) if recipe else pcm
                codes=core.sketch(b); packed=core.pack_codes(codes)
                if not core.valid_sequence(codes):raise ValueError('invalid rank')
                new.append(dict(source_id=p['id'],source_sha=src['source_sha'],parent_pcm_sha=src['source_pcm_sha'],pcm_sha=H(b),samples=len(b)//2,rank_sha=H(packed),codes=codes,
                       rate=rate,actual_rate=len(pcm)/len(b),recipe=recipe,dependent_variant=rate!=1,valid=True,
                       label=None,source_hint=p['source_hint'],scope='WHOLE_UTTERANCE_UNALIGNED',role='ARCHIVE_ONLY',mode=src['mode'],
                       noise='UNMEASURED',confirmed_hits=0,standard=False,autoaccept=False,training_eligible=False,lexical_join_eligible=False))
            if len({a['pcm_sha'] for a in new})!=4 or len({a['rank_sha'] for a in new})!=4:raise ValueError('dependent variant alias')
            srcs.append(src);rows.extend(new)
        except Exception as e:
            fail.append(dict(source_id=p['id'],reason=str(e)))
            if getattr(e,'code',None)==429:break
    result=dict(source_pin='03424958dc89fd8f7787bb87c310382c90d7e6f4',extractor_sha=H((D/'rank15_core.py').read_bytes()),
          sources=srcs,candidates=rows,failures=fail,source_count=len(srcs),valid=len(rows),distinct_rank=len(set(x['rank_sha'] for x in rows)),distinct_pcm=len(set(x['pcm_sha'] for x in rows)),codes_n=sum(len(x['codes']) for x in rows),
          lexical_accuracy=None,confirmed_hits=0,raw_retained=False,qualification=False,independent_speaker_count=None,
          ffmpeg_version=subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0])
    (D/'candidates.json').write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
    print({k:v for k,v in result.items() if k not in ('sources','candidates')})
if __name__=='__main__':
    a=argparse.ArgumentParser(description=__doc__);a.add_argument('--run',action='store_true');a.add_argument('--only',type=int,choices=[x['id'] for x in PINS]);args=a.parse_args()
    if args.run:main(args.only)
    else:a.print_help()
