"""Bounded research-only causal speech benchmark. No implicit downloads or live capture."""
import argparse, hashlib, json, pathlib, struct, subprocess, time, sys
import unicodedata, wave, io
P=pathlib.Path
FS=16000
MAX=18*FS
REV='ba6078bca4daf3f0dd37f79d0ab505af71df14a6'
PINS={
 'encoder-epoch-99-avg-1.int8.onnx':(126968852,'8d0b1aa24fbedd4e3948564ab7facd151b8ce9b0c48fc987c541de2de3af5697'),
 'decoder-epoch-99-avg-1.onnx':(11309084,'b29cfb4575141e50a30a22b2c4579934f3d4f45b83c9c8c08c3aef5a3fa7abfc'),
 'joiner-epoch-99-avg-1.int8.onnx':(2581421,'128b80a66a1f718488af8560f9d15895109b99ff3e573f0a0130e03774ef1ced'),
 'tokens.txt':(60246,'016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668')}
SMALL=(190085487,'ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb')
SENTENCES=(
 '기상 관측소는 내일 아침부터 기온이 낮아질 것으로 전망했습니다',
 '지역 도서관은 다음 달부터 어린이 독서 교실을 확대합니다',
 '새로운 전기 버스는 시내 주요 노선을 순환할 예정입니다',
 '연구팀은 태양광 발전 장치의 효율을 비교하고 있습니다',
 '주말 행사에서는 지역 농산물을 판매하는 장터가 열립니다',
 '철도 운영 기관은 정기 점검을 마친 차량을 다시 운행합니다',
 '시민 공원에 설치된 조명이 저녁 시간부터 순서대로 켜집니다',
 '중앙 관제실은 여러 지역의 교통 흐름을 동시에 확인합니다',
 '박물관은 다음 주부터 무료 해설 프로그램을 시작합니다',
 '과학 교육 센터는 학생들을 위한 실험 수업을 준비했습니다',
 '해안 지역의 강풍에 대비해 시설 점검이 진행되고 있습니다',
 '지역 건강 센터는 주민 대상 예방 교육 시간을 늘립니다')
def specs():
 return [dict(id=f'news-{i:02}',reference=s,mode='machine_whisper' if i%2 else 'normal',
              speed=154+(i%4)*13,pitch=44+(i%5)*7,
              voice='ko+whisper' if i%2 else ('ko+m3' if i%4==0 else 'ko+f3'))
         for i,s in enumerate(SENTENCES)]+[dict(id=f'silence-{i}',reference='',mode='silence',speed=0,pitch=0,voice='') for i in range(2)]
