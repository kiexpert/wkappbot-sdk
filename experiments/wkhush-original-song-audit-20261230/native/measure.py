#!/usr/bin/env python3
"""Read authorized original asset, run pinned current native tracker, aggregate only."""
import argparse, ast, collections, hashlib, json, math, pathlib, re, statistics, subprocess, time
P=pathlib.Path(__file__).resolve().parent
ASSETS={
 '573109cc5d1adaeb4d5620ffca9214b86c53c05f7ef761894a8991234f59c7f9':971653034,
 '01fa7f1bdae2728c91f9b2053e1bb546495c5f8cc4340d2f8b9b46ecf58eee63':971633554}
CLI_SHA='db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30'
CODEC_SHA='7928f9e9ad785df4458c21cce04ccfdd3201e86aebf066a05f284c8ef395aebc'
def sha(x):return hashlib.sha256(x).hexdigest()
def require(ok,reason):
    if not ok:raise ValueError(reason)
def decode(path,rate,channel):
    chain=[]
    if channel in ('left','right'):chain.append('pan=mono|c0='+('c0' if channel=='left' else 'c1'))
    chain+= {'1':[],'1.5':['atempo=1.5'],'3':['atempo=1.5','atempo=2']}[rate]
    return subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(path),'-af',','.join(chain) or 'anull','-ar','16000','-ac','1','-f','s16le','pipe:1'],timeout=60)
def tracker(cli,pcm,chunk,adapt):
    args=[str(cli),'--shorthand','--jsonl','--phase0','--fingerprints','--stdin','--fast','--chunk',str(chunk)]
    if adapt:args.append('--tempo-adapt')
    t=time.perf_counter();r=subprocess.run(args,input=pcm,capture_output=True,timeout=90,check=True);wall=time.perf_counter()-t
    rows=[json.loads(x) for x in r.stdout.splitlines()]
    require(rows and [x['seq'] for x in rows]==list(range(len(rows))),'sequence gap')
    require(sum(x.get('status')=='ended' for x in rows)==1 and rows[-1].get('status')=='ended','end')
    require(all(math.isfinite(float(x['ts_ms'])) for x in rows),'nonfinite timestamp')
    require(all(rows[i]['ts_ms']<=rows[i+1]['ts_ms'] for i in range(len(rows)-1)),'nonmonotonic row clock')
    text=r.stderr.decode()
    m=re.search(r'rows=(\d+) \(syl=(\d+) rej=(\d+) echo=(\d+) tempo=(\d+) ended=(\d+)\) audio=([0-9.]+)s stop=(\w+)',text)
    require(m is not None,'missing runner summary')
    tot,syl,rej,echo,tempo,ended=map(int,m.groups()[:6])
    require(tot==len(rows) and ended==1 and m.group(8)=='eof','delivery or EOF mismatch')
    duration=len(pcm)/32000
    require(abs(float(m.group(7))-duration)<=.011,'feed duration mismatch')
    phase=re.search(r'onset_fft=(\d+) syllables=(\d+) ratio=([0-9.]+)',text)
    res=re.search(r'candidates=(\d+) rise=(\d+) flux=(\d+) shape=(\d+) strict=(\d+) rhythm=(\d+) peak=(\d+) cap=(\d+)',text)
    require(phase and res,'missing native phase/resonance counts')
    require(int(phase.group(1))==int(phase.group(2))==syl,'onset FFT parity')
    c=collections.Counter(x['kind']+':'+x['status'] for x in rows)
    active=[x for x in rows if x['kind']=='syllable' and x['status']=='active']
    require(len(active)==syl,'active event parity')
    ts=[float(x['t0_ms']) for x in active if x.get('t0_ms') is not None]
    require(len(ts)==syl and all(math.isfinite(i) and 0<=i<=duration*1000+20 for i in ts),'invalid T0 clock')
    occupied=len({int(i/1000) for i in ts if i<duration*1000})
    return dict(chunk=chunk,tempo_adapt=adapt,rows=len(rows),status_counts=dict(c),
        input_samples=len(pcm)//2,input_pcm_sha256=sha(pcm),input_duration_s=duration,feed_duration_reported_s=float(m.group(7)),
        accepts=syl,rejected=rej,echo_suppressed=echo,tempo_hints=tempo,onset_ffts=int(phase.group(1)),
        active_t0_count=len(ts),accepted_event_one_second_bins=occupied,possible_one_second_bins=math.ceil(duration),
        resonance=dict(zip(('spawned','rise','flux','shape','strict','rhythm','peak','cap_evictions'),map(int,res.groups()))),
        ndjson_sha256=sha(r.stdout),wall_s=round(wall,5),rtf=round(wall/duration,6),terminal='eof',delivery_complete=True)
