"""Local unconditioned interpreter timestamps, never truth labels or own recognition."""
import pathlib,sys,hashlib,json,re,html,subprocess,time
P=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(P.parent))
from tech_align_paths import options,require,verify_file,write_new,verify_rank_core,RANK_CORE_SHA
H=lambda b:hashlib.sha256(b).hexdigest()
DESIGN_SHA="e4eec82d7407e2804a46a007c35a67fbee5f5333c995b19beb05c320363fdfce"
MODEL_SHA="30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
SOURCE_PINS={'fex': ('76fb071e883cd7f0d7f151d708b5ed0810d1a847a4a3f0a98f0fe78179716a63', '26ddde6d5dbbeb1c3b39406b50cb6c19fdb8badf355da14fa5b69408b5ea5e97'), 'xous': ('26c7e2710212fa877855a90296131676a3995d1b3ab4a92ec1c471c5d7c6117a', 'e4d92a2a778edf4ff5b88739d74fe832586de5778fb6054b134ca7b6bc47b1c3'), 'asahi': ('2c8dfedf6736a860b44eb5d27fbb16edf2ef1efd206f840579301c170da197a5', '6e170038ef6c679f3ec1efd4fcef540bc8527d25a790990c1191595bd11b1c4d')}
SOURCES={'fex':('TRAIN','Tony Wasserka','https://media.ccc.de/v/39c3-breaking-architecture-barriers-running-x86-games-and-apps-on-arm','76fb071e883cd7f0d7f151d708b5ed0810d1a847a4a3f0a98f0fe78179716a63'),
'xous':('TRAIN','bunnie; Sean Cross','https://media.ccc.de/v/39c3-xous-a-pure-rust-rethink-of-the-embedded-operating-system','26c7e2710212fa877855a90296131676a3995d1b3ab4a92ec1c471c5d7c6117a'),
'asahi':('TEST','sven','https://media.ccc.de/v/39c3-asahi-linux-porting-linux-to-apple-silicon',None)}
def ts(s):
 h,m,v=map(float,s.split(':'));return 3600*h+60*m+v
def cues(p):
 for block in re.split(r'\n\s*\n',p.read_text(encoding="utf-8")):
  lines=block.splitlines()
  for i,l in enumerate(lines):
   m=re.match(r'(\d\d:\d\d:\d\d\.\d+)\s+-->\s+(\d\d:\d\d:\d\d\.\d+)',l)
   if m:
    a,b=map(ts,m.groups());t=html.unescape(re.sub('<[^>]+>',' ',' '.join(lines[i+1:])))
    yield a,b,re.findall(r"[a-z0-9]+(?:'[a-z]+)?",t.lower())
def one(model,s,source):
 split,authors,url,expect=source
 audio=TMP/(s+'.mp3');caption=TMP/(s+'.vtt');sha=SOURCE_PINS[s][0]
 verify_file(audio,sha);verify_file(caption,SOURCE_PINS[s][1])
 pcm=subprocess.check_output(['ffmpeg','-v','error','-ss','180','-i',str(audio),'-t','600','-ac','1','-ar','16000','-f','s16le','pipe:1'])
 require(590*32000<=len(pcm)<=600*32000,"excerpt duration mismatch")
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
 a=options(needs_prior=False,default_rank_core_dir=P)
 if a is None:return
 global TMP,TERMS,rank,KaldiRecognizer
 TMP=a.input_dir.resolve()
 design=json.loads(verify_file(P/'design.json',DESIGN_SHA).read_text(encoding="utf-8"))
 TERMS=set(design['terms'])
 verify_rank_core(a.rank_core_dir)
 verify_file(TMP/'model.zip',MODEL_SHA)
 for name,(audio_sha,caption_sha) in SOURCE_PINS.items():
  verify_file(TMP/(name+'.mp3'),audio_sha)
  verify_file(TMP/(name+'.vtt'),caption_sha)
 require((TMP/'vosk-model-small-en-us-0.15').is_dir(),"prepared model directory missing")
 if a.dependency_dir is not None:sys.path.insert(0,str(a.dependency_dir.resolve()))
 sys.path.insert(0,str(a.rank_core_dir.resolve()))
 from vosk import Model,KaldiRecognizer,SetLogLevel
 import rank15_core as rank
 require(pathlib.Path(rank.__file__).resolve()==(a.rank_core_dir/'rank15_core.py').resolve(),"rank core import path mismatch")
 SetLogLevel(-1);m=Model(str(TMP/'vosk-model-small-en-us-0.15'))
 o=[];man=[];errors=[]
 for name,source in SOURCES.items():
  try:
   rs,mm=one(m,name,source);o+=rs;man.append(mm);print(name,len(rs),mm['asr_runtime_s'],flush=True)
  except Exception as e:errors.append([name,type(e).__name__])
 verify_rank_core(a.rank_core_dir)
 write_new(a.output,dict(model_sha=MODEL_SHA,model='vosk-model-small-en-us-0.15',api='0.3.45',design_sha=DESIGN_SHA,rank_source_sha=RANK_CORE_SHA,sources=man,errors=errors,hints=o))
 if errors:raise SystemExit(1)
if __name__=='__main__':main()
