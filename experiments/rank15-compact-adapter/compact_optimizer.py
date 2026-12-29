"""Direct sampled vectors for existing representative optimizer; no normalized spool."""
import argparse,json,pathlib,subprocess,sys,time
try:
    import numpy as np
    from compact_reader import CompactReader
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-representative-opt'))
from representative_optimizer import load_core,cohort,full_group,threshold_group

def load_compact_rows(reader):
    rows=[];seen=set();unlocated=0
    for meta,blob in reader.rows():
        if meta['source_kind']=='historical-vocal' and meta['original']['source_locator'] is None:unlocated+=1
        if not blob or meta['id'] in seen:continue
        seen.add(meta['id']);r=meta['original'];codes=reader.core.unpack_codes(blob)
        if meta['source_kind']=='historical-vocal':
            # Composite archives have incomplete individual-recording locators. Keep one family to prevent source leakage.
            source=meta['archive_sha256'];url='';domain='historical-vocal:'+meta['event_kind'];rate=r['condition'];noise=r['noise'];lang='unknown'
        else:
            source=r['source_pcm_wav_sha256'];url=r['source_url'];domain='technical-speech:'+meta['event_kind'];rate=r['rate_schedule'];noise=r['noise_augmentation'];lang=r['lang_hint'] or 'unknown'
        rows.append({'id':meta['id'],'src':source,'url':url,'origin':source,'pcm_source':source if url else '', 'domain':domain,'rate':str(rate),'noise':str(noise),'codes':np.asarray(reader.core.sampled(codes,24),np.uint16),'coarse':np.asarray(reader.core.sampled(codes,8),np.uint16),'verified_label':None,'label_lang':lang})
    if reader.audit is None:raise RuntimeError('incomplete source validation')
    return rows,reader.audit|{'valid_optimizer_candidates':len(rows),'historical_unlocated_observations':unlocated,'source_split_policy':'entire historical archive is one conservative recording family; technical exact original PCM hashes'}

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--core',required=True);p.add_argument('--summary',required=True);p.add_argument('--index',required=True);p.add_argument('--frames',required=True);p.add_argument('--archives',nargs='+',required=True);p.add_argument('--output',required=True);p.add_argument('--mode',choices=['verify','full','threshold-experiment'],default='verify');p.add_argument('--cohort',type=int,default=64);p.add_argument('--budget',type=int,default=4);p.add_argument('--threshold',type=int,default=150);a=p.parse_args()
    out=pathlib.Path(a.output).resolve();inputs={pathlib.Path(x).resolve() for x in [a.core,a.summary,a.index,a.frames]+a.archives}
    if out.exists() or out in inputs:p.error('new output only; must not alias any input')
    if not 0<a.budget<=a.cohort<=256 or a.threshold<0:p.error('invalid cohort/budget/threshold')
    t=time.perf_counter();reader=CompactReader(a.summary,a.index,a.frames,a.archives,load_core(a.core));groups=[]
    if a.mode=='verify':
        for _ in reader.rows():pass
        audit=reader.audit
    else:
        rows,audit=load_compact_rows(reader)
        for key,picked,total,unique in cohort(rows,a.cohort,20261229):
            rr=[r for r,w in picked];weights=[w for r,w in picked];budget=min(a.budget,len(rr))
            rep,metrics=full_group(rr,weights,reader.core,budget,tail=0.) if a.mode=='full' else threshold_group(rr,reader.core,budget,a.threshold)
            groups.append({'stratum':key,'observations':total,'unique24':unique,'evaluated':len(rr),'representatives':rep,'metrics':metrics})
    result={'experimental_only':True,'mode':a.mode,'canonical_updates':0,'pruned_rows':0,'verified_hits':0,'cohort_restricted':a.mode!='verify','audit':audit,'representative_groups':groups,'elapsed_seconds':time.perf_counter()-t}
    # Export only after iterator exhausts and every packed/source check passed.
    with out.open('x') as f:json.dump(result,f,indent=2)
    print(json.dumps({'audit':audit,'groups':len(groups),'representatives':sum(len(g['representatives']) for g in groups),'elapsed_seconds':result['elapsed_seconds']}))
# No arguments: there is no private pack to read, so run the synthetic fixture tests.
if __name__=='__main__':
    if sys.argv[1:]:main()
    else:sys.exit(subprocess.run([sys.executable,str(pathlib.Path(__file__).resolve().parent/'test_compact.py')]).returncode)
