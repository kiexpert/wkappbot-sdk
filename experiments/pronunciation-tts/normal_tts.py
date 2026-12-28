#!/usr/bin/env python3
"""Runner-side explicit eSpeak Korean synthesis; output is synthetic-only, not ASR evidence."""
import argparse, base64, hashlib, json, pathlib, sqlite3, subprocess, tempfile, wave, array, sys
def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def shorthand(pcm):
    result=[]
    for i in range(0,len(pcm),1600):
        frame=pcm[i:i+1600]; mean=sum(abs(v) for v in frame)//len(frame)
        if mean<32: result.append(0); continue
        strength=1 if mean<128 else 2 if mean<512 else 3 if mean<2048 else 4
        prev=0; cross=0
        for v in frame:
            if v:
                if prev and (v<0)!=(prev<0): cross+=1
                prev=v
        result.append(strength+(16 if cross*8>len(frame) else 0))
    return base64.urlsafe_b64encode(bytes(result)).decode().rstrip('=')
def inspect(path):
    with wave.open(str(path),'rb') as f:
        if (f.getnchannels(), f.getsampwidth(), f.getframerate())!=(1,2,16000): raise ValueError('unexpected PCM')
        samples=f.getnframes(); pcm=array.array('h',f.readframes(samples))
    if sys.byteorder!='little': pcm.byteswap()
    if not len(pcm)==samples or samples<512 or samples>288000 or not any(pcm): raise ValueError('empty or out-of-bounds fixture')
    return samples, shorthand(pcm), max(map(abs,pcm))

def select(db,limit):
    with sqlite3.connect('file:'+str(db.resolve())+'?mode=ro',uri=True) as c:
        rows=c.execute('SELECT spelling FROM course_priority ORDER BY (frequency_rank IS NULL),frequency_rank,spelling LIMIT ?', (limit,)).fetchall()
    labels=[r[0] for r in rows]
    if len(labels)<limit or len(set(labels))!=len(labels) or any(len(x)!=1 or not 44032<=ord(x)<=55203 for x in labels):raise ValueError('invalid course rows')
    return labels

def main():
    a=argparse.ArgumentParser(); a.add_argument('--course-db',type=pathlib.Path,required=True); a.add_argument('--output',type=pathlib.Path,required=True); a.add_argument('--limit',type=int,default=399); a.add_argument('--shards',type=int,default=1); a.add_argument('--shard-index',type=int,default=0); a.add_argument('--espeak',default='espeak-ng'); q=a.parse_args()
    if not 1<=q.limit<=11172 or not 1<=q.shards<=q.limit or not 0<=q.shard_index<q.shards: a.error('invalid shard')
    labels=select(q.course_db,q.limit)
    version=subprocess.check_output([q.espeak,'--version'],text=True,timeout=15).split("  Data at:",1)[0].strip()
    voices=subprocess.check_output([q.espeak,'--voices=ko'],text=True,timeout=15)
    if not any(len(line.split())>=2 and line.split()[1]=='ko' for line in voices.splitlines()):raise RuntimeError('Korean voice unavailable; never silently fallback')
    out=q.output.resolve(); out.mkdir(parents=True,exist_ok=True)
    audio=out/'audio';audio.mkdir(exist_ok=True)
    manifest=out/'normal.jsonl'
    staged=out/'normal.jsonl.tmp'
    if manifest.exists():raise FileExistsError('existing manifest: use fresh output')
    with tempfile.TemporaryDirectory(dir=out) as td, staged.open('w',encoding='utf8') as f:
        raw=pathlib.Path(td)/'raw.wav'
        for i,label in enumerate(labels):
            if i%q.shards!=q.shard_index:continue
            cp=ord(label); target=audio/f'{cp}.wav'; stage=pathlib.Path(td)/'converted.wav'
            subprocess.run([q.espeak,'-v','ko','-s','175','-w',str(raw),label],check=True,timeout=30)
            source_hash=sha(raw)
            subprocess.run(['ffmpeg','-v','error','-nostdin','-y','-i',str(raw),'-ac','1','-ar','16000','-c:a','pcm_s16le',str(stage)],check=True,timeout=30)
            samples,token,peak=inspect(stage)
            stage.replace(target)
            row={'cp':cp,'text':label,'course_order':i+1,'mode':'normal','voice':'ko','source':'espeak-ng','version':version,'speed_wpm':175,'provenance':'SYNTHETIC_ONLY','wav':str(target.relative_to(out)),'sample_rate':16000,'sample_count':samples,'source_sha256':source_hash,'wav_sha256':sha(target),'live_token':token,'peak':peak,'alignment':'ISOLATED_PROMPT_NOT_INDEPENDENT_ASR'}
            f.write(json.dumps(row,ensure_ascii=False,sort_keys=True)+'\n');f.flush()
    staged.replace(manifest)
    print('synthetic_normal_rows',sum(1 for _ in manifest.open()),'manifest',manifest)
if __name__=='__main__':main()
