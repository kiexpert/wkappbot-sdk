"""Research-only dictation pipeline v3: structured review packets, never recognition commit."""
import argparse, copy,hashlib,json,sys,tempfile,time,wave
from pathlib import Path
import importlib.util
_DEPENDENCIES=None
_PINNED_SNAPSHOT=None
def configure_dependencies(feature_deps,pilot_deps,routing_deps):
    """Validate exact source-only inputs; execute an isolated byte-identical snapshot."""
    global _DEPENDENCIES,_PINNED_SNAPSHOT,np,SessionRouter,Chunk,State,Search,CompactSearch,pack,encode,Bank,read,write,mix,load,rep,shorthand,hash_file
    roots={k:Path(v).resolve() for k,v in [('feature',feature_deps),('pilot',pilot_deps),('routing',routing_deps)]}
    if _DEPENDENCIES is not None:
        if roots!=_DEPENDENCIES:raise ValueError('dependency roots cannot change in process')
        return
    pins=json.loads(Path(__file__).with_name('dependency-pins.json').read_text())
    verified={}
    for role,root in roots.items():
        expected=set(pins[role]['files'])
        # Source-only dependency trees, not arbitrary Python environments. Extra .py rejected.
        actual={str(f.relative_to(root)) for f in root.rglob('*.py')}
        if actual!=expected:raise ValueError('dependency source inventory mismatch: '+role)
        for rel,digest in pins[role]['files'].items():
            f=(root/rel).resolve()
            if not f.is_relative_to(root) or not f.is_file():raise ValueError('missing pinned dependency: '+role+'/'+rel)
            data=f.read_bytes()
            if hashlib.sha256(data).hexdigest()!=digest:raise ValueError('changed pinned dependency: '+role+'/'+rel)
            verified[(role,rel)]=data
    if any(Path(entry or '.').resolve().is_relative_to(root) for entry in sys.path for root in roots.values()):raise ValueError('dependency root already on Python import path')
    # Third-party imports use the ordinary trusted Python installation BEFORE any local source execution.
    # Caller roots are never inserted into sys.path.
    import numpy as np
    import scipy.fft,scipy.signal
    import concurrent.futures,sqlite3,statistics,base64,array,struct,dataclasses,enum,re,typing
    order=('routing_contract','build_fast','normal_tts','evaluate_holdout','tempo_invariance','pattern_search','compact_token_v2','full_compact_index','double_tempo','quadruple_tempo','noise_robust_token','noise_matched_candidates')
    if any(n in sys.modules for n in order):raise ValueError('pinned dependency module already loaded outside isolated snapshot')
    snapshot=tempfile.TemporaryDirectory(prefix='v3-pinned-source-')
    by_module={}
    for (role,rel),data in verified.items():
        f=Path(snapshot.name)/role/rel;f.parent.mkdir(parents=True,exist_ok=True);f.write_bytes(data);by_module[f.stem]=f.resolve()
    original_path=list(sys.path)
    loaded=[]
    try:
        # Each module is explicitly loaded from its copied verified bytes. Their nested pinned imports
        # resolve via already-loaded modules; restore path even if a legacy module changes it.
        for name in order:
            module=sys.modules.get(name)
            if module is not None:raise ValueError('unexpected preloaded pinned module: '+name)
            spec=importlib.util.spec_from_file_location(name,by_module[name]);module=importlib.util.module_from_spec(spec);sys.modules[name]=module;loaded.append(name)
            try:spec.loader.exec_module(module)
            finally:sys.path[:]=original_path
            if Path(module.__file__).resolve()!=by_module[name]:raise ValueError('unexpected dependency path: '+name)
        from routing_contract import SessionRouter,Chunk,State
        from pattern_search import Search
        from compact_token_v2 import CompactSearch,pack,encode
        from noise_matched_candidates import Bank
        from noise_robust_token import read,write,mix
        from tempo_invariance import load,rep
        from normal_tts import shorthand
        from evaluate_holdout import hash_file
    except BaseException:
        for name in loaded:sys.modules.pop(name,None)
        snapshot.cleanup()
        raise
    finally:sys.path[:]=original_path
    _PINNED_SNAPSHOT=snapshot
    _DEPENDENCIES=roots

