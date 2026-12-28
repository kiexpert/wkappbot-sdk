"""Official NVIDIA NeMo-Speech.cpp C ABI streaming Q8 ASR, public audio only."""
import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
import numpy as np,time,json,sys,ctypes as C,hashlib,re,unicodedata,subprocess,resource
from pathlib import Path
P=Path('/tmp/wk-nemo-asr');M=P/'model.gguf';LIB=P/'nemo-speech-0.3.1-linux-x86_64-cpu/lib/libnemo_speech_asr_c.so'
PIN='3fc991d3badad7277c11030a7519832cddaf2057aafed6d4b25147e953a070b1';INPUT_PINS={'ko81': '7e92bfd5072b2e148703a9cb7428d9d324a6ed3056bee01c9d794423b4987867', 'ko216': '993ade26ab7e184eb84805363c55b31bd0966fbf388872d7e1b49f7a686db7c9', 'hike110': '6aa845dc8c248bf4f3c9aba2b7948a5201c57514febaeddff645cb2a7bee5ccb', 'hike116': '15bc7ab3593e5dca9acb9ef4d6a5f724925eb18d67964b506f0232ad53affeb2'};FS=16000;void=C.c_void_p;size=C.c_size_t;int32=C.c_int32
class Backend(C.Structure):_fields_=[('size',size),('gpu',int32)]
class Model(C.Structure):_fields_=[('size',size),('path',C.c_char_p),('name',C.c_char_p)]
class Streaming(C.Structure):_fields_=[('size',size),('chunk_size',C.c_float),('ctc_left_padding',C.c_float),('ctc_right_padding',C.c_float),('rnnt_right_context',int32)]
class Endpoint(C.Structure):_fields_=[('size',size),('enable',C.c_bool),('vad_based',C.c_bool),('stop_history_eou_ms',int32)]
class Recognizer(C.Structure):_fields_=[('size',size)]+[(k,void) for k in ['backend','model','streaming','decoder','vad','endpointing','postproc','diar','batching','salm']]
class Options(C.Structure):
 _fields_=[('size',size),('request_id',C.c_char_p),('language_code',C.c_char_p)]+[(k,C.c_bool) for k in ['interim_results','enable_word_time_offsets','enable_automatic_punctuation','verbatim_transcripts','profanity_filter']]+[('stop_history_eou_ms',int32),('speech_contexts',void),('speech_context_count',size),('max_alternatives',int32),('enable_speaker_diarization',C.c_bool),('max_speaker_count',int32)]
class Api:
 def __init__(self):
  self.lib=C.CDLL(str(LIB))
  for n,args,ret in [
   ('create',[C.POINTER(Recognizer),C.POINTER(void)],C.c_int),('destroy',[void],None),('recognition_options_default',[],Options),
   ('streaming_recognize',[void,C.POINTER(Options),C.POINTER(void)],C.c_int),('stream_push_f32',[void,C.POINTER(C.c_float),size,int32],C.c_int),
   ('stream_finish',[void],C.c_int),('stream_next',[void,C.POINTER(void)],C.c_int),('stream_close',[void],None),
   ('result_is_final',[void],C.c_bool),('result_audio_processed',[void],C.c_float),('result_alternative_count',[void],size),
   ('result_transcript',[void,size],C.c_char_p),('result_language_count',[void,size],size),('result_language_code',[void,size,size],C.c_char_p),('result_destroy',[void],None),('last_error',[],C.c_char_p)]:
   f=getattr(self.lib,'nemo_speech_asr_'+n);f.argtypes=args;f.restype=ret;setattr(self,n,f)
 def check(self,r):
  if r:raise RuntimeError(f'C ABI status {r}: {self.last_error()}')
def digest(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def public_metadata(name):
 if name=='silence':return {'dataset':'zero','row':None}
 dataset='Bingsu/zeroth-korean' if name.startswith('ko') else 'thetaone-ai/HiKE'
 return {'dataset':dataset,'row':int(name[2:] if name.startswith('ko') else name[4:]),'sha256':INPUT_PINS[name]}
def checked_input(name):
 if name=='silence':return np.zeros(2*FS,np.float32),{'reference':''}
 p=P/(name+'.audio')
 if digest(p)!=INPUT_PINS[name]:raise ValueError('Public input hash mismatch')
 provided=json.loads((P/(name+'.json')).read_text())
 expected=public_metadata(name)
 if any(provided.get(k)!=expected[k] for k in ('dataset','row')) or not isinstance(provided.get('reference'),str):raise ValueError('Public reference metadata mismatch')
 x=np.frombuffer(subprocess.check_output(['ffmpeg','-v','error','-i',str(p),'-f','f32le','-ac','1','-ar',str(FS),'-']),dtype='<f4').copy()
 return x,{'reference':provided['reference']}
def tokens(s):
 return re.findall(r'[a-z]+|[가-힣]|[0-9]+',unicodedata.normalize('NFC',s).casefold())
def chars(s):return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if c.isalnum())
def ed(a,b):
 q=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  z=[i]
  for j,y in enumerate(b,1):z.append(min(z[-1]+1,q[j]+1,q[j-1]+(x!=y)))
  q=z
 return q[-1]