def drum_summary(source,pcm):
    # Exact published definitions, isolated because full module imports unpublished remix_lib.
    import numpy as np
    data=source.read_bytes();require(sha(data)==CODEC_SHA,'codec pin mismatch')
    constants={'SR','HOP','NFFT_FRAME','HANN','FREQ','BANDS'}
    funcs={'band_flux','beat_fingerprint','spectral_band_ratio','fit_grid','detect_drum_hits'}
    tree=ast.parse(data);nodes=[];got=set()
    for n in tree.body:
        if isinstance(n,ast.Assign) and len(n.targets)==1 and isinstance(n.targets[0],ast.Name) and n.targets[0].id in constants:
            nodes.append(n);got.add(n.targets[0].id)
        elif isinstance(n,ast.FunctionDef) and n.name in funcs:
            nodes.append(n);got.add(n.name)
    require(got==constants|funcs,'codec subset not complete')
    ns={'np':np,'math':math};exec(compile(ast.Module(body=nodes,type_ignores=[]),str(source),'exec'),ns)
    x=np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768
    t=time.perf_counter();fp=ns['beat_fingerprint'](x);elapsed=time.perf_counter()-t
    duration=len(x)/16000
    grid=ns['fit_grid'](fp,0,duration)
    hits=ns['detect_drum_hits'](fp,grid,0,duration) if grid else []
    active=int(fp['active'].sum());valid=fp['period']>0
    # No hit times, pitch, melody, chord sequence or note events retained.
    return dict(method='exact published #1503 function subset, not full WSSC1 encoder',frames=len(fp['active']),active_frames=active,
        active_percent=round(active*100/len(fp['active']),3),valid_period_frames=int(valid.sum()),
        estimated_global_bpm=round(grid['bpm'],4) if grid else None,
        active_bpm_median=round(float(np.median(fp['bpm'][fp['active']])),4) if active else None,
        z_median=round(grid['z_median'],4) if grid else None,helper_runtime_s=round(elapsed,5),
        unverified_percussion_candidates={str(i):sum(h['instr']==i for h in hits) for i in range(3)},
        instrument_id_map={'0':'kick-like','1':'snare-like','2':'hi-hat-like'},precision=None,recall=None,
        limitations='single mixed waveform; global fixed-grid inference may be invalid; no independent score/stems')
def main(args):
    require(not args.out.exists(),'new output only')
    path=args.audio.resolve();cli=args.cli.resolve();source=args.codec.resolve()
    asset_sha=sha(path.read_bytes());require(asset_sha in ASSETS,'not either exact authorized original song')
    require(sha(cli.read_bytes())==CLI_SHA,'native binary pin mismatch')
    ffmeta=json.loads(subprocess.check_output(['ffprobe','-v','error','-show_entries','stream=codec_name,sample_rate,channels,duration:format=duration,size','-of','json',str(path)]))
    require(ffmeta['streams'][0]['channels']==2,'expected stereo asset')
    out={'source_sha256':asset_sha,'asset_id':ASSETS[asset_sha],'release_id':503914108,'main_commit':'5d46006561c6bdac54d6a8fd72ecf7647f14a05f',
         'native_sha256':CLI_SHA,'codec_sha256':CODEC_SHA,'metadata':ffmeta,
         'reference_available':False,'lyrics_cer':None,'lyrics_wer':None,'instrument_accuracy':None,'track_identity_accuracy':None,
         'ground_truth_note':'release only mixture MP3 and cover; prior #1503 score benchmark is a different synthetic song',
         'no_raw_export':True,'no_note_or_timing_sequence_export':True,'production':False,'verified_hits':0,'runs':[]}
    duration1=None
    for rate in ('1','1.5','3'):
        pcm=decode(path,rate,'mono')
        if rate=='1':duration1=len(pcm)/32000
        for adapt in (False,True):
            for chunk in (160,511,1600,16000):
                row=tracker(cli,pcm,chunk,adapt);row.update(rate=rate,channel='mono',measured_duration_ratio=duration1/(len(pcm)/32000))
                out['runs'].append(row)
        if rate=='1':out['drum_fingerprint']=drum_summary(source,pcm)
    for channel in ('left','right'):
        pcm=decode(path,'1',channel)
        for chunk in (1600,511):
            r=tracker(cli,pcm,chunk,False);r.update(rate='1',channel=channel,measured_duration_ratio=duration1/(len(pcm)/32000));out['runs'].append(r)
    groups=collections.defaultdict(list)
    for r in out['runs']:groups[(r['rate'],r['channel'],r['tempo_adapt'])].append(r)
    out['chunk_parity']={str(k):len({r['ndjson_sha256'] for r in v})==1 for k,v in groups.items()}
    out['chunk_parity_groups']=len(groups)
    out['all_chunk_parity']=all(out['chunk_parity'].values())
    require(out['all_chunk_parity'],'chunk parity mismatch')
    args.out.write_text(json.dumps(out,indent=2,sort_keys=True)+'\n')
    print(json.dumps({'runs':len(out['runs']),'chunk_parity_groups':len(groups),'all_chunk_parity':out['all_chunk_parity'],'drum':out['drum_fingerprint']}))
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true');p.add_argument('--audio',type=pathlib.Path,default=P/'input.mp3')
    p.add_argument('--cli',type=pathlib.Path,default=P/'wkhush');p.add_argument('--codec',type=pathlib.Path,default=P/'codec_lib.py')
    p.add_argument('--out',type=pathlib.Path,default=P/'aggregate.json')
    a=p.parse_args()
    if a.run:main(a)
    else:p.print_help()
