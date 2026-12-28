"""Exploratory fixed VAD threshold retention study; never gates actual output."""
import argparse, json, math, time
from pathlib import Path
from dataclasses import replace
from evaluate import fixtures, pcm, sha, VAD_SHA, VAD_SETTINGS, HEY_REV, META_SHA, INVENTORY_SHA, DANIEL_REV, DANIEL_REFS

THRESHOLDS=(0.05,0.10,0.20,0.30,0.40,0.50,0.65)

def summarize(rows):
    out={}
    for source,kind in sorted({(r['source'],r['kind']) for r in rows}):
        cohort=[r for r in rows if (r['source'],r['kind'])==(source,kind)]
        total=sum(r['samples'] for r in cohort)
        out[source+'/'+kind]={'clips':len(cohort),'input_samples':total,'thresholds':{}}
        for t in THRESHOLDS:
            data=[r['thresholds'][str(t)] for r in cohort]
            kept=sum(d['kept_samples'] for d in data)
            out[source+'/'+kind]['thresholds'][str(t)]={'nonempty':sum(d['windows']>0 for d in data),
                'kept_samples':kept,'retained_fraction':round(kept/total,6) if total else None}
    return out

def run(root,inventory,checkpoint):
    import faster_whisper, onnxruntime
    from faster_whisper.vad import VadOptions,get_speech_timestamps
    from faster_whisper.utils import get_assets_path
    if faster_whisper.__version__!='1.2.1' or onnxruntime.__version__!='1.32.0':
        raise ValueError('backend version')
    if sha(Path(get_assets_path())/'silero_vad_v6.onnx')!=VAD_SHA:raise ValueError('VAD model mismatch')
    options=VadOptions()
    for key,value in VAD_SETTINGS.items():
        v=getattr(options,key)
        if key=='max_speech_duration_s' and math.isinf(v):v='infinity'
        if v!=value:raise ValueError('stock settings changed')
    rows=[]
    for source,ordinal,kind,path,digest,ref in fixtures(root,inventory):
        x=pcm(path,digest)
        row={'source':source,'ordinal':ordinal,'kind':kind,'audio_sha256':digest,'samples':len(x),'thresholds':{}}
        for threshold in THRESHOLDS:
            t=time.monotonic();chunks=get_speech_timestamps(x,replace(options,threshold=threshold));elapsed=time.monotonic()-t
            kept=sum(c['end']-c['start'] for c in chunks)
            if not 0<=kept<=len(x):raise ValueError('bad retention')
            row['thresholds'][str(threshold)]={'kept_samples':int(kept),'windows':len(chunks),'host_s':round(elapsed,4)}
        rows.append(row)
        temporary=checkpoint.with_suffix('.tmp')
        temporary.write_text(json.dumps(rows,allow_nan=False)+'\n')
        temporary.replace(checkpoint)
    return {'scope':'Exploratory in previously studied two public corpora; fixed threshold grid declared before run. No ASR inference; retained fractions are VAD decisions, not verified speech recall, and no operational threshold is selected.',
        'engine':faster_whisper.__version__,'onnxruntime':onnxruntime.__version__,'vad_sha256':VAD_SHA,
        'stock_settings':VAD_SETTINGS,'thresholds':THRESHOLDS,'hey_revision':HEY_REV,'metadata_sha256':META_SHA,
        'inventory_sha256':INVENTORY_SHA,'daniel_revision':DANIEL_REV,'daniel_references':DANIEL_REFS,
        'rows':rows,'summary':summarize(rows),'automatic_gate':False}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--inventory',type=Path,required=True);p.add_argument('--checkpoint',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
    a.output.write_text(json.dumps(run(a.root,a.inventory,a.checkpoint),indent=2,allow_nan=False)+'\n')
