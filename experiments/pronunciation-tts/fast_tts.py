"""Consume already generated normal WAVs, create 1.5x derived WAVs + manifest.
The origin is retained; no speech synthesis or new independent evidence.
"""
import argparse, hashlib, json, pathlib, subprocess, wave
from normal_tts import inspect

def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def wav_meta(p):
    with wave.open(str(p)) as w:
        if (w.getframerate(),w.getnchannels(),w.getsampwidth()) != (16000,1,2):
            raise ValueError('expected 16k mono PCM16')
        n=w.getnframes()
        if n<640: raise ValueError('short input')
        return n

def build(normal_dir, output):
    normal_dir=normal_dir.resolve()
    output=output.resolve()
    if output.exists(): raise FileExistsError(output)
    rows=[json.loads(line) for line in (normal_dir/'normal.jsonl').read_text().splitlines() if line.strip()]
    if not rows: raise ValueError('empty manifest')
    output.mkdir(parents=True); (output/'audio').mkdir()
    observed=set()
    with (output/'fast.jsonl').open('x') as f:
        for r in rows:
            cp=int(r['cp'])
            if cp in observed or r['text'] != chr(cp) or not 0xac00<=cp<=0xd7a3 or r['mode']!='normal':
                raise ValueError('duplicate or invalid syllable')
            observed.add(cp)
            src=normal_dir/'audio'/f'{cp}.wav'
            src_hash=sha(src)
            # wav_sha256 is normal manifest converted WAV hash.
            if r['wav_sha256']!=src_hash:
                raise ValueError('normal manifest hash mismatch')
            n=wav_meta(src); dst=output/'audio'/f'{cp}.wav'
            subprocess.run(['ffmpeg','-v','error','-nostdin','-i',str(src),'-map','0:a:0','-af','atempo=1.5','-ar','16000','-ac','1','-c:a','pcm_s16le',str(dst)],check=True)
            nfast=wav_meta(dst)
            if not .45<nfast/n<.85:
                raise ValueError('unexpected tempo duration')
            record=dict(r)
            record.update(mode='fast1.5_pitch_preserved',wav=f'audio/{cp}.wav',wav_sha256=sha(dst),parent_wav_sha256=src_hash,tempo=1.5,transform='ffmpeg_atempo',normal_samples=n,fast_samples=nfast,sample_rate=16000,asr_verified=False)
            actual_count,actual_token,actual_peak=inspect(dst)
            if actual_count!=nfast:raise ValueError('converted sample mismatch')
            record.update(sample_count=actual_count,live_token=actual_token,peak=actual_peak)
            f.write(json.dumps(record,ensure_ascii=False,sort_keys=True)+'\n')
    print(f'{len(rows)} derived clips')

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--normal-dir',required=True,type=pathlib.Path);p.add_argument('--output',required=True,type=pathlib.Path);a=p.parse_args();build(a.normal_dir,a.output)
