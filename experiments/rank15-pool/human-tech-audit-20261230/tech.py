import pathlib,re,html,json,hashlib,sqlite3,subprocess,time,ctypes as C
import numpy as np
import rank15_core as r
P=pathlib.Path(__file__).parent;H=lambda b:hashlib.sha256(b).hexdigest()
sources={'fex':('76fb071e883cd7f0d7f151d708b5ed0810d1a847a4a3f0a98f0fe78179716a63','Tony Wasserka','https://media.ccc.de/v/39c3-breaking-architecture-barriers-running-x86-games-and-apps-on-arm'),
'text':('d4fe736e41211145a7c0472fbd657dccd5e43749315c292e98dfc53ea15de9e2','Nicolas Rougier','https://media.ccc.de/v/39c3-the-art-of-text-rendering')}
# Fixed topic terms chosen from the publisher abstract before reviewing caption content.
expert=set('arm x86 cpu gpu linux compiler emulator emulation binary register cache memory rendering font fonts unicode glyph glyphs kerning shaping typography rasterization wine steam architecture architectures'.split())
def ts(s):
 h,m,v=map(float,s.split(':'));return h*3600+m*60+v
def cues(p):
 for block in re.split(r'\n\s*\n',p.read_text()):
  lines=block.splitlines()
  for i,l in enumerate(lines):
   m=re.match(r'(\d\d:\d\d:\d\d\.\d+)\s+-->\s+(\d\d:\d\d:\d\d\.\d+)',l)
   if m:
    a,b=map(ts,m.groups());text=html.unescape(re.sub('<[^>]+>',' ',' '.join(lines[i+1:])))
    words=re.findall(r"[a-z0-9]+(?:'[a-z]+)?",text.lower())
    yield a,b,words
c=sqlite3.connect((P/'main_pool.sqlite').as_uri()+'?mode=ro&immutable=1',uri=True)
rows=c.execute("select label,frames_blob,frames_sha256,code_count from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall()
assert len(rows)==3580
labels=sorted({x[0] for x in rows});ix={l:i for i,l in enumerate(labels)}
for l,b,h,n in rows:
 assert r.valid_sequence(r.unpack_codes(b)) and (h is None or H(b)==h) and (n is None or len(b)//2==n)
ids=np.array([ix[x[0]] for x in rows]);mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rows],np.uint16)
fn=C.CDLL(str(P/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int
ptr=lambda a:C.c_void_p(a.ctypes.data)
out=[];cov={};man=[]
for s,(sha,author,url) in sources.items():
 audio=P/(s+'.mp3');sub=P/(s+'.vtt');assert H(audio.read_bytes())==sha
 allc=list(cues(sub));inside=[w for a,b,ws in allc if a>=180 and b<=220 for w in ws]
 # captions for held excerpt, no textual hint to search. Do not save caption text.
 terms=[w for w in inside if w in expert]
 cov[s]=dict(caption_words=len(inside),bank_words=sum(w in ix for w in inside),distinct=len(set(inside)),distinct_bank=len(set(inside)&set(ix)),expert_tokens=len(terms),expert_tokens_in_bank=sum(w in ix for w in terms),expert_distinct=sorted(set(terms)),expert_in_bank=sorted(set(terms)&set(ix)))
 single=[(a,b,ws[0]) for a,b,ws in allc if len(ws)==1 and .2<=b-a<=1.5]
 for a,b,l in single:
  # whole publisher cue; provisional because caption timing not hand verified word boundaries.
  pcm=subprocess.check_output(['ffmpeg','-v','error','-ss',str(a),'-i',str(audio),'-t',str(b-a),'-ar','16000','-ac','1','-f','s16le','pipe:1'])
  for rate in (1.,1.5,2.):
   q=pcm if rate==1 else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1'],input=pcm)
   codes=r.sketch(q) if len(q)>=1024 else []
   row=dict(source=s,source_sha=sha,caption_start=a,caption_end=b,label=l,rate=rate,known=l in ix,rank_ready=bool(codes),pcm_sha=H(q),strict=False,top5=False)
   if codes:
    query=np.ascontiguousarray(r.sampled(codes,24),np.uint16);v=np.empty(len(mat),np.int32)
    t=time.perf_counter();assert fn(ptr(query),ptr(mat),len(mat),ptr(v))==0
    m=np.full(len(labels),30000,np.int32);np.minimum.at(m,ids,v);o=np.argsort(m,kind='stable');elapsed=(time.perf_counter()-t)*1000
    row.update(top1=labels[o[0]],strict=bool(l in ix and labels[o[0]]==l and m[o[0]]<m[o[1]]),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),ms=elapsed)
   out.append(row)
 man.append(dict(source=s,author=author,url=url,license='CC BY 4.0',audio_sha=sha,captions_sha=H(sub.read_bytes()),full_cues=len(allc),single_word_cues=len(single),selection='0.2–1.5s one normalized word cue, held for candidate diagnostic only'))
res=dict(coverage=cov,manifest=man,candidates=out,word_recognition='NOT_AVAILABLE: official rank comparator is not a continuous word decoder; provisional single-cue diagnostic only',bank_rows=len(rows),bank_labels=len(labels),expert_terms_present=sorted(expert&set(ix)),expert_terms_missing=sorted(expert-set(ix)))
(P/'tech-result.json').write_text(json.dumps(res,indent=2))
print(json.dumps(dict(coverage=cov,manifest=man,candidates={str(rate):dict(n=sum(a['rate']==rate for a in out),known=sum(a['rate']==rate and a['known'] for a in out),strict=sum(a['rate']==rate and a['strict'] for a in out),top5=sum(a['rate']==rate and a['top5'] for a in out)) for rate in (1.,1.5,2.)},expert_terms_present=res['expert_terms_present']),indent=2))
