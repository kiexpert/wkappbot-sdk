"""Bounded public-speech early-LID experiment. No labels/text supplied to classifier."""
import csv,hashlib,json,pathlib,re,subprocess,tarfile,struct,random,math,array
HERE=pathlib.Path(__file__).resolve().parent
BASE=HERE.parent; WORK=BASE.parent
FLEURS=WORK/'wk-ko-fast-pilot'; FOSDEM=WORK/'wk-tech-fosdem-pilot'; MULTI=WORK/'wk-tech-multi-pilot'; HIKE=WORK/'wk-hike-mixed-pilot'
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
for p,h in ((FLEURS/'baseline.json','717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29'),(FLEURS/'assets/test.tar.gz','3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'),(FLEURS/'assets/test.tsv','cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'),(FOSDEM/'assets/clip.wav','ea97ee38233f911a1a3bf0fa0c214017db26baef2bbaf2fd4faa186c78580415'),(FOSDEM/'assets/captions.vtt','80ac2c1c5846006960bf168edb0990ced0ce69608394f008f4878e61b11c7f65'),(MULTI/'manifest.json','36c59c01bde58455c8575f1cf901cf3ab7a32cb482c3dcc2f0f50745ae50734e'),(HIKE/'assets/hike.parquet','cc807d5e31c92df85a46445b28df2b239f7fb33943a35502161af61c1ee8b4d0'),(HIKE/'report.json','5e3cfc6203ab0b245886f89fab2bfd9b6d0758eff1b21e6578cb34f49928590e')):
    assert sha(p)==h,(p.name,'digest mismatch')
def convert(wav,rate=1,start=0,length=None):
    af=(f'atrim=start={start}:duration={length},asetpts=PTS-STARTPTS,' if length is not None else '')+(f'atempo={rate}' if rate!=1 else 'anull')
    return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-af',af,'-ac','1','-ar','16000','-f','s16le','pipe:1'],input=wav,capture_output=True,check=True).stdout
def sec(s):
    a=s.split(':');return (float(a[0])*3600 if len(a)==3 else 0)+float(a[-2])*60+float(a[-1])
def cues(path,lo,hi):
    out=[]
    for block in re.split(r'\r?\n\r?\n',path.read_text().strip()):
        l=block.splitlines()
        if l and '-->' in l[0]:
            a,b=(sec(x.strip().split()[0]) for x in l[0].split('-->'))
            if a>=lo-1e-6 and b<=hi+1e-6:out.append((a,b,' '.join(l[1:])))
    return out
samples=[]
def add(name,group,split,metric,ref,pcm):
    assert 0<len(pcm)<=640000 and len(pcm)%2==0
    samples.append(dict(name=name,group=group,split=split,metric=metric,ref=ref,pcm=pcm))
base=json.loads((FLEURS/'baseline.json').read_text())
tgt={r['public_clip_id']:r for r in base['rows'] if r['ordinal'] in (2,3,4,5)}
refs={r[1]:r[2] for r in csv.reader((FLEURS/'assets/test.tsv').open(),delimiter='\t',quoting=csv.QUOTE_NONE) if r[1] in tgt}
with tarfile.open(FLEURS/'assets/test.tar.gz') as f:
    for m in f:
        k=pathlib.PurePosixPath(m.name).name
        if m.isfile() and k in tgt:
            wav=f.extractfile(m).read();assert hashlib.sha256(wav).hexdigest()==tgt[k]['pcm_sha256']
            i=tgt[k]['ordinal'];add(f'fleurs-{i}','ko','dev' if i in (2,3) else 'heldout','ko',refs[k],convert(wav))
c=cues(FOSDEM/'assets/captions.vtt',17.72,27.4);assert len(c)==2
add('fosdem-package','en','dev','en',' '.join(x[2] for x in c),convert((FOSDEM/'assets/clip.wav').read_bytes(),length=9.68))
manifest=json.loads((MULTI/'manifest.json').read_text())
for name in ('git','core'):
    m=manifest[name]; p=MULTI/'assets'/name
    for fn in ('clip.wav','captions.vtt'):assert sha(p/fn)==m['sha'][fn]
    c=cues(p/'captions.vtt',m['start_s'],m['end_s'])
    assert c
    # First contiguous complete caption span reaching ≥6s, limited to 14s; predeclared.
    chosen=[]
    for cue in c:
        if cue[1]-c[0][0]>14:break
        chosen.append(cue)
        if cue[1]-c[0][0]>=6:break
    assert chosen and chosen[-1][1]-chosen[0][0]>=6
    start=chosen[0][0]-m['start_s'];length=chosen[-1][1]-chosen[0][0]
    add('fosdem-'+name,'en','heldout','en',' '.join(x[2] for x in chosen),convert((p/'clip.wav').read_bytes(),start=start,length=length))