def sha(b):return hashlib.sha256(b).hexdigest()
def hashfile(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def check(p,pin):
 if not p.is_file() or p.is_symlink() or p.stat().st_size!=pin[0] or hashfile(p)!=pin[1]:raise ValueError('file pin mismatch: '+p.name)
def words(s):
 return ''.join(c if unicodedata.category(c)[0] in 'LN' else ' ' for c in unicodedata.normalize('NFC',s).casefold()).split()
def edit(a,b):
 prev=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  z=[i]
  for j,y in enumerate(b,1):z.append(min(z[-1]+1,prev[j]+1,prev[j-1]+(x!=y)))
  prev=z
 return prev[-1]
def prefix(a,b):
 n=0
 for x,y in zip(a,b):
  if x!=y:break
  n+=1
 return n
def summarize(ref,events,final,seconds,total_ms,flush_ms,last_virtual):
 rw=words(ref);fw=words(final);rc=''.join(rw);fc=''.join(fw)
 non=next((e for e in events if e['audio_s']<seconds and words(e['text'])),None)
 # Require at least one complete first reference word (a subsequent word has begun).
 correct=next((e for e in events if e['audio_s']<seconds and len(words(e['text']))>=2 and prefix(rw,words(e['text']))>=1),None)
 return dict(ref_chars=len(rc),char_edits=edit(rc,fc),ref_words=len(rw),word_edits=edit(rw,fw),
  first_nonempty=non and {k:non[k] for k in ('audio_s','virtual_emit_s')},
  first_correct_completed_prefix=correct and {k:correct[k] for k in ('audio_s','virtual_emit_s')},
  before_endpoint_correct=bool(correct),virtual_before_endpoint_correct=bool(correct and correct['virtual_emit_s']<seconds),
  false_silence=not rw and bool(fw or any(words(e['text']) for e in events)),blank_final=not fc,
  text_changes=len(events),cpu_wall_ms=total_ms,rtf=total_ms/1000/seconds,
  final_flush_ms=flush_ms,virtual_final_after_end_ms=max(0,last_virtual-seconds)*1000,
  final=final,events=events)
def wavebytes(pcm):
 with io.BytesIO() as b:
  with wave.open(b,'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(FS);w.writeframes(pcm)
  return b.getvalue()
def readwav(data):
 with wave.open(io.BytesIO(data),'rb') as w:
  assert (w.getnchannels(),w.getsampwidth(),w.getframerate(),w.getcomptype())==(1,2,FS,'NONE')
  n=w.getnframes();assert FS<=n<=MAX
  b=w.readframes(n);assert len(b)==n*2;return b
def generate(out):
 out.mkdir(parents=True,exist_ok=False);rows=[]
 for s in specs():
  if s['mode']=='silence':pcm=b'\0'*(FS*2*(3+int(s['id'][-1])))
  else:
   w=subprocess.run(['espeak-ng','-v',s['voice'],'-s',str(s['speed']),'-p',str(s['pitch']),'--stdout',s['reference']],check=True,capture_output=True,timeout=20)
   q=subprocess.run(['ffmpeg','-nostdin','-v','error','-f','wav','-i','pipe:0','-ar',str(FS),'-ac','1','-f','s16le','pipe:1'],input=w.stdout,check=True,capture_output=True,timeout=20)
   assert q.stdout and len(q.stdout)%2==0;pcm=b'\0'*3200+q.stdout+b'\0'*3200
  wav=wavebytes(pcm);assert readwav(wav)==pcm;name=s['id']+'.wav';(out/name).write_bytes(wav)
  rows.append({**s,'file':name,'samples':len(pcm)//2,'pcm_sha256':sha(pcm),'wav_sha256':sha(wav)})
 assert len({r['pcm_sha256'] for r in rows})==len(rows)
 m=out/'manifest.json';m.write_text(json.dumps(rows,ensure_ascii=False,indent=2),encoding='utf-8')
def inputs(out):
 m=out/'manifest.json';rows=json.loads(m.read_text(encoding='utf-8'));expected=specs()
 assert len(rows)==len(expected) and {z.name for z in out.iterdir()}=={'manifest.json',*(x['id']+'.wav' for x in expected)}
 data=[]
 for s,r in zip(expected,rows):
  assert all(r[k]==v for k,v in s.items()) and r['file']==s['id']+'.wav'
  p=out/r['file'];assert not p.is_symlink()
  wav=p.read_bytes();pcm=readwav(wav);assert sha(wav)==r['wav_sha256'] and sha(pcm)==r['pcm_sha256'] and len(pcm)==2*r['samples']
  if s['mode']=='silence':assert not any(pcm)
  data.append((r,pcm))
 assert len({r['pcm_sha256'] for r,_ in data})==len(data)
 return hashfile(m),data
def zip_decode(model,data):
 import resource
 import numpy as np
 import sherpa_onnx as sh
 for f,pin in PINS.items():check(model/f,pin)
 t=time.perf_counter()
 rec=sh.OnlineRecognizer.from_transducer(tokens=str(model/'tokens.txt'),encoder=str(model/next(iter(PINS))),
  decoder=str(model/'decoder-epoch-99-avg-1.onnx'),joiner=str(model/'joiner-epoch-99-avg-1.int8.onnx'),
  num_threads=4,sample_rate=FS,feature_dim=80,decoding_method='greedy_search',enable_endpoint_detection=False,provider='cpu')
 load=(time.perf_counter()-t)*1000;results=[]
 def result(s):
  r=rec.get_result(s);return r if isinstance(r,str) else r.text
 for r,pcm in data:
  x=np.frombuffer(pcm,dtype='<i2').astype(np.float32)/32768.;s=rec.create_stream()
  events=[];old='';seconds=len(x)/FS;total=virtual=0.;n=1600
  for b in range(0,len(x),n):
   c=x[b:b+n];t=time.perf_counter();s.accept_waveform(FS,c)
   while rec.is_ready(s):rec.decode_stream(s)
   z=result(s);ms=(time.perf_counter()-t)*1000;total+=ms;arrival=(b+len(c))/FS;virtual=max(virtual,arrival)+ms/1000
   if z!=old:events.append(dict(audio_s=arrival,virtual_emit_s=virtual,text=z));old=z
  t=time.perf_counter();s.accept_waveform(FS,np.zeros(int(.6*FS),dtype='float32'));s.input_finished()
  while rec.is_ready(s):rec.decode_stream(s)
  z=result(s);flush=(time.perf_counter()-t)*1000;virtual=max(virtual,seconds+.6)+flush/1000
  results.append({**r,**summarize(r['reference'],events,z,seconds,total+flush,flush,virtual)})
 return load,resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,results
def readexact(f,n):
 b=f.read(n)
 if len(b)!=n:raise ValueError('short native frame')
 return b
def whisper_decode(model,binary,data):
 import resource
 check(model,SMALL);results=[]
 with subprocess.Popen([str(binary),str(model),'ko'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL) as p:
  assert readexact(p.stdout,4)==b'WKLP';load=struct.unpack('>Q',readexact(p.stdout,8))[0]/1000
  def infer(pcm):
   t=time.perf_counter();p.stdin.write(struct.pack('>I',len(pcm)//2)+pcm);p.stdin.flush()
   rc,n,dec,whole=struct.unpack('>iIQQ',readexact(p.stdout,24));assert n<=8192 and whole>=dec and not (rc and n)
   raw=readexact(p.stdout,n)
   try:txt=raw.decode('utf-8','strict');invalid=False
   except UnicodeDecodeError:txt='';invalid=True
   wall=(time.perf_counter()-t)*1000
   return txt,wall,dict(rc=rc,invalid_utf8=invalid,decoder_ms=dec/1000)
  for r,pcm in data:
   n=len(pcm)//2;seconds=n/FS;events=[];old='';virtual=total=0.;failures=[]
   # Explicit diagnostic repeated full-prefix baseline, NOT app streaming implementation.
   for b in range(FS,n,FS):
    z,ms,diag=infer(pcm[:b*2]);total+=ms;arrival=b/FS;virtual=max(virtual,arrival)+ms/1000
    if diag['rc'] or diag['invalid_utf8']:failures.append(diag)
    if z!=old:events.append(dict(audio_s=arrival,virtual_emit_s=virtual,text=z));old=z
   z,flush,diag=infer(pcm);virtual=max(virtual,seconds)+flush/1000
   if diag['rc'] or diag['invalid_utf8']:failures.append(diag)
   results.append({**r,**summarize(r['reference'],events,z,seconds,total+flush,flush,virtual),'decode_failures':failures,'final_only_rtf':flush/1000/seconds})
  p.stdin.close();assert p.wait(timeout=30)==0 and not p.stdout.read(1)
 return load,resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,results
def aggregate(a,b):
 assert a['arm']=='zip' and b['arm']=='whisper' and a['manifest_sha256']==b['manifest_sha256']
 assert len(a['rows'])==len(b['rows'])==len(specs())
 for x,y,s in zip(a['rows'],b['rows'],specs()):
  assert all(x[k]==y[k]==v for k,v in s.items()) and x['pcm_sha256']==y['pcm_sha256']
 def stats(d,mode):
  rows=[x for x in d['rows'] if x['mode']==mode];n=sum(x['ref_chars'] for x in rows)
  ts=[x['first_correct_completed_prefix']['virtual_emit_s'] for x in rows if x['first_correct_completed_prefix']]
  failures=[f for x in rows for f in x.get('decode_failures',[])]
  return dict(native_error_frames=sum(f['rc']!=0 for f in failures),invalid_utf8_frames=sum(f['invalid_utf8'] for f in failures),utterances_with_decode_failure=sum(bool(x.get('decode_failures')) for x in rows),n=len(rows),char_edits=sum(x['char_edits'] for x in rows),ref_chars=n,
   cer=(sum(x['char_edits'] for x in rows)/n if n else None),word_edits=sum(x['word_edits'] for x in rows),ref_words=sum(x['ref_words'] for x in rows),
   first_nonempty=sum(x['first_nonempty'] is not None for x in rows),
   first_correct_before_endpoint=sum(x['before_endpoint_correct'] for x in rows),
   virtual_correct_before_endpoint=sum(x['virtual_before_endpoint_correct'] for x in rows),
   correct_virtual_under_2s=sum(t<=2 for t in ts),first_correct_virtual_s=ts,
   false_silence=sum(x['false_silence'] for x in rows),blank_final=sum(x['blank_final'] for x in rows),
   rtf=[x['rtf'] for x in rows],final_after_end_ms=[x['virtual_final_after_end_ms'] for x in rows])
 return {d['arm']:dict(load_ms=d['load_ms'],rss_kib=d['rss_kib'],**{m:stats(d,m) for m in ('normal','machine_whisper','silence')}) for d in (a,b)}
def main():
 p=argparse.ArgumentParser();sub=p.add_subparsers(dest='cmd',required=True)
 gen=sub.add_parser('generate');gen.add_argument('--output',type=P,required=True)
 run=sub.add_parser('run');run.add_argument('--arm',choices=('zip','whisper'),required=True);run.add_argument('--input',type=P,required=True);run.add_argument('--model',type=P,required=True);run.add_argument('--binary',type=P);run.add_argument('--output',type=P,required=True)
 ag=sub.add_parser('summary');ag.add_argument('--zip',type=P,required=True);ag.add_argument('--whisper',type=P,required=True);ag.add_argument('--output',type=P,required=True)
 a=p.parse_args()
 if a.cmd=='generate':generate(a.output);return
 if a.cmd=='summary':d=aggregate(json.loads(a.zip.read_text()),json.loads(a.whisper.read_text()))
 else:
  h,data=inputs(a.input)
  load,rss,rows=zip_decode(a.model,data) if a.arm=='zip' else whisper_decode(a.model,a.binary,data)
  d=dict(arm=a.arm,manifest_sha256=h,load_ms=load,rss_kib=rss,rows=rows,model_revision=REV if a.arm=='zip' else SMALL[1])
 a.output.write_text(json.dumps(d,ensure_ascii=False,indent=2),encoding='utf-8')
if __name__=='__main__':
 if len(sys.argv)==1:
  import unittest
  sys.modules.setdefault('evaluate',sys.modules[__name__]);r=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromName('test_evaluate'));sys.exit(0 if r.testsRun and r.wasSuccessful() else 1)
 main()