def prefix(a,b):
 n=0
 for x,y in zip(a,b):
  if x!=y:break
  n+=1
 return n
def run(api,r,name,lang,chunkms=100):
 x,d=checked_input(name)
 opt=api.recognition_options_default();opt.language_code=lang.encode();opt.interim_results=True;opt.verbatim_transcripts=True
 s=void();api.check(api.streaming_recognize(r,C.byref(opt),C.byref(s)));old='';events=[];finals=[];times=[];first=None
 def drain(audio):
  nonlocal old,first
  while True:
   res=void();api.check(api.stream_next(s,C.byref(res)))
   if not res:break
   try:
    f=api.result_is_final(res);z=(api.result_transcript(res,0) or b'').decode() if api.result_alternative_count(res) else ''
    event={'is_final':f,'audio_s':audio,'decoded_s':api.result_audio_processed(res),'text':z,'languages':[(api.result_language_code(res,0,i) or b'').decode() for i in range(api.result_language_count(res,0))] if api.result_alternative_count(res) else []}
    if f:finals.append(z);events.append(event);old=''
    elif z!=old:
     event['previous_chars_retracted']=len(old)-prefix(old,z);events.append(event);old=z
     if z.strip() and first is None:first=audio
   finally:api.result_destroy(res)
 try:
  N=len(x);n=chunkms*FS//1000
  for b in range(0,N,n):
   c=np.ascontiguousarray(x[b:b+n],dtype=np.float32);t=time.perf_counter()
   api.check(api.stream_push_f32(s,c.ctypes.data_as(C.POINTER(C.c_float)),len(c),FS));drain((b+len(c))/FS);times.append((time.perf_counter()-t)*1000)
  t=time.perf_counter();api.check(api.stream_finish(s));drain(N/FS);flush=(time.perf_counter()-t)*1000
  final=' '.join(f for f in finals if f.strip());ref=d['reference'];rt=tokens(ref);hyp=tokens(final)
  return dict(name=name,language=lang,chunk_ms=chunkms,seconds=N/FS,first_partial_audio_s=first,changed_partials=sum(not e['is_final'] for e in events),nonempty_partials=sum(not e['is_final'] and bool(e['text'].strip()) for e in events),retracted_chars=sum(e.get('previous_chars_retracted',0) for e in events),final_text=final,final_count=len(finals),final_edit_chars=ed(chars(ref),chars(final)),ref_chars=len(chars(ref)),mixed_edit_tokens=ed(rt,hyp),mixed_ref_tokens=len(rt),english_ref=[t for t in rt if re.fullmatch('[a-z]+',t)],english_hyp=[t for t in hyp if re.fullmatch('[a-z]+',t)],wall_ms=sum(times)+flush,rtf=(sum(times)+flush)/1000/(N/FS),p95_push_ms=float(np.percentile(times,95)),max_push_ms=max(times),flush_ms=flush,rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,events=events,metadata=public_metadata(name))
 finally:api.stream_close(s)
if __name__=='__main__':
 assert digest(M)==PIN
 api=Api();b=Backend(C.sizeof(Backend),-1);m=Model(C.sizeof(Model),str(M).encode(),None);e=Endpoint(C.sizeof(Endpoint),False,False,0)
 rc=int(sys.argv[1]) if len(sys.argv)>1 else None
 stream=Streaming(C.sizeof(Streaming),.16,1.92,1.92,rc or -1)
 cfg=Recognizer(C.sizeof(Recognizer),C.addressof(b),C.addressof(m),C.addressof(stream) if rc is not None else None,None,None,C.addressof(e),None,None,None,None);r=void()
 t=time.perf_counter();api.check(api.create(C.byref(cfg),C.byref(r)));load_ms=(time.perf_counter()-t)*1000
 out=[]
 try:
  for name,lang in [('ko81','ko-KR'),('ko216','ko-KR'),('hike110','ko-KR'),('hike116','ko-KR'),('hike110','auto'),('hike116','auto'),('silence','ko-KR')]:
   o=run(api,r,name,lang);o={k:v for k,v in o.items() if k not in ('final_text','english_ref','english_hyp','events')};out.append(o);print(name,lang,'first',o['first_partial_audio_s'],'partials',o['nonempty_partials'],'MER',o['mixed_edit_tokens'],'/',o['mixed_ref_tokens'],'rtf',round(o['rtf'],3),'rss',o['rss_kib'],flush=True)
   Path(f'asr_results_rc{rc}.json' if rc is not None else 'asr_results.json').write_text(json.dumps(dict(runtime='NVIDIA NeMo-Speech.cpp v0.3.1 Linux x86_64 CPU',model_pin=PIN,model_size=M.stat().st_size,right_context=rc,load_ms=load_ms,cases=out),ensure_ascii=False,indent=2))
 finally:api.destroy(r)
