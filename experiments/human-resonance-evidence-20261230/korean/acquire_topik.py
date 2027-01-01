"""One CC BY3 actual Korean speech source, exact Rank15 and native acoustic evidence."""
from pathlib import Path
import argparse,collections,hashlib,json,subprocess,urllib.request,urllib.error
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
SOURCE_SHA='be527ea7c25702f67899383d809fdef56a89ca23da275d563dd0fc95e0ea033a'
CORE_SHA='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'
DESIGN_SHA='6ecda13b595c4c789cb146bb0a7787d70218949d375e8da16afeb7b92a7ba49e'
CLI_SHA='db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30'
CAPI_SHA='b6c3039315486398874717e6c8baeb9ee9884641617bf5ee321ca7720d9af700'
UA='WkHush-public-speech-acquisition/1.0 (bounded CC BY3 pronunciation research)'
def check(ok,msg):
    if not ok:raise ValueError(msg)
def execute(cmd,pcm):
    return subprocess.run(cmd,input=pcm,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=40)
def main(cli,capi):
    result=D/'actual-receipt.json';check(not result.exists(),'new receipt only; no reacquisition')
    source_bytes=(D/'topik-source.json').read_bytes();s=json.loads(source_bytes)
    check(H(source_bytes)==SOURCE_SHA and H((D/'rank15_core.py').read_bytes())==CORE_SHA and H((D/'physical-design.json').read_bytes())==DESIGN_SHA,'input pin mismatch')
    check(H(cli.read_bytes())==CLI_SHA and H(capi.read_bytes())==CAPI_SHA,'native binary SHA mismatch')
    import rank15_core as core
    import frame_sidecar as side
    # Durable source-only checkpoint before touching the provider.
    result.write_text(json.dumps(dict(status='ACQUISITION_ATTEMPT_STARTED',actual_sources=0),indent=2)+'\n')
    try:
        with urllib.request.urlopen(urllib.request.Request(s['audio_url'],headers={'User-Agent':UA}),timeout=45) as z:raw=z.read(s['bytes']+1)
    except urllib.error.HTTPError as e:
        result.write_text(json.dumps(dict(status='STOP_HTTP',http_status=e.code,retry_after=e.headers.get('Retry-After'),actual_sources=0),indent=2)+'\n');return
    check(raw.startswith(b'OggS') and len(raw)==s['bytes'] and hashlib.sha1(raw).hexdigest()==s['source_sha1'],'exact source SHA1 mismatch')
    sh=H(raw);check(sh not in s['prior_source_sha_deny'],'prior exact source hash duplicate')
    pcm=execute(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'],raw).stdout
    del raw
    check(1024<=len(pcm)<=16000*2*10,'unexpected decoded duration')
    # Only one source; subsequent variants dependent. Persist immediately before native diagnostics.
    observations=[]
    source={k:v for k,v in s.items() if k!='prior_source_sha_deny'};source['source_sha256']=sh
    source['original_pcm_sha256']=H(pcm);source['original_samples']=len(pcm)//2
    def checkpoint(status):
        r=dict(status=status,source=source,actual_sources=1,source_novel_against_prior87_10=True,
         full_current_pool_overlap='not checked; review-only diagnostics',native_cli_sha=CLI_SHA,native_candidate_sha=CAPI_SHA,
         physical_design_sha=DESIGN_SHA,observations=observations,actual_observations=len(observations),
         rank_codes=sum(len(x['frame_sidecar']['codes']) for x in observations),confirmed_hits=0,bit15_assigned=False,
         no_raw=True,lexical_accuracy=None,source_independent_speakers=0)
        tmp=result.with_suffix('.tmp');tmp.write_text(json.dumps(r,ensure_ascii=False,sort_keys=True)+'\n');tmp.replace(result)
        return r
    checkpoint('SOURCE_DECODED')
    for rate,recipe in [(1,None),(1.5,'atempo=1.5'),(2,'atempo=2'),(3,'atempo=1.5,atempo=2')]:
        q=pcm if recipe is None else execute(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1'],pcm).stdout
        frame=side.analyze(q,core)
        record=dict(rate=rate,recipe=recipe,pcm_sha256=H(q),actual_rate=len(pcm)/len(q),
                       frame_sidecar=frame,native_events=[],native_candidates=[],event_alignment=[],
                       confirmed_hits=0,lexical_label=None,standard=False,autoaccept=False,training_eligible=False,
                       dependent_variant=rate!=1,native_status='PENDING')
        observations.append(record);checkpoint('PHYSICAL_FRAMES_COMPLETE_NATIVE_PENDING')
        try:
            native=execute([str(cli.resolve()),'--shorthand','--jsonl','--phase0','--fingerprints','--stdin','--fast'],q)
            ev=[json.loads(z) for z in native.stdout.splitlines() if z.strip()]
            # Verified exact CLI source wk_shorthand_pipe.cpp: kind syllable, status ended.
            check(bool(ev) and ev[-1].get('kind')=='syllable' and ev[-1].get('status')=='ended','incomplete native event stream')
            record['native_events']=ev;record['native_stderr']=native.stderr.decode(errors='replace')[:2000]
            cand=execute([str(capi.resolve())],q);candidates=[json.loads(z) for z in cand.stdout.splitlines() if z.strip()]
            check(all(isinstance(z,list) and len(z)==5 for z in candidates),'candidate schema')
            record['native_candidates']=candidates;record['candidate_summary']=cand.stderr.decode(errors='replace')[:2000]
            for e in ev:
                t=e.get('t0_ms')
                if isinstance(t,(int,float)) and t>=0 and e.get('kind')=='syllable' and e.get('status')=='active':
                    sample=round(t*16)
                    matched=[i for i,f in enumerate(frame['frames']) if f['start_sample']<=sample<f['end_sample_exclusive']]
                    record['event_alignment'].append(dict(native_kind=e['kind'],t0_ms=t,sample=sample,
                       retained_rank15_indices=matched,semantics='event timestamp overlap only, no bit15 assignment'))
            record['native_status']='COMPLETE'
        except (ValueError,subprocess.SubprocessError) as err:
            record['native_status']='DIAGNOSTIC_ERROR';record['native_error']=str(err)[:150]
        checkpoint('OBSERVATIONS_IN_PROGRESS')
        print('actual',rate,len(frame['codes']),len(record['native_events']),len(record['native_candidates']),record['native_status'],flush=True)
        del q
    del pcm
    r=checkpoint('complete' if all(o['native_status']=='COMPLETE' for o in observations) else 'PHYSICAL_COMPLETE_NATIVE_PARTIAL')
    aggregate=dict(actual_sources=1,actual_observations=len(observations),rank_codes=r['rank_codes'],source_seconds=source['original_samples']/16000,
       per_rate=[dict(rate=o['rate'],codes=len(o['frame_sidecar']['codes']),events=dict(collections.Counter(e.get('kind') for e in o['native_events'])),
         candidate_records=len(o['native_candidates']),transition_proxies=dict(collections.Counter(f['transition_proxy'] for f in o['frame_sidecar']['frames'])),
         all_band_down=sum(f['all_band_down'] is True for f in o['frame_sidecar']['frames']),event_timestamp_overlaps=len(o['event_alignment'])) for o in observations],
       receipt_sha=H(result.read_bytes()),confirmed_hits=0,bit15_assigned=False)
    (D/'aggregate.json').write_text(json.dumps(aggregate,indent=2)+'\n');print(json.dumps(aggregate),flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');p.add_argument('--cli',type=Path);p.add_argument('--capi',type=Path);a=p.parse_args()
    if not a.run:p.print_help()
    elif not a.cli or not a.capi:p.error('--run requires exact native CLI and candidate reader')
    else:main(a.cli,a.capi)
