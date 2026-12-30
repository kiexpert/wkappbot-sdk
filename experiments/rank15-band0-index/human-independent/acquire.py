"""Bounded, explicit CC0 Korean pronunciations; no raw retained."""
from pathlib import Path
import argparse,hashlib,json,urllib.parse,urllib.request,urllib.error,subprocess,time
D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
UA='Rank15 acoustic research audit/1.0; public CC0 pronunciation metadata'
# Freeze 12 prior-list pageids; repeated label 남 first, multiple public source groups.
PINS=(80623320,80602543,80602538,80623333,80623322,142401231,169442936,169443292,169442683,149539509,149537868,149537869)
R={1:None,1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
def check(ok,msg):
    if not ok:raise ValueError(msg)
def get(url,maximum):
    with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':UA}),timeout=20) as f:
        check(f.status==200,'non200');b=f.read(maximum+1)
    check(len(b)<=maximum,'size cap');return b
def api(**kw):
    b=get('https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(dict(format='json',**kw)),2*1024*1024)
    return json.loads(b),H(b)
def ff(raw,recipe=None):
    cmd=['ffmpeg','-nostdin','-v','error']
    if recipe:cmd+=['-f','s16le','-ar','16000','-ac','1']
    cmd+=['-i','pipe:0']
    if recipe:cmd+=['-af',recipe]
    return subprocess.run(cmd+['-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=15).stdout
def claim_values(entity,p):
    return [x['mainsnak'].get('datavalue',{}).get('value') for x in entity.get('claims',entity.get('statements',{})).get(p,[]) if x.get('rank')!='deprecated']
def main():
    import sys
    sys.path.insert(0,str(D.parent.parent/'rank15-expansion'))
    import rank15_core as c
    check(H(Path(c.__file__).read_bytes())=='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a','extractor')
    old=D.parent/'human-ko'
    rawmeta=(D/'source-selection.json').read_bytes();rawold=(old/'sources.json').read_bytes();rawobs=(old/'human-observations.json').read_bytes()
    expected=json.loads((D/'repository-inputs.json').read_text())
    check(H(rawmeta)==expected['source_selection_sha256'] and H(rawold)==expected['prior_repo_sources_sha256'] and H(rawobs)==expected['prior_repo_observations_sha256'],'repo input pin mismatch')
    prior=json.loads(rawold);priorobs=json.loads(rawobs);meta={x['pageid']:x for x in json.loads(rawmeta)}
    check(len(prior)==25 and all(i in meta for i in PINS) and not ({x['pageid'] for x in prior}&set(PINS)) and not any(meta[i]['label'] in ('나','너','눈') for i in PINS),'prior exclusions')
    out=dict(design=dict(pins=PINS,source_list_sha=H(rawmeta),exclude_source_receipt_sha=H(rawold),exclude_observations_sha=H(rawobs)),sources=[],observations=[],errors=[],raw_retained=False,confirmed_hits=0)
    def save():
        (D/'receipt-replay.json').write_text(json.dumps(out,indent=2,ensure_ascii=False,sort_keys=True)+'\n')
    try:
        docs,mdsha=api(action='query',prop='imageinfo|info',pageids='|'.join(map(str,PINS)),iiprop='url|sha1|size|extmetadata')
        time.sleep(2)
        entities,entsha=api(action='wbgetentities',ids='|'.join('M'+str(i) for i in PINS),props='claims')
    except Exception as e:
        out['errors'].append(dict(phase='metadata',reason=str(e),http=getattr(e,'code',None)));save();return
    oldsrc={a['sha256'] for a in prior};oldpcm={a['pcm_sha256'] for a in priorobs};oldrank={H(c.pack_codes(a['codes'])) for a in priorobs}
    for i in PINS:
        try:
            d=docs['query']['pages'][str(i)];z=d['imageinfo'][0];e=z['extmetadata'];w=entities['entities']['M'+str(i)];label=meta[i]['label']
            def ev(k):return e[k]['value']
            check(ev('LicenseShortName') in ('CC0','CC0 1.0') and '/publicdomain/zero/1.0/' in ev('LicenseUrl'),'license')
            language=claim_values(w,'P407');trans=claim_values(w,'P9533');licenses=claim_values(w,'P275')
            check(any(isinstance(v,dict) and v.get('id')=='Q9176' for v in language),'structured language missing/mismatch')
            check(any(isinstance(v,dict) and v.get('text')==label and v.get('language')=='ko' for v in trans),'structured exact Korean label missing/mismatch')
            check(any(isinstance(v,dict) and v.get('id')=='Q6938433' for v in licenses),'structured license missing/mismatch')
            ll=claim_values(w,'P10369');check(len(ll)==1 and isinstance(ll[0],str),'Lingua Libre recording ID missing')
            author=meta[i]['title'].split('(kor)-',1)[1].rsplit('-',1)[0]
            # Group the known alternate uploader spelling conservatively.
            group='호로조' if author in ('호로조','Jeebeen (호로조)') else author
            check(author in ev('Artist') or group in ev('Artist'),'author metadata mismatch')
            check(z['url'].startswith('https://upload.wikimedia.org/wikipedia/commons/') and 1000<z['size']<500000,'media bounds')
            time.sleep(2)
            raw=get(z['url'],500000)
            check(len(raw)==z['size'] and hashlib.sha1(raw).hexdigest()==z['sha1'],'source bytes mismatch')
            check(H(raw) not in oldsrc,'prior source alias')
            pcm=ff(raw);check(H(pcm) not in oldpcm,'prior source PCM alias')
            s=dict(pageid=i,title=meta[i]['title'],source_id=ll[0],source_label_hint=label,source_author=author,source_family=group,
               source_page=d['canonicalurl'] if 'canonicalurl' in d else z['descriptionurl'],page_revision=d['lastrevid'],source_url=z['url'],source_sha=H(raw),source_sha1=z['sha1'],source_pcm_sha=H(pcm),samples=len(pcm)//2,bytes=z['size'],
               license='CC0-1.0',license_url='https://creativecommons.org/publicdomain/zero/1.0/',metadata_sha=mdsha,structured_claims_sha=entsha,scope='ISOLATED_SOURCE_CAPTION_HINT',phonation='NORMAL_HUMAN_RECORDING_NOT_WHISPER')
            rows=[]
            for rate,recipe in R.items():
                x=ff(pcm,recipe) if recipe else pcm
                codes=c.sketch(x);check(c.valid_sequence(codes),'invalid rank')
                digest=H(c.pack_codes(codes));psha=H(x)
                check(digest not in oldrank and psha not in oldpcm,'prior frame/PCM alias')
                rows.append(dict(pageid=i,label_hint=label,source_family=group,source_sha=s['source_sha'],source_pcm_sha=s['source_pcm_sha'],rate=rate,recipe=recipe,actual_rate=len(pcm)/len(x),pcm_sha=psha,samples=len(x)//2,codes=codes,rank_sha=digest,
                    tag='human-normal-candidate-only',noise='UNMEASURED',bit15='UNKNOWN',confirmed=False,hits=0,standard=False,autoaccept=False,training=False))
            check(len({r['pcm_sha'] for r in rows})==len({r['rank_sha'] for r in rows})==4,'dependent aliases')
            out['sources'].append(s);out['observations'].extend(rows)
            oldsrc.add(H(raw));oldpcm.update(r['pcm_sha'] for r in rows);oldrank.update(r['rank_sha'] for r in rows)
        except Exception as e:
            out['errors'].append(dict(pageid=i,reason=str(e),http=getattr(e,'code',None)))
            if getattr(e,'code',None)==429:
                save();break
        save()
    print('actual',len(out['sources']),len(out['observations']),sum(len(x['codes']) for x in out['observations']),'errors',out['errors'])
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:main()
    else:p.print_help()
