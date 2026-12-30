"""Local unconditioned interpreter timestamps, never truth labels or own recognition."""
import pathlib,sys,hashlib,json,re,html,subprocess,time
import numpy as np
P=pathlib.Path(__file__).resolve().parent;TMP=pathlib.Path('/tmp/techalign')
sys.path.insert(0,str(TMP/'pylib'));sys.path.insert(0,str(P.parent/'tech-pool-audit-repo'))
from vosk import Model,KaldiRecognizer,SetLogLevel
import rank15_core as rank
H=lambda b:hashlib.sha256(b).hexdigest()
assert H((P/'design.json').read_bytes())=='e4eec82d7407e2804a46a007c35a67fbee5f5333c995b19beb05c320363fdfce'
design=json.loads((P/'design.json').read_text());TERMS=set(design['terms'])
SOURCES={'fex':('TRAIN','Tony Wasserka','https://media.ccc.de/v/39c3-breaking-architecture-barriers-running-x86-games-and-apps-on-arm','76fb071e883cd7f0d7f151d708b5ed0810d1a847a4a3f0a98f0fe78179716a63'),
'xous':('TRAIN','bunnie; Sean Cross','https://media.ccc.de/v/39c3-xous-a-pure-rust-rethink-of-the-embedded-operating-system','26c7e2710212fa877855a90296131676a3995d1b3ab4a92ec1c471c5d7c6117a'),
'asahi':('TEST','sven','https://media.ccc.de/v/39c3-asahi-linux-porting-linux-to-apple-silicon',None)}
def ts(s):
 h,m,v=map(float,s.split(':'));return 3600*h+60*m+v
def cues(p):
 for block in re.split(r'\n\s*\n',p.read_text()):
  lines=block.splitlines()
  for i,l in enumerate(lines):
   m=re.match(r'(\d\d:\d\d:\d\d\.\d+)\s+-->\s+(\d\d:\d\d:\d\d\.\d+)',l)
   if m:
    a,b=map(ts,m.groups());t=html.unescape(re.sub('<[^>]+>',' ',' '.join(lines[i+1:])))
    yield a,b,re.findall(r"[a-z0-9]+(?:'[a-z]+)?",t.lower())
def one(model,s,source):
 split,authors,url,expect=source
 audio=TMP/(s+'.mp3');caption=TMP/(s+'.vtt');sha=H(audio.read_bytes());assert expect is None or sha==expect
 pcm=subprocess.check_output(['ffmpeg','-v','error','-ss','180','-i',str(audio),'-t','600','-ac','1','-ar','16000','-f','s16le','pipe:1'])
 assert 590*32000<=len(pcm)<=600*32000
 recog=KaldiRecognizer(model,16000);recog.SetWords(True)
 words=[];t=time.perf_counter()
 for off in range(0,len(pcm),8000):
  if recog.AcceptWaveform(pcm[off:off+8000]):words.extend(json.loads(recog.Result()).get('result',[]))
 words.extend(json.loads(recog.FinalResult()).get('result',[]));runtime=time.perf_counter()-t
 cs=list(cues(caption))
 rows=[];reason={}
 for w in words:
  word=w['word'];a,b=w['start'],w['end'];conf=w['conf']
  if word not in TERMS:continue
  A,B=180+a,180+b;mid=(A+B)/2
  hit=[(x,y,ws) for x,y,ws in cs if x<=mid<=y and ws.count(word)==1 and min(y,B)-max(x,A)>=.7*(B-A)]
  # Any additional cue overlapping midpoint is ambiguous even if same word absent.
  total=sum(x<=mid<=y for x,y,ws in cs)
  fail='confidence' if conf<.8 else 'duration' if not .12<=b-a<=1.5 else 'caption' if len(hit)!=1 or total!=1 else None
  if fail:reason[fail]=reason.get(fail,0)+1;continue
  start=max(0,int(round((a-.01)*16000)));end=min(len(pcm)//2,int(round((b+.01)*16000)))
  clip=pcm[2*start:2*end]
  obs=[]
  for rate in (1.,1.5,2.):
   q=clip if rate==1 else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1'],input=clip)
   codes=rank.sketch(q) if len(q)>=1024 else []
   obs.append(dict(rate=rate,samples=len(q)//2,pcm_sha=H(q),rank_sha=H(rank.pack_codes(codes)),codes=codes,valid=rank.valid_sequence(codes)))
  rows.append(dict(source=s,split=split,term=word,source_sha=sha,start_ms=180000+start/16,end_ms=180000+end/16,asr_start_ms=A*1000,asr_end_ms=B*1000,confidence=conf,caption_start_ms=hit[0][0]*1000,caption_end_ms=hit[0][1]*1000,label_role='INTERPRETER_AND_CAPTION_AGREEMENT_HINT',observations=obs))
 man=dict(source=s,split=split,author=authors,source_url=url,license='CC BY 4.0',audio_sha=sha,caption_sha=H(caption.read_bytes()),excerpt_pcm_sha=H(pcm),excerpt_samples=len(pcm)//2,asr_runtime_s=runtime,asr_words=len(words),hint_count=len(rows),reject_reasons=reason)
 return rows,man
def main():
 SetLogLevel(-1);m=Model(str(TMP/'vosk-model-small-en-us-0.15'))
 o=[];man=[];errors=[]
 for s,source in SOURCES.items():
  try:
   rs,mm=one(m,s,source);o+=rs;man.append(mm);print(s,len(rs),mm['asr_runtime_s'],flush=True)
  except Exception as e:errors.append([s,type(e).__name__,str(e)[:300]])
  (P/'aligned-hints.json').write_text(json.dumps(dict(model_sha=H((TMP/'model.zip').read_bytes()),model='vosk-model-small-en-us-0.15',api='0.3.45',design_sha=H((P/'design.json').read_bytes()),sources=man,errors=errors,hints=o),indent=2))
if __name__=='__main__':main()
