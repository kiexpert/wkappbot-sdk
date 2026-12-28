"""Fixed second-prefix strategy; public PCM only passed to classifier, no reference text."""
import csv,hashlib,json,pathlib,re,subprocess,tarfile,struct,random,math,array,statistics
HERE=pathlib.Path(__file__).resolve().parent; BASE=HERE.parent; WORK=BASE.parent
FLEURS=WORK/'wk-ko-fast-pilot'; MULTI=WORK/'wk-tech-multi-pilot'; HIKE=WORK/'wk-hike-mixed-pilot'
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
for p,h in ((FLEURS/'baseline.json','717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29'),(FLEURS/'assets/test.tar.gz','3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'),(FLEURS/'assets/test.tsv','cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'),(MULTI/'manifest.json','36c59c01bde58455c8575f1cf901cf3ab7a32cb482c3dcc2f0f50745ae50734e'),(HIKE/'assets/hike.parquet','cc807d5e31c92df85a46445b28df2b239f7fb33943a35502161af61c1ee8b4d0'),(HIKE/'report.json','5e3cfc6203ab0b245886f89fab2bfd9b6d0758eff1b21e6578cb34f49928590e'),(BASE/'early-lid-sector/report.json','9201d57962ca56aa9d66726a7162960053698780ee71eb5cc303ce4e09822431'),(BASE/'whisper-source/samples/jfk.wav','59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e')):
    assert sha(p)==h,(p.name,'digest mismatch')
prior_lid={r['name']:r for r in json.loads((BASE/'early-lid-sector/report.json').read_text())['rows']}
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
            if a>=lo-1e-6 and b<=hi+1e-6:out.append((a,b))
    return out
samples=[]
def add(name,group,split,pcm):
    assert 0<len(pcm)<=640000 and len(pcm)%2==0
    samples.append(dict(name=name,group=group,split=split,pcm=pcm))
base=json.loads((FLEURS/'baseline.json').read_text())
targets={r['public_clip_id']:r for r in base['rows'] if r['ordinal'] in (6,8)}
with tarfile.open(FLEURS/'assets/test.tar.gz') as f:
    for m in f:
        k=pathlib.PurePosixPath(m.name).name
        if m.isfile() and k in targets:
            wav=f.extractfile(m).read();assert hashlib.sha256(wav).hexdigest()==targets[k]['pcm_sha256']
            add('fleurs-'+str(targets[k]['ordinal']),'ko','fresh',convert(wav))
manifest=json.loads((MULTI/'manifest.json').read_text())
for name in ('wasm','core'):
    m=manifest[name];p=MULTI/'assets'/name
    for fn in ('clip.wav','captions.vtt'):assert sha(p/fn)==m['sha'][fn]
    c=cues(p/'captions.vtt',m['start_s'],m['end_s']);assert c
    chosen=[]
    # Fresh WASM: first whole caption span reaching 10 seconds, max18 seconds.
    # Old Core: exact prior pilot 6–14s rule, diagnostic only.
    minimum,maximum=(10,18) if name=='wasm' else (6,14)
    for cue in c:
        if cue[1]-c[0][0]>maximum:break
        chosen.append(cue)
        if cue[1]-c[0][0]>=minimum:break
    assert chosen and chosen[-1][1]-chosen[0][0]>=minimum
    start=chosen[0][0]-m['start_s'];length=chosen[-1][1]-chosen[0][0]
    add('fosdem-'+name,'en','fresh' if name=='wasm' else 'prior_diagnostic',convert((p/'clip.wav').read_bytes(),start=start,length=length))
add('jfk-bundled','en','fresh',convert((BASE/'whisper-source/samples/jfk.wav').read_bytes()))
import pyarrow.parquet as pq
t=pq.read_table(HIKE/'assets/hike.parquet',columns=['audio']);assert t.num_rows==1121
prior={r['ordinal']:r for r in json.loads((HIKE/'report.json').read_text())['rows']}
for i in (519,522,575,597,510):
    wav=t['audio'][i].as_py()['bytes'];assert hashlib.sha256(wav).hexdigest()==prior[i]['audio_sha256']
    add('hike-'+str(i),'mixed','prior_diagnostic' if i==510 else 'fresh',convert(wav))
