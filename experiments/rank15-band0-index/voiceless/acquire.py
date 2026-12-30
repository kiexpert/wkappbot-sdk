"""CC0 self-recorded voiceless IPA examples; bounded review-only B2 test."""
from pathlib import Path
import argparse,collections,hashlib,json,math,re,subprocess,urllib.parse,urllib.request
D=Path(__file__).resolve().parent
import sys
B2_PATH=D.parent/"band0_index.py"
RANK_PATH=D.parent.parent/"rank15-expansion"/"rank15_core.py"
sys.path[:0]=[str(B2_PATH.parent),str(RANK_PATH.parent)]
H=lambda b:hashlib.sha256(b).hexdigest()
PINS=[
('Voiceless velar-uvular plosive.ogg','FonzuWiki','k̠'),
('IPA sound - ȶ.ogg','FonzuWiki','ȶ'),
('IPA h̃.ogg','FonzuWiki','h̃'),
('Voiceless alveolar lateral lisp fricative.ogg','FonzuWiki','ʪ'),
('Voiceless palatal tap.ogg','BodhiHarp','c̆'),
('Voiceless alveolar lateral approximant.ogg','BodhiHarp','l̥'),
('Voiceless velarized alveolar lateral approximant.ogg','BodhiHarp','ɫ̥')]
R={1:None,1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
def check(ok,msg):
    if not ok:raise ValueError(msg)
def get(url,limit):
    with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':'WKAppBot acoustic research/1.0 (CC0 public media)'}),timeout=25) as f:
        check(f.status==200,'HTTP non-200');b=f.read(limit+1)
    check(len(b)<=limit,'size bound')
    return b
def ff(raw,recipe=None):
    cmd=['ffmpeg','-nostdin','-v','error']
    if recipe:cmd+=['-f','s16le','-ar','16000','-ac','1']
    cmd+=['-i','pipe:0']
    if recipe:cmd+=['-af',recipe]
    return subprocess.run(cmd+['-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=15).stdout
def metadata():
    names=['File:'+p[0] for p in PINS]
    q=urllib.parse.urlencode(dict(action='query',format='json',formatversion=2,prop='imageinfo|info',titles='|'.join(names),iiprop='url|sha1|size|extmetadata'))
    raw=get('https://commons.wikimedia.org/w/api.php?'+q,2*1024*1024)
    data=json.loads(raw);pages=data['query']['pages'];out=[]
    for i,(name,author,label) in enumerate(PINS):
        p=next(x for x in pages if x['title']=='File:'+name)
        z=p['imageinfo'][0];e=z['extmetadata']
        def val(k):return e[k]['value']
        check(author in val('Artist') and 'pronouncing' in val('ImageDescription').lower() and 'voiceless' in val('ImageDescription').lower(),'source statement mismatch')
        check(val('LicenseShortName')=='CC0' and '/publicdomain/zero/1.0/' in val('LicenseUrl'),'license')
        check(z['url'].startswith('https://upload.wikimedia.org/wikipedia/commons/') and z['size']<=200000,'media bounds')
        out.append(dict(id=i,title=name,author=author,source_label_hint=label,license='CC0-1.0',license_url='https://creativecommons.org/publicdomain/zero/1.0/',page='https://commons.wikimedia.org/w/index.php?title='+urllib.parse.quote('File:'+name.replace(' ','_'))+'&oldid='+str(p['lastrevid']),url=z['url'],sha1=z['sha1'],bytes=z['size'],source_group='public recorder:'+author,source_kind='SELF_DESCRIBED_VOICELESS_IPA_PRONUNCIATION',metadata_sha=H(raw)))
    return out
def main():
    import rank15_core as c
    import band0_index as b
    check(H((RANK_PATH).read_bytes())=='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a' and H((B2_PATH).read_bytes())=='8505527142f2e8d2e3546cc4ceff050e80c4b2e9b8e871f5b4c722c78b9556e2','source pin')
    check(b.DROP7_LUT_FNV1A64_ACTUAL==b.DROP7_LUT_FNV1A64,'lut')
    sources=[];rows=[];errors=[]
    for p in metadata():
        try:
            z=get(p['url'],200000)
            check(len(z)==p['bytes'] and hashlib.sha1(z).hexdigest()==p['sha1'],'source bytes')
            pcm=ff(z);p.update(source_sha=H(z),source_pcm_sha=H(pcm),samples=len(pcm)//2)
            sources.append(p)
            for rate,recipe in R.items():
                x=ff(pcm,recipe) if recipe else pcm
                codes=c.sketch(x)
                check(b.valid_sequence(codes),'invalid rank')
                raw=c.pack_codes(codes);drop=b.encode_frames_no_band0(raw)
                check(b.blob_lower15(raw)==raw and all(w<32768 for w in b.unpack_codes(drop)),'unknown highbit')
                rows.append(dict(source_id=p['id'],source_label_hint=p['source_label_hint'],rate=rate,actual_rate=len(pcm)/len(x),recipe=recipe,source_sha=p['source_sha'],source_pcm_sha=p['source_pcm_sha'],pcm_sha=H(x),samples=len(x)//2,codes=codes,rank_sha=H(raw),b2_sha=H(drop),b2_codes=b.unpack_codes(drop),bit15='UNKNOWN',known_label=False,hits=0,autoaccept=False,training=False,standard=False,role='PHONETIC_DEMONSTRATION_ARCHIVE_ONLY',scope='WHOLE_CLIP_UNALIGNED'))
        except Exception as e:
            errors.append(dict(source_id=p['id'],reason=str(e)))
            if getattr(e,'code',None)==429:break
    report=dict(design='fresh voiceless target phoneme, source caption only; clip may contain surrounding voiced context; not Korean or wholly whispered',sources=sources,rows=rows,errors=errors,raw_retained=False,confirmed_hits=0)
    (D/'observations.json').write_text(json.dumps(report,sort_keys=True,ensure_ascii=False,indent=2)+'\n')
    print('actual',len(sources),len(rows),sum(len(r['codes']) for r in rows),'errors',errors)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:main()
    else:p.print_help()
