"""Fresh public synthetic host-language comparison; no implicit download, phone or production."""
import argparse,hashlib,io,json,struct,subprocess,sys,time,unicodedata,wave
from pathlib import Path
MODEL_SHA='ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb'
SOURCE_SHA='7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445'
MODEL_BYTES=190085487
ARMS=('ko','auto','en')
KR=('바다 위 작은 배가 천천히 지나갑니다','창문 옆에 놓인 꽃병을 옮겨 주세요','오늘 점심에는 따뜻한 국수를 먹습니다','산책로 끝에서 작은 다리를 건넙니다','서랍 속에 남은 종이를 정리합니다','푸른 의자를 문 앞으로 가져오세요','도서관에서 오래된 지도책을 찾습니다','우편함에 도착한 편지를 확인합니다','수요일 오후에 화분에 물을 줍니다','낮은 언덕을 지나 작은 공원으로 갑니다','고양이가 조용한 복도에서 잠을 잡니다','마을 시장에서 신선한 사과를 고릅니다')
EN=('The blue bicycle rests beside the porch','Put the wooden spoon on the lower shelf','We will pick fresh pears after lunch','A small lantern hangs above the gate','The yellow notebook belongs on the desk','Rain clouds drift beyond the eastern hill','Please fold the clean towel in half','The quiet garden has three apple trees','A silver pencil rolled beneath the cabinet','Fresh bread cools beside the kitchen window','The river bends around the old stone wall','Walk slowly across the narrow wooden bridge')
MIX=[(('ko','파란 상자를'),('en','blue box'),('ko','라고 적어 주세요')),(('en','Open the window'),('ko','창문을 열어 주세요')),(('ko','이 종이에는'),('en','garden plan'),('ko','이라고 쓰여 있습니다')),(('en','Check the lower shelf'),('ko','아래 선반을 확인하세요')),(('ko','책 표지의'),('en','green label'),('ko','을 확인합니다')),(('en','Turn left at the bridge'),('ko','다리 앞에서 왼쪽으로 가세요')),(('ko','서랍에'),('en','wooden ruler'),('ko','를 넣어 주세요')),(('en','Please bring a towel'),('ko','수건을 가져다 주세요')),(('ko','지도에'),('en','north gate'),('ko','를 표시합니다')),(('en','The box is empty'),('ko','상자 안에는 아무것도 없습니다')),(('ko','노트에'),('en','walking route'),('ko','를 그립니다')),(('en','Start with the yellow key'),('ko','노란 열쇠부터 사용하세요'))]
def specs():
 out=[]
 for cat,seq in [('kr',[(('ko',x),) for x in KR]),('en',[(('en',x),) for x in EN]),('mixed',MIX)]:
  for j,parts in enumerate(seq):
   sp='cal' if j<4 else 'test';mode='normal' if j%2==0 else 'machine_whisper';speed,pitch=(142+j*7,38+j*5) if sp=='cal' else (161+(j%4)*14,61+(j%4)*4)
   out.append(dict(id=f'{cat}-{j:02}',category=cat,split=sp,mode=mode,speed=speed,pitch=pitch,parts=[list(p) for p in parts],reference=' '.join(x for _,x in parts)))
 for j in range(4):out.append(dict(id=f'silence-{j:02}',category='silence',split='cal' if j<2 else 'test',mode='silence',speed=0,pitch=0,parts=[],reference=''))
 assert len(out)==40 and len({s['reference'] for s in out if s['category']!='silence'})==36
 return out
def sha(x):return hashlib.sha256(x).hexdigest()
def filehash(p):
 h=hashlib.sha256()
 with p.open('rb') as f:
  for x in iter(lambda:f.read(1048576),b''):h.update(x)
 return h.hexdigest()
def canon(s):return ' '.join(''.join(c if unicodedata.category(c)[0] in 'LN' else ' ' for c in unicodedata.normalize('NFC',s).casefold()).split())
def edit(a,b):
 prev=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  z=[i]
  for j,y in enumerate(b,1):z.append(min(prev[j]+1,z[-1]+1,prev[j-1]+(x!=y)))
  prev=z
 return prev[-1]
def score(ref,hyp):
 a,b=canon(ref),canon(hyp);ca=''.join(a.split());cb=''.join(b.split());return dict(chars=len(ca),char_edits=edit(ca,cb),words=len(a.split()),word_edits=edit(a.split(),b.split()),abstained=not bool(cb),false_silence_accept=not ca and bool(cb))
