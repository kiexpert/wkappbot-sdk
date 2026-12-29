"""Acquire pinned public speech-only evaluation clips locally, not production data."""
import argparse, hashlib, json, pathlib, subprocess, urllib.request
import concurrent.futures

def sha(b):return hashlib.sha256(b).hexdigest()
def convert(raw,entry,out):
    if sha(raw)!=entry['source_sha256']:raise ValueError('source hash mismatch '+entry['file'])
    p=out/entry['file']
    if p.exists():raise FileExistsError(p)
    q=subprocess.run(['ffmpeg','-v','error','-i','pipe:0','-vn','-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=30)
    if sha(q.stdout)!=entry['pcm_sha256']:raise ValueError('PCM hash mismatch '+entry['file'])
    with p.open('xb') as f:f.write(q.stdout)

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--expresso-parquet',type=pathlib.Path,required=True,help='Pinned read/test file acquired from official mirror URL in report');p.add_argument('--output-dir',type=pathlib.Path,required=True);a=p.parse_args()
    import pyarrow.parquet as pq
    d=pathlib.Path(__file__).resolve().parent;m=json.loads((d/'heldout-expresso-inputs.json').read_text());h=json.loads((d/'heldout-heylemon-inputs.json').read_text())
    if sha(a.expresso_parquet.read_bytes())!=m['parquet_sha256']:raise SystemExit('wrong parquet revision')
    source=pq.ParquetFile(a.expresso_parquet);styles=set(source.read(columns=['style']).column('style').to_pylist())
    if not styles <= {'default','happy','sad','whisper','laughing','confused','enunciated'}:raise SystemExit('non-speech style in parquet')
    by_id={r['id']:r for r in source.read(columns=['id','style','audio']).to_pylist() if r['style'] in ['whisper','default']}
    for name,manifest in [('expresso',m),('heylemon',h)]:
        out=a.output_dir/name;out.mkdir(parents=True,exist_ok=False)
        def get(e):
            if name=='expresso':
                r=by_id[e['id']];expected='whisper' if e['mode']=='whisper' else 'default'
                if r['style']!=expected:raise ValueError('wrong style')
                raw=r['audio']['bytes']
            else:
                with urllib.request.urlopen(e['url'],timeout=60) as f:raw=f.read()
            convert(raw,e,out);return e['file']
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
            for _ in ex.map(get,manifest['inputs']):pass
        (out/'manifest.json').write_text(json.dumps(manifest,indent=2));print(name,len(manifest['inputs']),'hash-verified speech files')
if __name__=='__main__':main()
