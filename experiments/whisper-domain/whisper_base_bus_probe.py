"""Fixed raw base.en comparison with earlier tiny.en experiment on exact same whisper/noise."""
import argparse,csv,hashlib,json
from pathlib import Path
from whisper_asr_probe import words
from whisper_bus_probe import decode_bus,load_audio,mix,decode


def run(root,meta,manifest,model_dir,bus):
    from faster_whisper import WhisperModel
    model_files={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(model_dir.iterdir()) if p.is_file()}
    model=WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    known={r['file_name']:r['sha256'] for r in json.loads(manifest.read_text())};rows=list(csv.DictReader(meta.open()))
    selected=sorted([r for r in rows if r['set']=='en-dictation-whisper'],key=lambda r:float(r['duration_s']))[:4]
    y=decode_bus(bus); profile=y[:5*16000];res=[]
    for i,r in enumerate(selected):
        x=load_audio(root/r['file_name'],known[r['file_name']]);ref=words(r['script']);offset=10+3*i
        n=y[offset*16000:offset*16000+len(x)];item={'file':r['file_name'],'reference_words':len(ref),'offset_s':offset,'clean':decode(model,x,ref)}
        for snr in (10,0):
            z,p,b,applied=mix(x,n,profile,snr)
            item[str(snr)]={'actual_snr_db':round(float(applied),5),'raw':decode(model,z,ref),'bus_target_absent':decode(model,b,[])}
        print(item['file'],item['clean']['edits'],item['10']['raw']['edits'],item['0']['raw']['edits'],flush=True);res.append(item)
    controls=[]
    for r in sorted([r for r in rows if r['set']=='nonspeech'],key=lambda r:float(r['duration_s']))[:4]:
        x=load_audio(root/r['file_name'],known[r['file_name']]);controls.append({'file':r['file_name'],'raw':decode(model,x,[])})
    den=sum(r['reference_words'] for r in res);agg={}
    for m in ['clean','10','0']:
        a=[r[m] if m=='clean' else r[m]['raw'] for r in res];e=sum(r['edits'] for r in a);agg[m]={'edits':e,'wer':round(100*e/den,2),'elapsed_s':round(sum(r['elapsed_s'] for r in a),3)}
        if m!='clean':agg[m]['bus_target_absent_words']=sum(r[m]['bus_target_absent']['recognized_words'] for r in res)
    return {'model':'Systran/faster-whisper-base.en','revision':'3d3d5dee26484f91867d81cb899cfcf72b96be6c','model_file_hashes':model_files,'weights_bytes':(model_dir/'model.bin').stat().st_size,'device':'CPU int8,2 threads','language':'English','words':den,'results':res,'aggregates':agg,'nonspeech_controls':controls,'scope':'same exploratory English one-speaker fixtures as tiny; raw script WER, no VAD, not field or Korean validation'}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--meta',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--bus',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();result=run(a.root,a.meta,a.manifest,a.model,a.bus);a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