del t
assert len(samples)==10
for s in samples:
    if s['split']=='prior_diagnostic':assert hashlib.sha256(s['pcm']).hexdigest()==prior_lid[s['name']]['input_sha256']
samples.sort(key=lambda s:(s['split'],s['name']))
rng=random.Random(20261225)
orig=list(samples)
def lookup(name):return next(s for s in orig if s['name']==name)['pcm']
for name,group in (('fleurs-6','ko'),('fosdem-wasm','en')):
    raw=lookup(name)
    fast=subprocess.run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af','atempo=1.5','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True).stdout
    add(name+'-1.5x',group,'stress',fast)
    add(name+'-short','uncertain','stress',raw[:16000])
    x=array.array('h');x.frombytes(raw)
    rms=math.sqrt(sum(v*v for v in x)/len(x));scale=rms/math.sqrt(1/3)
    mixed=array.array('h',(max(-32768,min(32767,round(v+scale*rng.uniform(-1,1)))) for v in x))
    add(name+'-noise0db',group,'stress',mixed.tobytes())
add('silence','noise','stress',bytes(32000*3))
add('synthetic-white','noise','stress',array.array('h',(rng.randint(-5000,5000) for _ in range(16000*3))).tobytes())
# Equal RMS two-source overlap; no correct single language, classification-only ambiguity control.
a=array.array('h');a.frombytes(lookup('fleurs-6'));b=array.array('h');b.frombytes(lookup('fosdem-wasm'))
n=min(len(a),len(b),16000*8);a=a[:n];b=b[:n]
ra=math.sqrt(sum(v*v for v in a)/n);rb=math.sqrt(sum(v*v for v in b)/n);assert min(ra,rb)>0
mix=array.array('h',(max(-32768,min(32767,round(2000*(u/ra+v/rb)))) for u,v in zip(a,b)))
add('synthetic-overlap-ko-en','ambiguous','stress',mix.tobytes())
assert len(samples)==19
models=BASE/'models';asr=models/'ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb.model';vad=models/'2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987.model'
assert sha(asr)==asr.stem and sha(vad)==vad.stem
p=subprocess.Popen(['timeout','240s',str(HERE/'build/second_prefix'),str(asr),str(vad)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
report={'status':'partial','rows':[]}
def save():(HERE/'report.json').write_text(json.dumps(report,indent=2)+'\n')
def parse(l):
    _,first,end,count,voiced,vad_cost,top,prob,runnerup,decision,lid=l
    return dict(first=int(first),end=int(end),count=int(count),voiced=int(voiced),vad_ms=float(vad_cost),top=top,probability=float(prob),runnerup=float(runnerup),decision=decision,lid_ms=float(lid))
for s in samples:
    pcm=s['pcm'];p.stdin.write(struct.pack('<I',len(pcm)//2)+pcm);p.stdin.flush()
    l=p.stdout.readline().decode().split();assert l and l[0]=='FIRST',('classifier terminated',p.poll())
    first=parse(l);l=p.stdout.readline().decode().split();second=None
    if l[0]=='SECOND':
        second=parse(l);l=p.stdout.readline().decode().split()
    assert l[0]=='RESULT';_,reason,decision,cost,setup=l
    row={k:s[k] for k in ('name','group','split')}
    row.update(input_sha256=hashlib.sha256(pcm).hexdigest(),input_samples=len(pcm)//2,first=first,second=second,reason=reason,final=decision,total_compute_ms=float(cost),setup_ms=float(setup))
    assert second is None or second['first']<0 or second['first']>=first['end']
    if first['decision']!='abstain':assert second is None and decision==first['decision']
    if decision!='abstain' and first['decision']=='abstain':assert second and second['decision']==first['top']==decision and float(cost)<=2700
    report['rows'].append(row);save();print(row,flush=True)
p.stdin.close();assert p.wait(timeout=10)==0
report['status']='complete';save()
