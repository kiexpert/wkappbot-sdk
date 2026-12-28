"""Pitch-preserving speed stress on eight fixed FLEURS ordinary speech recordings."""
import argparse,csv,hashlib,io,json,pathlib,statistics,subprocess,tarfile,time
from evaluate import (DATA_REV,MODEL_REV,ARCHIVE_HASH,EXPECTED_TSV,EXPECTED_MODEL,choose,sha,norm,ed,decode,write_atomic)
BASE_HASH='717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29'
RATES=(1.5,2.0)
def atempo(pcm,rate):
    assert rate in (0.5,1.5,2.0)
    return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-af',f'atempo={rate}','-ar','16000','-ac','1','-c:a','pcm_f32le','-f','wav','pipe:1'],input=pcm,capture_output=True,check=True).stdout
def duration(pcm):
    import av
    with av.open(io.BytesIO(pcm)) as c:
        s=c.streams.audio[0]
        assert s.codec_context.sample_rate==16000 and s.codec_context.channels==1
        return sum(f.samples for f in c.decode(s))/16000
def measured(model,pcm,beam,ref,input_seconds,transform_s):
    h,m=decode(model,pcm,beam)
    m.update(hyp_chars=len(h),errors=ed(ref,h),empty=not h,
             decode_rtf=round(m['latency_s']/input_seconds,6),
             total_rtf=round((m['latency_s']+transform_s)/input_seconds,6))
    return h,m
def aggregate(rows,rate,key):
    rs=[r for r in rows if r['rate']==rate]
    v=[r[key] for r in rs];n=sum(r['ref_chars'] for r in rs)
    return {'n':len(rs),'ref_chars':n,'errors':sum(x['errors'] for x in v),'cer':sum(x['errors'] for x in v)/n,'empty':sum(x['empty'] for x in v),
            'median_decode_s':statistics.median(x['latency_s'] for x in v),'median_decode_rtf':statistics.median(x['decode_rtf'] for x in v),
            'median_total_rtf':statistics.median(x['total_rtf'] for x in v)}
def main():
    from faster_whisper import WhisperModel
    import importlib.metadata as md
    a=argparse.ArgumentParser();a.add_argument('--assets',type=pathlib.Path,default=pathlib.Path('assets'));a.add_argument('--baseline',type=pathlib.Path,default=pathlib.Path('report.json'));a.add_argument('--output',type=pathlib.Path,default=pathlib.Path('fast-report.json'));args=a.parse_args()
    if args.output.exists():raise FileExistsError(args.output)
    d=args.assets;archive=d/'test.tar.gz';assert sha(archive)==ARCHIVE_HASH and sha(d/'test.tsv')==EXPECTED_TSV
    assert {p.name:sha(p) for p in (d/'model').iterdir() if p.is_file()}==EXPECTED_MODEL and sha(args.baseline)==BASE_HASH
    base=json.loads(args.baseline.read_text());rows=list(csv.reader((d/'test.tsv').open(encoding='utf-8'),delimiter='\t',quoting=csv.QUOTE_NONE));assert len(rows)==382 and all(len(r)==7 for r in rows)
    selected=choose(rows);targets={r[1]:r for r in selected};clips={}
    with tarfile.open(archive,'r:gz') as tf:
        for m in tf:
            name=pathlib.PurePosixPath(m.name).name
            if m.isfile() and name in targets:
                assert name not in clips;clips[name]=tf.extractfile(m).read()
    assert len(clips)==8
    assert [r[1] for r in selected]==[r['public_clip_id'] for r in base['rows']]
    assert all(hashlib.sha256(clips[r['public_clip_id']]).hexdigest()==r['pcm_sha256'] for r in base['rows'])
    st=time.perf_counter();model=WhisperModel(str(d/'model'),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True);setup=time.perf_counter()-st
    report={'status':'partial','dataset_revision':DATA_REV,'dataset_license':'CC BY 4.0','data_archive_sha256':ARCHIVE_HASH,'tsv_sha256':EXPECTED_TSV,'model_revision':MODEL_REV,'model_license':'MIT','model_sha256':EXPECTED_MODEL,'baseline_sha256':BASE_HASH,'setup_s':round(setup,4),'runtime':{x:md.version(x) for x in ['faster-whisper','ctranslate2','av','numpy']},'ffmpeg_version':subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0],'device':'CPU int8 threads=4, host only','scope':'same 8 ordinary read-speech recordings, speed edited; no noise, whisper or independent speakers claimed','rows':[]}
    for rate in RATES:
        for i,row in enumerate(selected):
            pcm=clips[row[1]]; ref=norm(row[2]); original_s=duration(pcm); assert len(ref)==base['rows'][i]['ref_chars']
            st=time.perf_counter(); edited=atempo(pcm,rate); transform_s=time.perf_counter()-st
            seconds=duration(edited); assert abs(seconds-original_s/rate)<0.25
            h1,m1=measured(model,edited,1,ref,seconds,transform_s); h5,m5=measured(model,edited,5,ref,seconds,transform_s)
            rr={'ordinal':i+1,'public_clip_id':row[1],'source_wav_sha256':base['rows'][i]['pcm_sha256'],'rate':rate,'original_duration_s':original_s,'fast_duration_s':seconds,'fast_wav_sha256':hashlib.sha256(edited).hexdigest(),'transform_s':round(transform_s,6),'ref_chars':len(ref),'greedy':m1,'beam5':m5,'disagreement_edits':ed(h1,h5)}
            if rate==2.0:
                st=time.perf_counter(); restored=atempo(edited,0.5);restore_s=time.perf_counter()-st
                restore_duration=duration(restored); assert abs(restore_duration-original_s)<0.5
                _,m=measured(model,restored,5,ref,seconds,transform_s+restore_s)
                rr.update(slow_back_beam5=m,slow_back_duration_s=restore_duration,slow_back_wav_sha256=hashlib.sha256(restored).hexdigest(),slow_back_transform_s=round(restore_s,6))
            report['rows'].append(rr);write_atomic(args.output.with_name('checkpoint.json'),report)
            print(rate,i+1,len(ref),m1['errors'],m5['errors'],rr.get('slow_back_beam5',{}).get('errors'),flush=True)
    report['aggregate']={str(r):{k:aggregate(report['rows'],r,k) for k in (('greedy','beam5','slow_back_beam5') if r==2.0 else ('greedy','beam5'))} for r in RATES}
    report['status']='complete';write_atomic(args.output,report)
if __name__=='__main__': main()
