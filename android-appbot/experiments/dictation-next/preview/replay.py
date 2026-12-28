"""Public fixture replay; input and reference strings remain in memory only."""
import argparse, hashlib, json, pathlib, subprocess, time
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--run',action='store_true',help='explicit opt-in to native CPU inference')
    ap.add_argument('--assets',type=pathlib.Path,help='local exact pinned model + named public audio files')
    ap.add_argument('--mode',choices=('single','multi','burst','all'),default='all')
    args=ap.parse_args()
    if not args.run:
        ap.print_help();return 0
    if args.assets is None:ap.error('--assets required')
    import numpy as np
    from scheduling import FS,schedule,ed,tokens
    from multi import run
    from edit_review import metrics
    from pywhispercpp.model import Model
    manifest=json.loads(pathlib.Path(__file__).with_name('aggregate.json').read_text())
    model=args.assets/'ggml-tiny.bin'
    def digest(path):
        with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
    if digest(model)!=manifest['model_sha']:raise ValueError('model checksum mismatch')
    pins={x['name']:x['metadata'] for x in manifest['single_cases']}
    pins.update({'ko'+str(x['row']):x for x in manifest['multi_samples']})
    def load(name):
        p=args.assets/(name+'.audio'); pin=pins[name]
        if digest(p)!=pin['sha256']:raise ValueError('fixture checksum mismatch: '+name)
        x=np.frombuffer(subprocess.check_output(['ffmpeg','-v','error','-i',str(p),'-f','f32le','-ac','1','-ar',str(FS),'-']),dtype='<f4').copy()
        if len(x)!=pin['samples']:raise ValueError('fixture size mismatch')
        ref=args.assets/(name+'.txt')
        return x,ref.read_text(encoding='utf-8') if ref.exists() else None
    decoder=Model(str(model),n_threads=2,language='ko',no_context=True,print_progress=False,print_realtime=False,print_timestamps=False,redirect_whispercpp_logs_to='/dev/null')
    def decode(x,lang):
        t=time.perf_counter();c=time.process_time()
        z=''.join(s.text for s in decoder.transcribe(x.astype(np.float32),language=lang)).strip()
        return z,time.perf_counter()-t,time.process_time()-c
    out=[]
    if args.mode in ('single','all'):
        for j,name in enumerate(('ko42','ko242','en97','en103')):
            x,ref=load(name);lang=name[:2];base,_,_=decode(x,lang)
            for policy in (('fixed2','adaptive') if j%2==0 else ('adaptive','fixed2')):
                q=schedule(x,lambda y:decode(y,lang),policy,ref or '',base)
                summary={k:q[k] for k in ('policy','seconds','baseline_exact','rtf','process_cpu_rtf','final_delay_s','pending_skips','quiet_skips','discarded_stale','raw','agreed')}
                if ref is None:
                    for k in ('raw','agreed'):summary[k].pop('prefix_to_reference',None)
                else:
                    summary.update(final_edits=q['final_edit_tokens'],reference_tokens=q['reference_tokens'])
                summary.update(fixture=name,mode='single',edit_counts=metrics(q))
                out.append(summary)
    if args.mode in ('multi','burst','all'):
        inputs=[load('ko'+str(i)) for i in (42,242,52,252)]
        clips=[x for x,_ in inputs];baseline=[decode(x,'ko')[0] for x in clips]
        for n,cluster in (((2,False),(4,False),(4,True)) if args.mode=='all' else ((4,True),) if args.mode=='burst' else ((2,False),(4,False))):
            starts=[(max(map(len,clips[:n]))-len(x))/FS if cluster else i*.45 for i,x in enumerate(clips[:n])]
            for pol in ('fixed-rr','adaptive-fair'):
                q=run(clips[:n],starts,lambda i,x,k:decode(x,'ko'),pol)
                summary={k:q[k] for k in ('policy','worker_rtf','process_cpu_rtf','mean_final_delay_s','maximum_final_delay_s','max_ready_pending')}
                summary.update(mode='burst' if cluster else 'multi',source_count=n,streams=[])
                for s in q['streams']:
                    i=s['source'];f=s['final'];row={k:s[k] for k in ('source','first_preview_s','coverage','max_no_update_gap_s')}
                    row['baseline_exact']=f['text']==baseline[i]
                    row['final_samples_exact']=f['samples']==len(clips[i])
                    if inputs[i][1] is not None:row.update(final_edits=ed(tokens(inputs[i][1]),tokens(f['text'])),reference_tokens=len(tokens(inputs[i][1])))
                    summary['streams'].append(row)
                out.append(summary)
    print(json.dumps(out,indent=2))
    return 0
if __name__=='__main__':raise SystemExit(main())
