import pathlib,sys,hashlib,json,gzip,subprocess,urllib.request,sqlite3,os,collections
P=pathlib.Path(__file__).resolve().parent;T=P.parent/'korean-lingua-coda-v1-transient';R=P.parent
sys.path.insert(0,str(R/'tech-vocab-growth-transient/pylib'))
from vosk import Model,KaldiRecognizer,SetLogLevel
import rank15_core as rank
H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c'
manifest=json.loads((P/'source-manifest.json').read_text());assert manifest['design_sha']==des and manifest['eligible']==11
def decode(b):
 return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=30).stdout
def stretch(b,rate):
 if rate==1:return b
 af='atempo=1.5,atempo=2' if rate==3 else f'atempo={rate}'
 return subprocess.run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',af,'-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=30).stdout
def one(model,s,msha):
 req=urllib.request.Request(s['audio_url'],headers={'User-Agent':'WkHush-public-speech-acquisition/1.0 (nonactive limited CC0 pronunciation research)'})
 with urllib.request.urlopen(req,timeout=45) as z:src=z.read()
 assert len(src)==s['bytes'] and hashlib.sha1(src).hexdigest()==s['source_sha1'] and src[:4]==b'RIFF'
 pcm=decode(src);assert len(pcm)>0
 rec=KaldiRecognizer(model,16000);rec.SetWords(True);words=[]
 for off in range(0,len(pcm),8000):
  if rec.AcceptWaveform(pcm[off:off+8000]):words+=json.loads(rec.Result()).get('result',[])
 words+=json.loads(rec.FinalResult()).get('result',[]);matches=[w for w in words if w['word']==s['label']]
 # Whole isolated recording metadata is advisory. Audio-only model agreement is supplementary, not a condition.
 observer=dict(exact_label_match=len(matches)==1,confidence=matches[0]['conf'] if len(matches)==1 else None,asr_word_count=len(words))
 obs=[]
 for r in d['rate']:
  q=stretch(pcm,r);codes=rank.sketch(q) if len(q)>=1024 else []
  obs.append(dict(rate=r,samples=len(q)//2,pcm_sha=H(q),rank_sha=H(rank.pack_codes(codes)),codes=codes,valid=rank.valid_sequence(codes),confirmed_hits=0,autoaccept=False))
 return dict(design_sha=des,model_sha=msha,source=s|dict(source_sha=H(src),pcm_sha=H(pcm),samples=len(pcm)//2,mode='HUMAN_NORMAL_ISOLATED',noise='UNMEASURED'),interpreter=observer,observations=obs)
def main():
 cache=R/'korean-tech-train-transient';msha=H((cache/'ko-model.zip').read_bytes());assert msha=='eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989'
 SetLogLevel(-1);m=Model(str(cache/'vosk-model-small-ko-0.22'));D=P/'checkpoints';D.mkdir(exist_ok=True)
 for s in manifest['sources']:
  p=D/(s['source_media_id']+'.json')
  if p.exists():
   x=json.loads(p.read_text());assert x['design_sha']==des and x['source']['source_sha1']==s['source_sha1'];print('checkpoint',s['source_media_id'],flush=True);continue
  x=one(m,s,msha);q=p.with_suffix('.tmp')
  with q.open('w') as f:json.dump(x,f,ensure_ascii=False,indent=2);f.flush();os.fsync(f.fileno())
  q.replace(p);print('actual',s['source_media_id'],sum(o['valid'] for o in x['observations']),x['interpreter']['exact_label_match'],flush=True)
if __name__=='__main__':main()