def approved_pins():return json.loads(Path(__file__).with_name('approved-reference-pins.json').read_text())
def verified_db_bytes(db):
    data=Path(db).read_bytes()
    if hashlib.sha256(data).hexdigest()!=approved_pins()['reference_db_sha256']:raise ValueError('unapproved research reference DB')
    return data
def verify_bank_asset(kind,path):
    if sha(Path(path))!=approved_pins()['optional_bank_assets_sha256'][kind]:raise ValueError('unapproved research bank asset: '+kind)
def verified_asr_spec(manifest=None):
    pins=approved_pins();spec=pins['asr']
    if manifest is not None:
        data=Path(manifest).read_bytes()
        if hashlib.sha256(data).hexdigest()!=pins['reviewed_asr_manifest_sha256']:raise ValueError('unapproved ASR review manifest')
        supplied=json.loads(data)
        if any(supplied.get(k)!=v for k,v in spec.items()):raise ValueError('ASR reviewed manifest mismatch')
    return spec


V='3.0.0-research'
MODES=('ordinary','whisper','unresolved')
NOISE=('clean_hint','ambient_hint','noise_only_hint','unresolved')
LANG=('ko','en','unresolved')
FIXTURE=('public_human_licensed','synthetic_tts_fixture','existing_pcm_mixture_fixture','public_environment_fixture','unverified_input')
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def inspect_audio(path):
    with wave.open(str(path),'rb') as w:
        if (w.getnchannels(),w.getsampwidth(),w.getframerate()) != (1,2,16000):
            raise ValueError('PCM16 mono 16k required; convert authorized fixture first')
        frames=w.getnframes()
        if frames==0:raise ValueError('empty input; no speech inferred')
        pcm=np.frombuffer(w.readframes(frames),dtype='<i2').astype(np.float32)/32768
        if len(pcm)!=frames:raise ValueError('truncated input')
    return pcm
def old_token(pcm):
    # Preserve the original acoustic shorthand, not literal waveform, no fabricated text.
    return '='+shorthand(np.round(pcm*32768).astype(np.int32).tolist())
def ranks(e,ids,scores,k=5):
    rank_pairs=sorted(zip(ids,scores),key=lambda x:(x[1],int(e.cp[x[0]])))
    edge=float(rank_pairs[min(k,len(rank_pairs))-1][1])
    return [{'text':e.labels[i], 'distance':round(float(s),7),
             'rank_min':1+int(sum(x[1]<s-1e-7 for x in rank_pairs)),
             'rank_max':int(sum(x[1]<=s+1e-7 for x in rank_pairs))}
            for i,s in rank_pairs if s<=edge+1e-7]