def wav(pcm):
 with io.BytesIO() as b:
  with wave.open(b,'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(16000);w.writeframes(pcm)
  return b.getvalue()
def decodewav(data):
 with wave.open(io.BytesIO(data),'rb') as w:
  assert w.getnchannels()==1 and w.getsampwidth()==2 and w.getframerate()==16000 and w.getcomptype()=='NONE';n=w.getnframes();assert 1<=n<=288000;pcm=w.readframes(n);assert len(pcm)==2*n
 return n,pcm
def synth(part,s):
 lang,text=part;voice=('ko' if lang=='ko' else 'en-us')+('+whisper' if s['mode']=='machine_whisper' else ('+m3' if s['split']=='cal' else '+f3'))
 a=subprocess.run(['espeak-ng','-v',voice,'-s',str(s['speed']),'-p',str(s['pitch']),'--stdout',text],check=True,capture_output=True,timeout=15)
 b=subprocess.run(['ffmpeg','-nostdin','-v','error','-f','wav','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','-c:a','pcm_s16le','pipe:1'],input=a.stdout,check=True,capture_output=True,timeout=15)
 assert b.stdout and len(b.stdout)%2==0
 return b.stdout,voice
def generate(out):
 out.mkdir(parents=True,exist_ok=False);rows=[]
 for s in specs():
  if s['category']=='silence':pcm=b'\0'*32000*(2+int(s['id'][-1]));voices=[]
  else:
   chunks=[synth(p,s) for p in s['parts']];voices=[v for _,v in chunks];pcm=b'\0'*3200+(b'\0'*6400).join(x for x,_ in chunks)+b'\0'*3200
  data=wav(pcm);n,raw=decodewav(data);assert raw==pcm;name=s['id']+'.wav';(out/name).write_bytes(data)
  rows.append({**s,'voices':voices,'file':name,'samples':n,'wav_sha256':sha(data),'pcm_sha256':sha(pcm)})
 assert len({r['pcm_sha256'] for r in rows if r['category']!='silence'})==36
 m=out/'manifest.json';m.write_text(json.dumps(dict(schema=1,source_sha256=SOURCE_SHA,model_sha256=MODEL_SHA,scope='original public synthetic phrases; machine-whisper not human, mixed concatenated language spans',rows=rows),ensure_ascii=False,indent=2),encoding='utf-8');(out/'manifest.sha256').write_text(filehash(m)+'\n')
def inputs(root):
 m=root/'manifest.json';assert filehash(m)==(root/'manifest.sha256').read_text().strip();d=json.loads(m.read_text(encoding='utf-8'));assert d['schema']==1 and d['source_sha256']==SOURCE_SHA and d['model_sha256']==MODEL_SHA
 expected=specs();assert len(d['rows'])==len(expected) and {p.name for p in root.iterdir()}=={'manifest.json','manifest.sha256',*(s['id']+'.wav' for s in expected)}
 rows=[]
 for s,r in zip(expected,d['rows']):
  assert all(r[k]==v for k,v in s.items());name=s['id']+'.wav';assert r['file']==name and not (root/name).is_symlink()
  data=(root/name).read_bytes();n,pcm=decodewav(data);assert n==r['samples'] and sha(data)==r['wav_sha256'] and sha(pcm)==r['pcm_sha256']
  if s['category']=='silence':assert not any(pcm)
  rows.append((r,pcm))
 assert len({r['pcm_sha256'] for r,_ in rows if r['category']!='silence'})==36
 return filehash(m),rows
def parse_output(blob,n):
 if len(blob)<12 or blob[:4]!=b'WKLP':raise ValueError('bad handshake')
 load=struct.unpack('>Q',blob[4:12])[0];pos=12;out=[]
 for _ in range(n):
  if len(blob)-pos<24:raise ValueError('short native result')
  rc,length,dec,whole=struct.unpack('>iIQQ',blob[pos:pos+24]);pos+=24
  if length>8192 or len(blob)-pos<length or whole<dec:raise ValueError('bad result')
  if rc and length:raise ValueError('failed decode emitted text')
  raw=blob[pos:pos+length];pos+=length
  invalid_utf8=False
  try:text=raw.decode('utf-8',errors='strict')
  except UnicodeDecodeError:
   # Mirror production strict UTF-8 rejection: no replacement text, no lost next frame.
   # Only a complete structurally valid native result can take this row-level path.
   text='';invalid_utf8=True
  out.append(dict(rc=rc,text=text,decode_us=dec,wall_us=whole,invalid_utf8=invalid_utf8))
 if pos!=len(blob):raise ValueError('trailing native output')
 return load,out
def run(root,model,binary,arm,out):
 assert arm in ARMS and model.stat().st_size==MODEL_BYTES and filehash(model)==MODEL_SHA
 m,rows=inputs(root);payload=b''.join(struct.pack('>I',r['samples'])+pcm for r,pcm in rows);t=time.monotonic_ns()
 p=subprocess.run([str(binary.resolve()),str(model.resolve()),arm],input=payload,capture_output=True,timeout=2100,check=True);elapsed=(time.monotonic_ns()-t)//1000
 load,v=parse_output(p.stdout,len(rows));result=[]
 for (r,_),a in zip(rows,v):
  dur=r['samples']/16000
  result.append({**r,**a,**score(r['reference'],a['text']),'decode_rtf':a['decode_us']/1e6/dur,'wall_rtf':a['wall_us']/1e6/dur,'excess_ms':max(0,a['wall_us']/1000-dur*1000)})
 out.write_text(json.dumps(dict(schema=2,arm=arm,manifest_sha256=m,model_sha256=MODEL_SHA,source_sha256=SOURCE_SHA,native_sha256=filehash(binary),model_load_us=load,process_wall_us=elapsed,rows=result),ensure_ascii=False,indent=2),encoding='utf-8')
def q(a,p):
 a=sorted(a);x=(len(a)-1)*p;i=int(x);return a[i]+(a[min(i+1,len(a)-1)]-a[i])*(x-i)
def agg(rows):
 c=sum(r['chars'] for r in rows);w=sum(r['words'] for r in rows);ce=sum(r['char_edits'] for r in rows);we=sum(r['word_edits'] for r in rows)
 return dict(n=len(rows),chars=c,char_edits=ce,cer=ce/c if c else None,words=w,word_edits=we,wer=we/w if w else None,abstentions=sum(r['abstained'] for r in rows),native_decode_failures=sum(r['rc']!=0 for r in rows),invalid_utf8_outputs=sum(r['invalid_utf8'] for r in rows),decode_failures=sum(r['rc']!=0 or r['invalid_utf8'] for r in rows),false_silence_accept=sum(r['false_silence_accept'] for r in rows),p50_wall_rtf=q([r['wall_rtf'] for r in rows],.5),p95_wall_rtf=q([r['wall_rtf'] for r in rows],.95),p50_wall_ms=q([r['wall_us']/1000 for r in rows],.5),p95_wall_ms=q([r['wall_us']/1000 for r in rows],.95),sum_excess_ms=sum(r['excess_ms'] for r in rows))
def summarize(files,out):
 d=[json.loads(p.read_text(encoding='utf-8')) for p in files];assert len(d)==3 and {r['arm'] for r in d}==set(ARMS) and len({r['manifest_sha256'] for r in d})==1 and all(r['schema']==2 and r['model_sha256']==MODEL_SHA and r['source_sha256']==SOURCE_SHA for r in d)
 keys=('id','category','split','mode','samples','pcm_sha256','wav_sha256','reference')
 for r in d:
  assert len(r['rows'])==40 and all(all(x[k]==s[k] for k in ('id','category','split','mode','reference')) for x,s in zip(r['rows'],specs()))
  for x in r['rows']:
   assert type(x['invalid_utf8']) is bool and (not x['invalid_utf8'] or (not x['text'] and x['rc']==0))
   assert all(x[k]==v for k,v in score(x['reference'],x['text']).items()) and (not x['rc'] or not x['text'])
  assert [[x[k] for k in keys] for x in r['rows']]==[[x[k] for k in keys] for x in d[0]['rows']]
 by={r['arm']:{s:{c:agg([x for x in r['rows'] if x['split']==s and x['category']==c]) for c in ('kr','en','mixed','silence')} for s in ('cal','test')} for r in d}
 a,b=by['auto']['test'],by['ko']['test'];ok=a['kr']['cer']<=b['kr']['cer'] and a['en']['cer']<b['en']['cer'] and a['mixed']['cer']<b['mixed']['cer'] and a['silence']['false_silence_accept']<=b['silence']['false_silence_accept'] and all(a[k]['p95_wall_rtf']<=1.2*b[k]['p95_wall_rtf'] for k in ('en','mixed')) and all(a[k]['decode_failures']==0 for k in a)
 by_mode={r['arm']:{s:{c:{m:agg([x for x in r['rows'] if x['split']==s and x['category']==c and x['mode']==m]) for m in ('normal','machine_whisper')} for c in ('kr','en','mixed')} for s in ('cal','test')} for r in d}
 out.write_text(json.dumps(dict(schema=2,scope='host synthetic, no device or human accuracy claim',same_manifest_sha256=d[0]['manifest_sha256'],metrics=by,metrics_by_mode=by_mode,auto_predeclared_test_gate=ok,promotion=False),ensure_ascii=False,indent=2),encoding='utf-8')
def main():
 p=argparse.ArgumentParser();sub=p.add_subparsers(dest='task',required=True)
 x=sub.add_parser('generate');x.add_argument('--output',type=Path,required=True)
 x=sub.add_parser('run')
 for k in ('input','model','binary','output'):x.add_argument('--'+k,type=Path,required=True)
 x.add_argument('--arm',choices=ARMS,required=True)
 x=sub.add_parser('summarize');x.add_argument('--results',type=Path,nargs=3,required=True);x.add_argument('--output',type=Path,required=True);a=p.parse_args()
 if a.task=='generate':generate(a.output)
 elif a.task=='run':run(a.input,a.model,a.binary,a.arm,a.output)
 else:summarize(a.results,a.output)
if __name__=='__main__':
 if len(sys.argv)==1:
  import unittest;sys.exit(not unittest.TextTestRunner().run(unittest.defaultTestLoader.loadTestsFromName('test_language_eval')).wasSuccessful())
 main()
