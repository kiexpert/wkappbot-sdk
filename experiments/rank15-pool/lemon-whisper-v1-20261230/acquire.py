"""Bounded, previously studied author-labelled whisper sources; rate variants only."""
import argparse
import csv,hashlib,io,json,pathlib,subprocess,time,urllib.request,urllib.error,wave
def main_guard():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run',action='store_true',help='explicitly acquire the bounded pinned source batch')
    args=parser.parse_args()
    if not args.run:
        parser.print_help();raise SystemExit(0)
    if not pathlib.Path('metadata.csv').is_file():
        parser.error('--run requires pinned metadata.csv in the working directory')


if __name__=='__main__':
    main_guard()
else:
    raise RuntimeError('run this acquisition script explicitly via --run')

import rank15_core as core
H=lambda x:hashlib.sha256(x).hexdigest()
P=pathlib.Path
revision='1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
base='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr/resolve/'+revision+'/data/'
metadata=P('metadata.csv').read_bytes();assert H(metadata)=='0412d8c57f46e834c3ab83895a9c26c101e1fb2ec51cb9ce426b7cc1d2672488'
assert H(P('rank15_core.py').read_bytes())=='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'
rows=[r for r in csv.DictReader(io.StringIO(metadata.decode())) if r['set']=='en-dictation-whisper' and r['condition']=='whispered']
assert len(rows)==16
chosen=sorted(rows,key=lambda r:(float(r['duration_s']),r['file_name']))[:4]
rates={1:'',1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
design=dict(dataset='hey-lemon/streaming-dictation-asr',revision=revision,license='CC BY 4.0',
 attribution='Harras Mansoor, Muhammad Wisal, Hassan Bhatti, Masood Shakir (2026), Beyond Word Error Rate: A Failure Taxonomy of Streaming Dictation ASR; Hey Lemon Computing',
 source_card='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr',
 metadata_sha=H(metadata),extractor_sha=H(P('rank15_core.py').read_bytes()),total_whisper_count=16,source_group='Hey-Lemon author-team single consenting study speaker',
 selection='four shortest metadata whisper recordings; all previously studied source population, not independent',
 chosen=[dict(file=r['file_name'],duration_s=float(r['duration_s'])) for r in chosen],rates=rates,raw_retained=False,script_retained=False)
P('design.json').write_text(json.dumps(design,sort_keys=True,indent=2)+'\n')
sources=[];observations=[];seen_pcm=set();seen_rank=set();status='complete'
for r in chosen:
    name=r['file_name']
    try:
        with urllib.request.urlopen(base+name,timeout=60) as response:
            raw=response.read(3_000_001)
            assert len(raw)<3_000_001 and response.status==200
    except urllib.error.HTTPError as e:
        status=f'HTTP {e.code}; retry-after {e.headers.get("Retry-After")}'
        print(status,flush=True);break
    except Exception as e:
        status=type(e).__name__;print(status,flush=True);break
    try:
        with wave.open(io.BytesIO(raw),'rb') as w:
            assert w.getnchannels()==1 and w.getframerate()==16000 and w.getsampwidth()==2
            pcm=w.readframes(w.getnframes());n=len(pcm)//2
        assert abs(n/16000-float(r['duration_s']))<.05
        src=dict(file=name,source_sha=H(raw),source_pcm_sha=H(pcm),samples=n,duration_s=n/16000,
                 source_group=design['source_group'],mode='SOURCE_LABELLED_HUMAN_WHISPER',noise='UNMEASURED',
                 source_role='HISTORICAL_RESEARCH_ARCHIVE_ONLY',label_hint=None,confirmed_hits=0,autoaccept=False)
        sources.append(src)
        for rate,recipe in rates.items():
            y=pcm if rate==1 else subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1'],input=pcm,stdout=subprocess.PIPE,check=True).stdout
            codes=core.sketch(y);blob=core.pack_codes(codes);ph=H(y);rh=H(blob)
            valid=core.valid_sequence(codes);distinct=ph not in seen_pcm and rh not in seen_rank
            if valid and distinct:seen_pcm.add(ph);seen_rank.add(rh)
            observations.append(dict(source_sha=src['source_sha'],parent_pcm_sha=src['source_pcm_sha'],source_file=name,
              rate=rate,recipe=recipe,samples=len(y)//2,actual_rate=n/(len(y)//2),pcm_sha=ph,rank_sha=rh,codes=codes,
              valid=valid,distinct_in_batch=distinct,dependent_variant=rate!=1,role='HISTORICAL_ARCHIVE_ONLY',
              mode=src['mode'],scope='WHOLE_UTTERANCE_UNALIGNED',label=None,confirmed_hits=0,autoaccept=False,standard=False,
              training_eligible=False,independent_new_speaker=False))
            del y
        print(name,'4 rates',flush=True)
    finally:
        del raw,pcm
    P('candidate-checkpoint.json').write_text(json.dumps(dict(design_sha=H(P('design.json').read_bytes()),sources=sources,candidates=observations),sort_keys=True)+'\n')
    time.sleep(3)
valid=[q for q in observations if q['valid'] and q['distinct_in_batch']]
result=dict(design_sha=H(P('design.json').read_bytes()),sources=sources,candidates=observations,
 status=status,actual_sources=len(sources),valid_distinct=len(valid),dependent_valid=sum(q['dependent_variant'] for q in valid),
 rank_codes=sum(len(q['codes']) for q in valid),new_independent_sources=0,new_independent_speakers=0,
 prior_pool_overlap='UNKNOWN_REVIEW_COPY_RESET',verified_hits=0,lexical_accuracy=None,no_raw=True)
P('actual-receipt.json').write_text(json.dumps(result,sort_keys=True)+'\n')
P('summary.json').write_text(json.dumps({k:v for k,v in result.items() if k not in ('sources','candidates')},sort_keys=True,indent=2)+'\n')
P('metadata.csv').unlink()
print(P('summary.json').read_text(),flush=True)
