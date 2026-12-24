#!/usr/bin/env python3
"""Review-only causal weak speech candidate stages, cached licensed existing material only."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python weak_audio_stages.py --test | --run --fan-assets PATH --road-assets PATH (scratch only; pinned public material)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

import argparse, ctypes as C, hashlib, json, subprocess, time, unittest
import numpy as np
FS,HOP,MAX_STAGE=16000,512,9
MS=HOP*1000/FS
SNR=(-15,-10,-5,0); FLOOR=.12; RECENT=.10
PIN='96ec4d9823e9d0211944172da35f9f29134af990'
MODEL_SHA='2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987'
ASSETS={'fan':{
 'whisper93.wav':'9b39abc5ad31a6c66ccaa53d8f6e9e43872309f948ddc8619b340826061c7bcc',
 'whisper95.wav':'a693eb259a67122c9f9bceeffd818db61cddf4b69eee46079df10d8070040275',
 'fan0.ogg':'58110cf52a407132d732cdb48d6cc99352c2d9128c5d39496b17dc088331020d'},'road':{
 'ko1.wav':'888acbfe76895ac93f6e5cdde286ccbc61ffbb0a15bd728b2082c4a6fb268980',
 'ko3.wav':'16c82976675b35d2bf9bab9484a325bfd9ad14bf667c5c451b6d72872f456b57',
 'car0.wav':'db604b94ad4abfad2b57187c56a64ac175fb31cf323876d2a18d5c14ac8b6eb2',
 'car2.wav':'e7c735b22bdb9c178f17d8ad6e49e4d50ae56072a9adc74f92b8f487f3d99224',
 'car4.wav':'b7238c8413adc7f3cb168471ddb13f33165cfcf3e112a0c82e2ebfdb8cd50a1c',
 'bus3.wav':'19f9807e7827e7d3e508e578d47fef9ed0fc6f176e45028f93b9d11c45128d56',
 'bus4.wav':'1e3dfe585e094f63accac06f4a9e3e43627754004f2546b2b8f70f08fe3fd673',
 'road3.mp3':'cf1a50911e43243b1d264085088577bfba6578279082d0e5d7d6f954c9ca7339'}}

class Params(C.Structure):
    _fields_=[('n_threads',C.c_int),('use_gpu',C.c_bool),('gpu_device',C.c_int)]
class NativeVad:
    def __init__(self,fan):
        model=fan/'vad.bin';root=fan/'whispercpp'
        if hashlib.sha256(model.read_bytes()).hexdigest()!=MODEL_SHA:raise ValueError('model hash')
        if subprocess.check_output(['git','-C',str(root),'rev-parse','HEAD'],text=True).strip()!=PIN:raise ValueError('native source pin')
        self.lib=C.CDLL(str(root/'build/bin/libwhisper.so'));lib=self.lib
        cb=C.CFUNCTYPE(None,C.c_int,C.c_char_p,C.c_void_p);self.mute=cb(lambda *args:None)
        lib.whisper_log_set.argtypes=[cb,C.c_void_p];lib.whisper_log_set(self.mute,None)
        lib.whisper_vad_init_from_file_with_params.argtypes=[C.c_char_p,Params];lib.whisper_vad_init_from_file_with_params.restype=C.c_void_p
        lib.whisper_vad_reset_state.argtypes=[C.c_void_p];lib.whisper_vad_free.argtypes=[C.c_void_p]
        lib.whisper_vad_detect_speech_no_reset.argtypes=[C.c_void_p,C.POINTER(C.c_float),C.c_int];lib.whisper_vad_detect_speech_no_reset.restype=C.c_bool
        lib.whisper_vad_n_probs.argtypes=[C.c_void_p];lib.whisper_vad_n_probs.restype=C.c_int
        lib.whisper_vad_probs.argtypes=[C.c_void_p];lib.whisper_vad_probs.restype=C.POINTER(C.c_float)
        self.ctx=lib.whisper_vad_init_from_file_with_params(str(model).encode(),Params(1,False,0))
        if not self.ctx:raise RuntimeError('VAD init')
    def probabilities(self,x):
        self.lib.whisper_vad_reset_state(self.ctx);q=np.pad(quant(x),(0,(-len(x))%HOP));result=[]
        for i in range(0,len(q),HOP):
            chunk=np.ascontiguousarray(q[i:i+HOP],np.float32)
            if not self.lib.whisper_vad_detect_speech_no_reset(self.ctx,chunk.ctypes.data_as(C.POINTER(C.c_float)),HOP):raise RuntimeError('VAD failure')
            if self.lib.whisper_vad_n_probs(self.ctx)!=1:raise RuntimeError('unexpected probability count')
            result.append(float(self.lib.whisper_vad_probs(self.ctx)[0]))
        return np.asarray(result)
    def close(self):self.lib.whisper_vad_free(self.ctx)
def pcm(path,start=0,duration=None):
    cmd=['ffmpeg','-v','error','-ss',str(start),'-i',str(path)]
    if duration is not None:cmd+=['-t',str(duration)]
    b=subprocess.check_output(cmd+['-ac','1','-ar',str(FS),'-f','s16le','-'])
    if len(b)<HOP*2 or len(b)>FS*120*2:raise ValueError('fixture duration')
    return np.frombuffer(b,'<i2').astype(np.float32)/32768
def quant(x):return (np.clip(x*32768,-32768,32767).round().astype(np.int16).astype(np.float32)/32768)
def normalize(x,level=.032):return np.asarray(x,np.float32)*(level/(np.sqrt(np.mean(x*x))+1e-12))
def peak_safe(x):return x*min(1.,.98/(float(np.max(np.abs(x)))+1e-12))
def loop(x,n,fade=800):
    if len(x)<=2*fade:raise ValueError('noise clip too short')
    y=x.copy();w=np.linspace(0,1,fade,endpoint=False,dtype=np.float32)
    while len(y)<n:y=np.concatenate([y[:-fade],y[-fade:]*(1-w)+x[:fade]*w,x[fade:]])
    return y[:n]
def thresholds(calibration):
    # Calibration noise only; fixed predeclared floors, no probability independence claim.
    result=[.5]
    for k in range(2,MAX_STAGE+1):
        scores=np.concatenate([np.convolve(p,np.ones(k)/k,'valid') for p in calibration if len(p)>=k])
        result.append(float(max(FLOOR,np.quantile(scores,.995)+.02)))
    return np.asarray(result)
def candidates(p,theta,mode='adaptive'):
    """At i only observations <=i, later stages review candidates; not calibrated probabilities."""
    p=np.asarray(p,float);theta=np.asarray(theta,float)
    if p.ndim!=1 or theta.shape!=(MAX_STAGE,) or not np.isfinite(p).all() or np.any((p<0)|(p>1)) or not np.isfinite(theta).all():raise ValueError('invalid probabilities/thresholds')
    if mode not in ('adaptive','long9','baseline'):raise ValueError(mode)
    out=np.zeros(len(p),np.int8)
    for i,v in enumerate(p):
        if v>=.5:out[i]=1;continue
        if mode=='baseline' or i<1 or v<RECENT or p[i-1]<RECENT:continue
        stages=range(2,min(MAX_STAGE,i+1)+1) if mode=='adaptive' else ([9] if i>=8 else [])
        for k in stages:
            win=p[i-k+1:i+1]
            if np.mean(win)>=theta[k-1] and np.count_nonzero(win>=RECENT)>=int(np.ceil(2*k/3)):
                out[i]=k;break
    return out
def periods(flags):
    edges=np.diff(np.r_[False,flags,False].astype(np.int8)); starts=np.flatnonzero(edges==1);ends=np.flatnonzero(edges==-1)
    return [(int(a),int(b)) for a,b in zip(starts,ends) if b-a>=3]
def metrics(codes,start,stop):
    # Inserted whole-clip span includes pauses; not labeled phonetic speech or ASR truth.
    center=np.arange(len(codes))*HOP+HOP/2;inside=(center>=start)&(center<stop);positive=codes>0
    ip=periods(positive&inside);op=periods(positive&~inside);ap=periods(positive)
    return dict(inside_frames=int(inside.sum()),inside_candidates=int((positive&inside).sum()),
      outside_frames=int((~inside).sum()),outside_candidates=int((positive&~inside).sum()),
      sustained_inside=bool(ip),first_sustained_ms=None if not ip else float((ip[0][0]+3)*MS-start*1000/FS),
      inside_episodes=len(ip),outside_episodes=len(op),outside_episode_ms=float(sum(b-a for a,b in op)*MS),
      all_candidates=int(positive.sum()),sustained_any=bool(ap),stage_histogram=np.bincount(codes,minlength=MAX_STAGE+1).tolist())
def paths(vad,x,theta,start,stop,timing):
    t=time.perf_counter();p=vad.probabilities(x);timing['native_s']+=time.perf_counter()-t
    timing['frames']+=len(p);out={}
    for name,mode in [('baseline','baseline'),('adaptive','adaptive'),('long9','long9')]:
        t=time.perf_counter();a=candidates(p,theta,mode);timing[name+'_s']+=time.perf_counter()-t
        out[name]=metrics(a,start,stop)
    return out
def aggregate(group):
    result={}
    for name,items in group.items():
        methods={}
        for method in ('baseline','adaptive','long9'):
            a=[r[method] for r in items];b=[r['baseline'] for r in items]
            inside=sum(v['inside_frames'] for v in a);out=sum(v['outside_frames'] for v in a)
            dif=[v['inside_candidates']-z['inside_candidates'] for v,z in zip(a,b)]
            paired=[v['first_sustained_ms']-z['first_sustained_ms'] for v,z in zip(a,b) if v['sustained_inside'] and z['sustained_inside']]
            methods[method]=dict(inside_candidate_pct=round(100*sum(v['inside_candidates'] for v in a)/max(1,inside),3),
              outside_candidates=sum(v['outside_candidates'] for v in a),outside_frames=out,
              outside_candidate_pct=round(100*sum(v['outside_candidates'] for v in a)/max(1,out),3),
              outside_candidate_ms=sum(v['outside_candidates'] for v in a)*MS,
              outside_episodes=sum(v['outside_episodes'] for v in a),outside_episode_ms=sum(v['outside_episode_ms'] for v in a),
              sustained_inside=sum(v['sustained_inside'] for v in a),sustained_any=sum(v['sustained_any'] for v in a),
              clips_inside_candidates_increased=sum(x>0 for x in dif),clips_inside_candidates_decreased=sum(x<0 for x in dif),
              paired_first_sustained_delta_median_ms=None if not paired else float(np.median(paired)),
              stage_histogram=np.sum([v['stage_histogram'] for v in a],axis=0).tolist())
        result[name]=dict(cases=len(items),methods=methods)
    return result

def run(fan,road):
    roots={'fan':fan,'road':road}
    for root,files in ASSETS.items():
        for name,sha in files.items():
            if hashlib.sha256((roots[root]/name).read_bytes()).hexdigest()!=sha:raise ValueError('asset hash: '+name)
    vad=NativeVad(fan);timing=dict(native_s=0.,baseline_s=0.,adaptive_s=0.,long9_s=0.,frames=0)
    try:
        calibration=[]
        for name in ('car0.wav','car2.wav','car4.wav'):
            x=pcm(road/name)
            for snr in SNR:calibration.append(vad.probabilities(peak_safe(normalize(x)*10**(-snr/20))))
        theta=thresholds(calibration)
        # Separate offsets from the quick exploratory probability sanity check: late fan, bus3/4, road40–62s.
        noises={'fan_late_segment':pcm(fan/'fan0.ogg',8.),
                'bus_later_segments':np.concatenate([pcm(road/n) for n in ('bus3.wav','bus4.wav')]),
                'wet_road_offset40':pcm(road/'road3.mp3',40.,22.)}
        speeches={n:pcm(root/n) for root,names in ((fan,('whisper93.wav','whisper95.wav')),(road,('ko1.wav','ko3.wav'))) for n in names}
        rows=[];controls=[];start=2*FS;maxlen=max(len(v) for v in speeches.values())+start+FS
        for name,noise in noises.items():
            for snr in SNR:
                pure=peak_safe(normalize(loop(noise,maxlen))*10**(-snr/20))
                controls.append({'noise':name,'snr_level':snr,**paths(vad,pure,theta,0,0,timing)})
                for clip,raw in speeches.items():
                    sp=normalize(raw);stop=start+len(sp);clean=np.pad(sp,(start,FS));n=loop(noise,len(clean))
                    # Fixture SNR normalization sees known target span; detector sees mixed samples only.
                    n=n*(.032/(np.sqrt(np.mean(n[start:stop]**2))+1e-12))*10**(-snr/20)
                    mix=peak_safe(clean+n)
                    rows.append({'noise':name,'clip':clip,'snr_db':snr,**paths(vad,mix,theta,start,stop,timing)})
        clean_controls=[]
        for clip,raw in speeches.items():
            sp=normalize(raw);stop=start+len(sp);clean=np.pad(sp,(start,FS))
            clean_controls.append({'clip':clip,**paths(vad,clean,theta,start,stop,timing)})
        group={'all':rows,**{f'snr_{n}':[r for r in rows if r['snr_db']==n] for n in SNR},
               'whisper':[r for r in rows if r['clip'].startswith('whisper')],
               'normal_korean':[r for r in rows if r['clip'].startswith('ko')],
               **{n:[r for r in rows if r['noise']==n] for n in noises}}
        summary={'model_sha256':MODEL_SHA,'native_source_pin':PIN,
            'local_native_library_sha256':hashlib.sha256((fan/'whispercpp/build/bin/libwhisper.so').read_bytes()).hexdigest(),'asset_hashes':ASSETS,
            'hop_ms':MS,'max_support_ms':MAX_STAGE*MS,'thresholds':theta.tolist(),'calibration_cases':len(calibration),
            'mix_results':aggregate(group),'noise_only':aggregate({'all':controls,**{n:[r for r in controls if r['noise']==n] for n in noises}}),
            'clean':aggregate({'all':clean_controls}),
            'note':'Broad inserted clip span includes pauses; review-candidate flags, not speech truth or ASR. No-added-target noise may contain incidental speech.'}
        # Compact typed numeric per-condition rows, shared schema to avoid repeating field names.
        methods=('baseline','adaptive','long9');fields=list(rows[0]['baseline'].keys())
        summary['per_case_schema']={'method_order':list(methods),'metric_order':fields}
        def compact(records,metadata):
            return [{**{k:r[k] for k in metadata},'metrics':[[r[m][f] for f in fields] for m in methods]} for r in records]
        summary['rows']=compact(rows,['noise','clip','snr_db'])
        summary['controls']=compact(controls,['noise','snr_level'])
        summary['clean_rows']=compact(clean_controls,['clip'])
        return summary,timing
    finally:vad.close()

class Tests(unittest.TestCase):
    theta=np.array([.5]+[.12]*8)
    def test_preserve_baseline_and_cap(self):
        p=np.array([.01,.6,.12,.13,.49,.11,.12,.05,.82]*4);a=candidates(p,self.theta)
        self.assertTrue(np.all(a[p>=.5]==1));self.assertLessEqual(int(a.max()),9)
    def test_weak_stable_and_isolated_abstention(self):
        a=candidates([.01,.19,.01,.12,.14,.01],self.theta)
        self.assertEqual(a[1],0);self.assertEqual(a[4],2);self.assertEqual(a[5],0)
    def test_prefix_invariance(self):
        rng=np.random.default_rng(4);p=rng.random(80)*.55;a=candidates(p,self.theta)
        for n in range(1,len(p)):np.testing.assert_array_equal(a[:n],candidates(p[:n],self.theta))
    def test_long_only_when_nine_available(self):
        a=candidates([.14]*12,self.theta,'long9');self.assertEqual(a[:8].sum(),0);self.assertTrue(np.all(a[8:]==9))
    def test_noise_thresholds_calibration_only(self):
        t=thresholds([np.full(20,.01)]);np.testing.assert_array_equal(t,self.theta)
    def test_invalid_probability(self):
        with self.assertRaises(ValueError):candidates([float('nan')],self.theta)
    def test_sustained_episode_timestamp_and_outside_duration(self):
        m=metrics(np.array([0,1,2,2,0,1,1,1]),512,4*512)
        self.assertEqual(m['first_sustained_ms'],96.);self.assertEqual(m['outside_episodes'],1);self.assertEqual(m['outside_episode_ms'],96.)

if __name__=='__main__':
    if sys.argv[1:]==['--test']:unittest.main(argv=[sys.argv[0]])
    elif '--run' in sys.argv[1:]:
        parser=argparse.ArgumentParser();parser.add_argument('--run',action='store_true',required=True);parser.add_argument('--fan-assets',type=Path,required=True);parser.add_argument('--road-assets',type=Path,required=True);args=parser.parse_args()
        summary,timing=run(args.fan_assets.resolve(),args.road_assets.resolve());Path('weak_audio_stages_aggregate.json').write_text(json.dumps(summary,separators=(',',':'))+'\n')
        print(json.dumps({k:v for k,v in summary.items() if k not in ('rows','controls','clean_rows')},indent=2));print('host timing only',timing)
    else:raise SystemExit(2)