class ASRReview:
    def __init__(self,model,manifest=None):
        spec=verified_asr_spec(manifest)
        import sherpa_onnx
        self.model_id=spec['model']
        if sherpa_onnx.__version__ != spec['runtime_version']:raise ValueError('review runtime mismatch')
        files={}
        for k in ('encoder','decoder','joiner'):
            candidates=list(model.glob(k+'*.int8.onnx'))
            if len(candidates)!=1:raise ValueError('ambiguous or missing review model component')
            files[k]=candidates[0]
        files['tokens']=model/'tokens.txt'
        self._snapshot=tempfile.TemporaryDirectory(prefix='v3-reviewed-model-')
        snapshot_files={}
        try:
            for k,p in files.items():
                data=p.read_bytes()
                if hashlib.sha256(data).hexdigest()!=spec['file_hashes'][k]:raise ValueError('review model checksum mismatch')
                dst=Path(self._snapshot.name)/p.name;dst.write_bytes(data);snapshot_files[k]=dst
            self.r=sherpa_onnx.OfflineRecognizer.from_transducer(**{k:str(p) for k,p in snapshot_files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
        except BaseException:
            self._snapshot.cleanup();raise
    def review(self,pcm,language):
        if language!='ko':return {'status':'LANGUAGE_UNVERIFIED','model':self.model_id,'text':None,'accepted':False}
        s=self.r.create_stream();s.accept_waveform(16000,pcm);self.r.decode_stream(s)
        text=s.result.text.strip()
        return {'status':'REVIEW_ONLY' if text else 'EMPTY','model':self.model_id,'text':text or None,'accepted':False}
class Pipeline:
    def __init__(self,db,normal=None,bus=None,fan=None,asr=None,whisper=None):
        if _DEPENDENCIES is None:raise ValueError('configure explicit dependency roots first')
        db_data=verified_db_bytes(db);self.db_hash=hashlib.sha256(db_data).hexdigest()
        with tempfile.TemporaryDirectory(prefix='v3-reviewed-db-') as td:
            pinned_db=Path(td)/'reference.sqlite';pinned_db.write_bytes(db_data);self.engine=Search(pinned_db)
        if len(self.engine.labels)!=approved_pins()['reference_label_count'] or len(set(self.engine.labels))!=len(self.engine.labels) or any(len(s)!=1 or not 44032<=ord(s)<=55203 for s in self.engine.labels):raise ValueError('bad approved reference inventory')
        self.clean=CompactSearch(self.engine);self.asr=asr
        self.bank=None;self.router=SessionRouter('local-review-session');self.counter=0;self.whisper_engine=None;self.whisper_clean=None;self.whisper_bank=None
        self.profile_sha=hashlib.sha256((self.db_hash+V).encode()).hexdigest();self.whisper_profile_sha=None
        if any(x is not None for x in (normal,bus,fan)):
            if not all(x is not None for x in (normal,bus,fan)):raise ValueError('noise bank requires all three fixture sources')
            verify_bank_asset('normal_manifest',normal/'normal.jsonl');verify_bank_asset('bus_pcm',bus);verify_bank_asset('fan_pcm',fan)
            self.bank=self.build_bank(self.engine,dict(load(normal,'normal')),bus,fan)
            self.profile_sha=hashlib.sha256((self.db_hash+sha(normal/'normal.jsonl')+sha(bus)+sha(fan)+V).encode()).hexdigest()
        if whisper is not None:
            verify_bank_asset('whisper_manifest',whisper/'whisper.jsonl')
            sources={}
            for line in (whisper/'whisper.jsonl').read_text().splitlines():
                r=json.loads(line);cp=r['cp'];label=chr(cp);p=whisper/r['wav']
                if label!=r['text'] or r['wav']!=f'audio/{cp}.wav' or label in sources or not r.get('synthetic') or r.get('evidence_kind')!='SYNTHETIC_WHISPER_VARIANT' or r['wav_sha256']!=sha(p):raise ValueError('bad whisper variant provenance')
                sources[label]=p
            if set(sources)!=set(self.engine.labels):raise ValueError('whisper reference inventory mismatch')
            w=copy.copy(self.engine);w.stats=[];w.ref=[];w.w=[]
            feats=[rep(sources[l])[:2] for l in w.labels]
            for i in (0,1):
                x=np.array([f[i] for f in feats],dtype=np.float32);mu=x.mean(axis=(0,1));std=np.maximum(x.std(axis=(0,1)),1e-4)
                w.stats.append((mu,std));w.ref.append(np.ascontiguousarray((x-mu)/std));w.w.append(np.full_like(x,1/(x.shape[1]*x.shape[2])))
            self.whisper_engine=w;self.whisper_clean=CompactSearch(w)
            if bus is not None:self.whisper_bank=self.build_bank(w,sources,bus,fan)
            self.whisper_profile_sha=hashlib.sha256((self.db_hash+sha(whisper/'whisper.jsonl')+(sha(bus)+sha(fan) if bus is not None else '')+V).encode()).hexdigest()
    def build_bank(self,engine,sources,bus,fan):
        if set(sources)!=set(engine.labels):raise ValueError('noise template source inventory mismatch')
        features=[]
        with tempfile.TemporaryDirectory() as td:
            path=Path(td)/'mix.wav'
            for src in (bus,fan):
                n=read(src)
                if len(n)<48000:raise ValueError('noise reference too short')
                for snr in (10,0):
                    q=[]
                    for label in engine.labels:
                        s=read(sources[label]);offset=16000+(ord(label)*7919)%(48000-16000-len(s))
                        x,_,_=mix(s,n,offset,snr);assert offset+len(s)<=48000
                        write(path,x);q.append(rep(path)[:2])
                    features.append([np.stack([x[i] for x in q]) for i in (0,1)])
        return Bank(engine,features)
    def process(self,path,start_ms,mode='unresolved',noise='unresolved',language='unresolved',overlap=False,lane=None,fixture='unverified_input',group_confident=False):
        if mode not in MODES or noise not in NOISE or language not in LANG or fixture not in FIXTURE:raise ValueError('invalid hint enum')
        if not isinstance(start_ms,int) or start_ms<0:raise ValueError('invalid relative start')
        if lane is not None and (type(lane)!=int or not 1<=lane<=16):raise ValueError('lane must be small anonymous session-local index')
        if type(overlap)!=bool or type(group_confident)!=bool:raise ValueError('invalid state hint')
        self.counter+=1; t=time.perf_counter_ns();pcm=inspect_audio(path);ms=(len(pcm)+15)//16
        raw=old_token(pcm)
        state=State.OVERLAP if overlap else State.UNCERTAIN
        if group_confident and lane is not None and not overlap and noise!='noise_only_hint':
            self.router.register(self.router.session,lane);state=State.CONFIDENT
        routed=self.router.ingest(Chunk(self.router.session,str(self.counter),0,start_ms,start_ms+ms,raw,state,lane,False))
        group='unresolved' if routed.review else routed.line
        packet={'schema_version':V,'segment_id':self.counter,'time':{'start_ms':start_ms,'end_ms':start_ms+ms,'basis':'caller_relative_offset','capture_timestamp_verified':False},
                'mode_hint':mode,'language_hint':language,'noise':{'state':noise,'measured_snr_db':None,'source_separation':'not_measured'},
                'overlap':{'state':'hinted_overlap' if overlap else 'unresolved','measured':False},
                'group':{'label':group,'basis':'caller_group_hint_unverified' if group!='unresolved' else 'unresolved','confidence_verified':False,'identity':None},
                'spatial':{'status':'not_measured'},'raw_shorthand':raw,'raw_token_version':'legacy-1','compact_token':None,'compact_token_version':'2','reference_db_sha256':self.db_hash,
                'route':{'input':'offline_fixture_pcm16_mono_16k','device_route':'not_measured'},'evidence':{'input_kind':fixture,'candidate_reference':'SYNTHETIC_WHISPER_VARIANT' if mode=='whisper' and self.whisper_engine is not None else 'SAME_SOURCE_SYNTHETIC_TEMPO','reference_profile_sha256':self.whisper_profile_sha if mode=='whisper' and self.whisper_engine is not None else self.profile_sha,'human_accuracy':'unverified','calibrated_confidence':None},
                'candidate_search':{'status':'NOT_RUN','reason':None,'candidates':[],'score_kind':'uncalibrated_distance','confidence':None},
                'asr_review':{'status':'NOT_RUN','model':None,'text':None,'accepted':False},
                'accepted_text':None,'state':'REVIEW_ONLY','automatic_commit':False}
        if overlap:
            packet['candidate_search']['reason']='overlap_unresolved'
        elif noise=='noise_only_hint':
            packet['candidate_search']['reason']='noise_only_hint_unverified'
        elif language!='ko':
            packet['candidate_search']['reason']='language_unverified'
        elif mode=='whisper' and self.whisper_engine is None:
            packet['candidate_search']['reason']='whisper_domain_not_calibrated'
        elif ms>1500:
            packet['candidate_search']['reason']='outside_isolated_prompt_scope'
        else:
            try:
                engine,bank,clean=(self.whisper_engine,self.whisper_bank,self.whisper_clean) if mode=='whisper' else (self.engine,self.bank,self.clean)
                q=engine.prepare(path);bits=pack(q);tok=encode(bits);packet['compact_token']=tok
                if bank is not None:
                    d,ids,scores=bank.query(q,bits);strategy='SYNTHETIC_WHISPER_NOISE_MATCHED_REVIEW' if mode=='whisper' else 'DOMAIN_BLIND_NOISE_MATCHED_REVIEW'
                else:
                    ids,scores=clean.rerank(q,tok);strategy='SYNTHETIC_WHISPER_REFERENCE_REVIEW' if mode=='whisper' else 'CLEAN_REFERENCE_REVIEW'
                packet['candidate_search'].update(status='REVIEW_ONLY',strategy=strategy,shortlist_examined=len(ids),candidates=ranks(engine,ids,scores))
            except ValueError as ex:packet['candidate_search']['reason']='feature_scope_or_signal_unsupported'
        # All candidates remain unconfirmed. ASR is separate review; never label results as committed speech.
        if self.asr is not None and noise!='noise_only_hint':
            try:packet['asr_review']=self.asr.review(pcm,language)
            except RuntimeError:packet['asr_review']['status']='UNAVAILABLE'
        elif noise=='noise_only_hint':packet['asr_review']['status']='NOISE_HINT_REVIEW_REQUIRED'
        packet['display']=(group if group!='unresolved' else '익명')+' : '+packet['raw_shorthand']
        packet['processing_us']=round((time.perf_counter_ns()-t)/1000,3)
        return packet

def main():
 p=argparse.ArgumentParser()
 for name in ('db','manifest','output','feature-deps','pilot-deps','routing-deps'):p.add_argument('--'+name,type=Path,required=True)
 for name in ('normal','bus','fan','asr-model','asr-spec','whisper'):p.add_argument('--'+name,type=Path)
 a=p.parse_args()
 configure_dependencies(a.feature_deps,a.pilot_deps,a.routing_deps)
 if a.output.exists():raise FileExistsError(a.output)
 if a.asr_spec and not a.asr_model:raise ValueError('ASR spec requires model')
 asr=ASRReview(a.asr_model,a.asr_spec) if a.asr_model else None
 pipeline=Pipeline(a.db,a.normal,a.bus,a.fan,asr,a.whisper)
 rows=json.loads(a.manifest.read_text());out=[]
 for r in rows:
  out.append(pipeline.process(Path(r['path']),r['start_ms'],r.get('mode','unresolved'),r.get('noise','unresolved'),r.get('language','unresolved'),r.get('overlap',False),r.get('lane'),r.get('fixture','unverified_input'),r.get('group_confident',False)))
 pipeline.router.close()
 import jsonschema
 schema=json.loads(Path(__file__).with_name('packet.schema.json').read_text())
 for packet in out:jsonschema.validate(packet,schema)
 with a.output.open('x',encoding='utf8') as f:f.write(json.dumps(out,ensure_ascii=False,indent=2,allow_nan=False)+'\n')
 print('packets',len(out),'accepted',sum(x['accepted_text'] is not None for x in out),'review_only',sum(x['state']=='REVIEW_ONLY' for x in out))
if __name__=='__main__':main()
