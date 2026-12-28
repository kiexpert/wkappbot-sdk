"""Exact official host JNI benchmark. Public licensed speech input only, aggregate result only."""
import csv,hashlib,json,pathlib,re,subprocess,tarfile,unicodedata,time
EXPERIMENT=pathlib.Path(__file__).resolve().parent
ROOT=EXPERIMENT.parent
FLEURS=ROOT.parent/'wk-ko-fast-pilot'
FOSDEM=ROOT.parent/'wk-tech-fosdem-pilot'
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
assert sha(FLEURS/'baseline.json')=='717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29'
assert sha(FLEURS/'assets/test.tar.gz')=='3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'
assert sha(FLEURS/'assets/test.tsv')=='cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'
assert sha(FOSDEM/'assets/clip.wav')=='ea97ee38233f911a1a3bf0fa0c214017db26baef2bbaf2fd4faa186c78580415'
assert sha(FOSDEM/'assets/captions.vtt')=='80ac2c1c5846006960bf168edb0990ced0ce69608394f008f4878e61b11c7f65'
baseline=json.loads((FLEURS/'baseline.json').read_text())
targets={r['public_clip_id']:r for r in baseline['rows'] if r['ordinal'] in (2,3)}
refs={r[1]:r[2] for r in csv.reader((FLEURS/'assets/test.tsv').open(),delimiter='\t',quoting=csv.QUOTE_NONE) if r[1] in targets}
clips={}
with tarfile.open(FLEURS/'assets/test.tar.gz') as f:
    for m in f:
        k=pathlib.PurePosixPath(m.name).name
        if m.isfile() and k in refs:
            clips[k]=f.extractfile(m).read()
            assert hashlib.sha256(clips[k]).hexdigest()==targets[k]['pcm_sha256']
assert len(clips)==2
vtt=(FOSDEM/'assets/captions.vtt').read_text()
def sec(s):
    h=s.split(':'); return (float(h[0])*3600 if len(h)==3 else 0)+float(h[-2])*60+float(h[-1])
cues=[]
for block in re.split(r'\r?\n\r?\n',vtt.strip()):
    l=block.splitlines()
    if l and '-->' in l[0]:
        a,b=(sec(x.strip().split()[0]) for x in l[0].split('-->'))
        if a>=17.720-1e-6 and b<=27.400+1e-6:cues.append((a,b,' '.join(l[1:])))
assert len(cues)==2 and cues[0][0]==17.72 and cues[-1][1]==27.4
samples=[('fleurs-'+str(targets[k]['ordinal']),'ko',refs[k],clips[k],None) for k in sorted(clips,key=lambda k: targets[k]['ordinal'])]
samples += [('fosdem-cues-1-2','en',' '.join(c[2] for c in cues),(FOSDEM/'assets/clip.wav').read_bytes(),9.68)]
def convert(wav,rate,length,start=0):
    af= ((f'atrim=start={start}:duration={length},asetpts=PTS-STARTPTS,' if start else f'atrim=duration={length},') if length else '') + (f'atempo={rate}' if rate!=1 else 'anull')
    return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-af',af,'-ac','1','-ar','16000','-f','s16le','pipe:1'],input=wav,capture_output=True,check=True).stdout
assert sha(ROOT/'metrics.json')=='0db85a0e423d2372f4734b64d09aaa56a298f85fc0cc4981f285b49c2e1a8764'
baseline_rows=json.loads((ROOT/'metrics.json').read_text())['rows']
base_by={(r['name'],r['rate']):r for r in baseline_rows}
holdout=[]
for block in re.split(r'\r?\n\r?\n',vtt.strip()):
    l=block.splitlines()
    if l and '-->' in l[0]:
        a,b=(sec(x.strip().split()[0]) for x in l[0].split('-->'))
        if a>=27.400-1e-6 and b<=40.920+1e-6:holdout.append((a,b,' '.join(l[1:])))
assert len(holdout)==4 and holdout[0][0]==27.4 and holdout[-1][1]==40.92
held=('fosdem-holdout-same-talk','en',' '.join(c[2] for c in holdout),(FOSDEM/'assets/clip.wav').read_bytes(),13.52)
cp=f"{ROOT/'classes'}:/tmp/wk-r5-host-cache/kotlin-stdlib-2.0.20.jar"
model_root=ROOT/'models'
rows=[{**r,'mode':'ko','is_prior_baseline':True,'empty_spans':r['spans']-r['endpoints']} for r in baseline_rows]
def write(status):
    (EXPERIMENT/'language-metrics.json').write_text(json.dumps({'status':status,'rows':rows},indent=2)+'\n')
def run(mode,sample,rate,start=0):
    name,metric,reference,wav,length=sample
    pcm=convert(wav,rate,length,start)
    input_hash=hashlib.sha256(pcm).hexdigest()
    if (name,rate) in base_by:assert input_hash==base_by[(name,rate)]['input_sha256']
    lib=ROOT/'build' if mode=='ko' else EXPERIMENT/mode
    try:
        p=subprocess.run(['java',f'-Djava.library.path={lib}','-cp',cp,'kr.kivilab.appbot.ui.HostSpeechBenchmarkKt',str(model_root),metric,reference],input=pcm,capture_output=True,timeout=150)
        if p.returncode:
            rows.append({'name':name,'rate':rate,'mode':mode,'status':'failed','exit':p.returncode});write('partial');return
        line=next(l for l in p.stdout.decode().splitlines() if l.startswith('METRIC '))
        r={k:float(v) if '.' in v else int(v) for k,v in (x.split('=') for x in line.split()[1:])}
        r.update(name=name,rate=rate,mode=mode,is_prior_baseline=False,metric='CER' if metric=='ko' else 'caption_word_edit_ratio',input_sha256=input_hash,rtf=r['host_ms']/1000/(r['input_samples']/16000),empty_spans=r['spans']-r['endpoints'])
        rows.append(r);print(name,rate,mode,r,flush=True)
    except subprocess.TimeoutExpired:
        rows.append({'name':name,'rate':rate,'mode':mode,'status':'timeout'})
    write('partial')
# Predeclared full factorial candidate controls; prioritize English and auto KO observations.
for mode in ('en','auto'):
    for rate in (1,1.5,2):run(mode,samples[-1],rate)
for mode in ('auto','en'):
    for rate in (1,1.5,2):
        for sample in samples[:2]:run(mode,sample,rate)
for mode in ('ko','en','auto'):run(mode,held,1,9.68)
write('complete')
assert len(rows)==30
