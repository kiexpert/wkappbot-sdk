from pathlib import Path
import hashlib,json,collections,urllib.request,urllib.parse,concurrent.futures,subprocess
import numpy as np
import rank15_core as r
D=Path(__file__).resolve().parent;R=D.parent; H=lambda b:hashlib.sha256(b).hexdigest()
PINS={'korean-tech-train':'35b906835c5ab903d9aa92bd4598b102ef29292004361fab4866d546ed34ef44','korean-tech-train-v2':'5c9e1a7f5fc3f1ec0ff2ecb6cd0c08adf33c37fa305872b51378ff249a9aa249'}
REV='1fe937899f828af822293d05e086200946088bdf'
def data():
    ds=[]
    for p,sha in PINS.items():
        b=(R/p/'candidates.json').read_bytes();assert H(b)==sha;ds.append(json.loads(b))
    h=sum([x['hints'] for x in ds],[]);ss={x['row_idx']:x for d in ds for x in d['sources']}
    assert len(h)==79 and len(ss)==84 and len({x['source_group_sha'] for x in h})==33
    assert all(x['label_role']=='CORPUS_TRANSCRIPT_AND_UNCONDITIONED_INTERPRETER_AGREEMENT_HINT' and not x['autoaccept'] and x['confirmed_hits']==0 for x in h)
    return h,ss
def shape(pcm):
    x=np.frombuffer(pcm,dtype='<i2').astype(float)/32768
    frames=np.array([x[o:o+320]for o in range(0,len(x)-320+1,160)])
    if not len(frames):raise ValueError('short waveform')
    power=np.abs(np.fft.rfft(frames*np.hanning(320),n=512,axis=1))**2;f=np.fft.rfftfreq(512,1/16000);edges=np.geomspace(180,7900,17)
    bs=np.stack([power[:,(f>=a)&(f<b)].sum(axis=1)for a,b in zip(edges[:-1],edges[1:])],axis=1)
    db=10*np.log10(np.maximum(bs,1e-12));centered=np.clip(db-db.mean(axis=1,keepdims=True),-24,24)
    at=np.linspace(0,len(centered)-1,24)
    return np.rint(np.stack([np.interp(at,np.arange(len(centered)),centered[:,j])for j in range(16)],axis=1)*2).astype(np.int8)
def ff(*args,input=None):return subprocess.run(['ffmpeg','-nostdin','-v','error',*args],input=input,capture_output=True,check=True,timeout=40).stdout
def fetch(s,hs):
    i=s['row_idx']
    u='https://datasets-server.huggingface.co/rows?'+urllib.parse.urlencode(dict(dataset='kresnik/zeroth_korean',config='default',split='train',offset=i,length=1))
    with urllib.request.urlopen(u,timeout=45) as req:rows=json.load(req)['rows']
    assert len(rows)==1 and rows[0]['row_idx']==i
    row=rows[0]['row'];u=row['audio'][0]['src'];assert f'/--/{REV}/--/default/train/{i}/' in u
    assert H(row['id'].encode())==s['source_id_sha'] and H(row['text'].encode())==s['transcript_sha'] and H(('zeroth-source-group:'+str(row['speaker_id'])).encode())==s['source_group_sha']
    with urllib.request.urlopen(u,timeout=60) as req:src=req.read()
    assert src[:4]==b'fLaC' and H(src)==s['source_sha']
    pcm=ff('-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1',input=src)
    assert H(pcm)==s['pcm_sha'] and len(pcm)==2*s['samples']
    out={}
    for h in hs:
        assert h['source_sha']==s['source_sha'] and h['source_group_sha']==s['source_group_sha']
        clip=pcm[h['start_sample']*2:h['end_sample']*2]
        for o in h['observations']:
            rate=o['rate'];q=clip if rate==1 else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1',input=clip)
            assert len(q)//2==o['samples'] and H(q)==o['pcm_sha']
            codes=r.sketch(q)if len(q)>=1024 else []
            assert codes==o['codes'] and H(r.pack_codes(codes))==o['rank_sha'] and bool(r.valid_sequence(codes))==o['valid']
            assert o['candidate_eligible'] and o['valid']
            out[o['pcm_sha']]=shape(q)
    return i,out
def main():
    h,ss=data();groups=collections.defaultdict(list)
    for x in h:groups[x['source_row']].append(x)
    assert len(groups)==76
    features={};done=0;errors=[]
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as ex:
        fs=[ex.submit(fetch,ss[i],v)for i,v in groups.items()]
        for f in concurrent.futures.as_completed(fs):
            try:i,z=f.result()
            except Exception as e:
                errors.append(type(e).__name__);print('blocked',type(e).__name__,flush=True);continue
            assert not features.keys()&z.keys()
            features.update(z);done+=1;print('verified',done,len(features),flush=True)
    proof=dict(verified_clips=done,actual_features=len(features),expected_clips=76,expected_features=237,error_types=dict(collections.Counter(errors)),complete=done==76 and len(features)==237)
    if proof['complete']:
        np.savez_compressed(D/'private-shape.npz',**features);proof['cache_sha']=H((D/'private-shape.npz').read_bytes())
    (D/'feature-proof.json').write_text(json.dumps(proof,indent=2)+'\n');print(proof)
    assert proof['complete']
if __name__=='__main__':main()
