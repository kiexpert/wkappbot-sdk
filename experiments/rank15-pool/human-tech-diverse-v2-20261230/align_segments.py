"""Local unconditioned interpreter timestamps, never truth labels or own recognition."""
import pathlib,sys,hashlib,json,re,html,subprocess,time
import numpy as np
P=pathlib.Path(__file__).resolve().parent;TMP=P.parent/'tech-align-diverse-transient'
sys.path.insert(0,str(TMP/'pylib'));sys.path.insert(0,str(P.parent/'tech-pool-audit-repo'))
from vosk import Model,KaldiRecognizer,SetLogLevel
import rank15_core as rank
H=lambda b:hashlib.sha256(b).hexdigest()
assert H((P/'design.json').read_bytes())=='c733ea0f9f306c99b5d41b1e655c4486d201f664382c39e00a0f79a92811a867'
design=json.loads((P/'design.json').read_text());TERMS=set(design['terms'])
assert H((P/'amendment.json').read_bytes())=='8dc0a6983f3fbe3c295ff3ffc5061c029b17f90f0b6a2348390b6d4280ec82cd'
am=json.loads((P/'amendment.json').read_text())
SOURCES={'zen':('TRAIN','Benjamin Kollenda',design['source_links']['zen'][0],None),'wifi':('TEST','Henri Jäger',design['source_links']['wifi'][0],None)}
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
def one(model,s,source,offset):
 split,authors,url,expect=source
 audio=TMP/(s+'.mp3');caption=TMP/(s+'.vtt');sha=H(audio.read_bytes());assert expect is None or sha==expect
 pcm=subprocess.check_output(['ffmpeg','-v','error','-ss',str(offset),'-i',str(audio),'-t','120','-ac','1','-ar','16000','-f','s16le','pipe:1'])
 assert len(pcm)==120*32000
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
  A,B=offset+a,offset+b;mid=(A+B)/2
  hit=[(x,y,ws) for x,y,ws in cs if x<=mid<=y and ws.count(word)==1 and min(y,B)-max(x,A)>=.7*(B-A)]
  # Any additional cue overlapping midpoint is ambiguous even if same word absent.
  total=sum(x<=mid<=y for x,y,ws in cs)
  fail='segment_edge' if a<.15 or b>119.85 else 'confidence' if conf<.8 else 'duration' if not .12<=b-a<=1.5 else 'caption' if len(hit)!=1 or total!=1 else None
  if fail:reason[fail]=reason.get(fail,0)+1;continue
  start=max(0,int(round((a-.01)*16000)));end=min(len(pcm)//2,int(round((b+.01)*16000)))
  clip=pcm[2*start:2*end]
  obs=[]
  for rate in (1.,1.5,2.):
   q=clip if rate==1 else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1'],input=clip)
   codes=rank.sketch(q) if len(q)>=1024 else []
   obs.append(dict(rate=rate,samples=len(q)//2,pcm_sha=H(q),rank_sha=H(rank.pack_codes(codes)),codes=codes,valid=rank.valid_sequence(codes)))
  rows.append(dict(source=s,split=split,term=word,source_sha=sha,start_ms=offset*1000+start/16,end_ms=offset*1000+end/16,asr_start_ms=A*1000,asr_end_ms=B*1000,confidence=conf,caption_start_ms=hit[0][0]*1000,caption_end_ms=hit[0][1]*1000,label_role='INTERPRETER_AND_CAPTION_AGREEMENT_HINT',observations=obs))
 man=dict(segment_offset=offset,source=s,split=split,author=authors,source_url=url,license='CC BY 4.0',audio_sha=sha,caption_sha=H(caption.read_bytes()),excerpt_pcm_sha=H(pcm),excerpt_samples=len(pcm)//2,asr_runtime_s=runtime,asr_words=len(words),hint_count=len(rows),reject_reasons=reason)
 return rows,man

def main():
 import os
 modelhash=H((TMP/'model.zip').read_bytes());assert modelhash=='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498'
 s=sys.argv[1];off=int(sys.argv[2]); assert s in SOURCES and off in am['segments']
 out=P/'segments'/f'{s}-{off}.json';out.parent.mkdir(exist_ok=True)
 if out.exists():
  d=json.loads(out.read_text());assert d['model_sha']==modelhash and d['amendment_sha']==H((P/'amendment.json').read_bytes()) and d['source']['segment_offset']==off and d['source']['source']==s
  print('verified checkpoint',s,off,len(d['hints']),flush=True);return
 SetLogLevel(-1);m=Model(str(TMP/'vosk-model-small-en-us-0.15'))
 rs,mm=one(m,s,SOURCES[s],off)
 expected={'zen':('3bc8d3f6f79161950af02a413819ed95c8a4c965f81a5c448bb2d707f5d7fe03','5f593fe2aca074291d6991de09d05661bf0a990127fd17a466a11fae75c43624'),'wifi':('33e7b3472fd0e8146f0c7f1489c2dac46242296992ce438951433bfb6525c27d','dc3e2930aa66261861b2652a39a05d58bdc711fccd1bee3465334e48f7b7c318')}
 assert (mm['audio_sha'],mm['caption_sha'])==expected[s]
 q=out.with_suffix('.tmp')
 with q.open('w') as fh:
  json.dump(dict(model_sha=modelhash,amendment_sha=H((P/'amendment.json').read_bytes()),source=mm,hints=rs),fh,indent=2);fh.flush();os.fsync(fh.fileno())
 os.replace(q,out)
 print(s,off,len(rs),mm['asr_runtime_s'],flush=True)
if __name__=='__main__':main()