import pyarrow.parquet as pq
t=pq.read_table(HIKE/'assets/hike.parquet',columns=['audio','text_normalized']); assert t.num_rows==1121
prior={r['ordinal']:r for r in json.loads((HIKE/'report.json').read_text())['rows']}
for i in (510,545):
    wav=t['audio'][i].as_py()['bytes'];assert hashlib.sha256(wav).hexdigest()==prior[i]['audio_sha256']
    add('hike-'+str(i),'mixed','heldout','ko',t['text_normalized'][i].as_py(),convert(wav))
del t
assert len(samples)==9
samples.sort(key=lambda d:(d['split'],d['name']))
# Additional classification-only conditions, never used for routing accuracy tuning.
original=list(samples)
rng=random.Random(1261)
for name in ('fleurs-4','fosdem-git'):
    src=next(s for s in original if s['name']==name)
    raw=src['pcm']; fast=subprocess.run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af','atempo=1.5','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True).stdout
    add(name+'-1.5x',src['group'],'stress',src['metric'],None,fast)
    add(name+'-short','uncertain','stress',src['metric'],None,raw[:16000]) # .5s
    x=array.array('h');x.frombytes(raw)
    rms=math.sqrt(sum(v*v for v in x)/len(x)); scale=rms/math.sqrt(1/3)
    mixed=array.array('h',(max(-32768,min(32767,round(v+scale*rng.uniform(-1,1)))) for v in x))
    add(name+'-noise0db',src['group'],'stress',src['metric'],None,mixed.tobytes())
add('silence','noise','stress','ko',None,bytes(32000*3))
noise=array.array('h',(rng.randint(-5000,5000) for _ in range(16000*3)))
add('synthetic-white','noise','stress','ko',None,noise.tobytes())
# One persistent classifier process, model loaded once. Binary frames only; no labels supplied.
models=BASE/'models'
asr=models/'ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb.model'
vad=models/'2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987.model'
assert sha(asr)==asr.stem and sha(vad)==vad.stem
p=subprocess.Popen([str(HERE/'build/lid_probe'),str(asr),str(vad)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
report={'status':'partial','rows':[]}
def save(): (HERE/'report.json').write_text(json.dumps(report,indent=2)+'\n')
for s in samples:
    pcm=s['pcm'];p.stdin.write(struct.pack('<I',len(pcm)//2)+pcm);p.stdin.flush()
    line=p.stdout.readline().decode().split();assert line,('lid process terminated',p.poll())
    row={k:s[k] for k in ('name','group','split','metric')}
    row.update(input_sha256=hashlib.sha256(pcm).hexdigest(),input_samples=len(pcm)//2)
    if line[0]=='ABSTAIN':
        _,setup,vad_ms,first,count,voiced=line
        row['vad']={'setup_ms':float(setup),'vad_ms':float(vad_ms),'first_sample':int(first),'prefix_samples':int(count),'voiced_windows':int(voiced)}
        row['lid']={'192':{'decision':'abstain','reason':'vad_or_short'},'1500':{'decision':'abstain','reason':'vad_or_short'}}
    else:
        lines=[line,p.stdout.readline().decode().split()]
        row['lid']={}
        for l in lines:
            _,context,setup,vad_ms,first,count,voiced,top,prob,second,decision,elapsed=l
            row['vad']={'setup_ms':float(setup),'vad_ms':float(vad_ms),'first_sample':int(first),'prefix_samples':int(count),'voiced_windows':int(voiced)}
            row['lid'][context]={'top_language':top,'probability':float(prob),'runnerup_probability':float(second),'decision':decision,'lid_ms':float(elapsed)}
    report['rows'].append(row);save()
    print(s['name'],s['group'],row['lid'],flush=True)
p.stdin.close();assert p.wait(timeout=10)==0
# Exact official native decoder oracle/AUTO controls on six held-out source clips only.
cp=f"{BASE/'classes'}:/tmp/wk-r5-host-cache/kotlin-stdlib-2.0.20.jar"
for s in samples:
    if s['split']!='heldout':continue
    row=next(r for r in report['rows'] if r['name']==s['name']);row['decode']={}
    for mode in ('ko','en','auto'):
        lib=BASE/'build' if mode=='ko' else BASE/'language-review-sector'/mode
        try:
            q=subprocess.run(['java',f'-Djava.library.path={lib}','-cp',cp,'kr.kivilab.appbot.ui.HostSpeechBenchmarkKt',str(models),s['metric'],s['ref']],input=s['pcm'],capture_output=True,timeout=120)
            if q.returncode: row['decode'][mode]={'status':'failed','exit':q.returncode};save();continue
            l=next(l for l in q.stdout.decode().splitlines() if l.startswith('METRIC '))
            r={k:float(v) if '.' in v else int(v) for k,v in (x.split('=') for x in l.split()[1:])}
            r['empty_spans']=r['spans']-r['endpoints'];row['decode'][mode]=r
            print(s['name'],mode,r,flush=True)
        except subprocess.TimeoutExpired:row['decode'][mode]={'status':'timeout'}
        save()
report['status']='complete';save()
