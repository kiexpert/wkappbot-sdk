import hashlib,json,subprocess,sys
from pathlib import Path
import numpy as np
from rank15_core import sketch,valid_sequence,pack_codes
D=Path(__file__).resolve().parent
sha=lambda b:hashlib.sha256(b).hexdigest()
URL='https://upload.wikimedia.org/wikipedia/commons/e/e8/Whispering-example.ogg'
PAGE='https://commons.wikimedia.org/w/index.php?title=File:Whispering-example.ogg&oldid=1180715117'
S1='cc3b98f93353cf6ed8bb453669987afe7dd748bd'
S256='bbdbe95dfe4742e27845c03fba3a8caf9f0f5ad65e34e512fd5609d155e6304e'
RATE={'1':'','1.5':'atempo=1.5','2':'atempo=2','3':'atempo=1.5,atempo=2'}
def write(name,v): (D/name).write_text(json.dumps(v,ensure_ascii=False,indent=2,sort_keys=True)+'\n')
def main():
    raw=Path(sys.argv[1]).read_bytes()
    assert len(raw)==30283 and hashlib.sha1(raw).hexdigest()==S1 and sha(raw)==S256
    core=(D/'rank15_core.py').read_bytes(); assert hashlib.sha1(b'blob '+str(len(core)).encode()+b'\0'+core).hexdigest()=='a4ea4ad21627554416d493d0aeb4e0330c14fe61'
    source={'source_url':URL,'source_page':PAGE,'source_revision':1180715117,'source_media_sha1':S1,'source_sha256':S256,'source_bytes':len(raw),'author':'Mx. Granger','source_group':'Commons:author:Mx. Granger','license':'CC0-1.0','license_url':'https://creativecommons.org/publicdomain/zero/1.0/','language':'eng','mode':'HUMAN_WHISPER_ISOLATED','label_hint':'whispering','hint_basis':'Source owner caption explicitly says the speaker whispers the word whispering; not independent phonetic adjudication.','noise':'UNMEASURED','confirmed_hits':0,'autoaccept':False}
    protocol={'source':source,'rates':RATE,'extractor_blob_sha':'a4ea4ad21627554416d493d0aeb4e0330c14fe61','extractor_sha256':sha(core),'mode_verification':'Explicit self-published whispered-phonation description; normalized autocorrelation supports only, not a mode classifier.','role':'PUBLIC_ADVISORY_ONLY','raw_retained':False,'extraction':'FFmpeg decode stereo to mono16k signed PCM; atempo after decode, preserving pitch approximately. Full isolated word including actual source padding; not syllable segmentation.'}
    write('design.json',protocol)
    base=subprocess.run(['ffmpeg','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,stdout=subprocess.PIPE,check=True).stdout
    source['source_pcm_sha']=sha(base);source['source_samples']=len(base)//2
    x=np.frombuffer(base,dtype='<i2').astype(float)/32768
    rms=[]; ac=[]
    for j in range(0,len(x)-640+1,320):
        y=x[j:j+640]; rms.append(np.sqrt(np.mean(y*y))); y=y-y.mean()
        vals=[np.dot(y[:-k],y[k:])/(np.linalg.norm(y[:-k])*np.linalg.norm(y[k:])+1e-12) for k in range(40,241)]
        ac.append(max(vals))
    active=np.array(rms)>=max(rms)*10**(-25/20); a=np.array(ac)[active]
    source['acoustic_diagnostic']={'rms_dbfs':float(20*np.log10(np.sqrt(np.mean(x*x)))),'active_windows':int(active.sum()),'window_samples':640,'hop':320,'max_corr_lag_samples':[40,240],'active_corr_median':float(np.median(a)),'active_corr_ge_0p7_fraction':float(np.mean(a>=.7)),'not_classifier':True}
    rows=[]
    for r,f in RATE.items():
        pcm=base if not f else subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f,'-f','s16le','pipe:1'],input=base,stdout=subprocess.PIPE,check=True).stdout
        cs=sketch(pcm); assert valid_sequence(cs)
        rows.append({'source':source,'sample_rate':16000,'rate':r,'atempo':f,'samples':len(pcm)//2,'actual_rate':len(base)/len(pcm),'pcm_sha':sha(pcm),'rank_blob_hex':pack_codes(cs).hex(),'rank_sha':sha(pack_codes(cs)),'rank_count':len(cs),'candidate_eligible':True,'confirmed_hits':0,'autoaccept':False,'standard':False,'role':'PUBLIC_ADVISORY_ONLY'})
    assert len({r['pcm_sha'] for r in rows})==len({r['rank_sha'] for r in rows})==4
    write('source.json',source);write('candidates.json',rows)
    write('summary.json',{'sources':1,'english_whispered_source':1,'korean_whispered_source':0,'rate_rows':len(rows),'rank_codes':sum(r['rank_count'] for r in rows),'confirmed_hits':0,'autoaccept':False,'source_sha256':S256,'source_pcm_sha':source['source_pcm_sha'],'source_samples':source['source_samples'],'rate_counts':{r['rate']:r['rank_count'] for r in rows},'actual_rates':{r['rate']:r['actual_rate'] for r in rows},'rank_core_sha256':sha(core),'acoustic_diagnostic':source['acoustic_diagnostic'],'no_raw_retained':True})
if __name__=='__main__':main()
