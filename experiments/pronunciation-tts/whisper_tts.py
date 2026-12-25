#!/usr/bin/env python3
"""eSpeak-NG synthetic Korean whisper-variant fixture, not human whisper evidence."""
import argparse
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import wave

VOICE = 'ko+whisper'


def rows(db, limit, shards, index):
    if not 1 <= limit <= 11172 or not 1 <= shards <= 11172 or not 0 <= index < shards:
        raise ValueError('invalid partition')
    with sqlite3.connect(db.resolve().as_uri() + '?mode=ro', uri=True) as c:
        result = c.execute('SELECT cp, spelling FROM course_by_mode WHERE mode=? '
                           'ORDER BY frequency_rank IS NULL,frequency_rank,cp LIMIT ?', ('whisper',limit)).fetchall()
    if len(result) != limit or any(not 0xAC00 <= cp <= 0xD7A3 or chr(cp) != s for cp,s in result):
        raise ValueError('invalid course rows')
    return result[index::shards]


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def generate(db, out, limit, shards, index):
    selected = rows(db,limit,shards,index)
    version = subprocess.check_output(['espeak-ng','--version'], text=True).strip().split(' Data at:')[0]
    subprocess.run(['espeak-ng','-v', VOICE,'-q','-x','가'], check=True, timeout=20)
    aud = out / 'audio'
    aud.mkdir(parents=True, exist_ok=True)
    with (out/'whisper.jsonl').open('x',encoding='utf8') as f, tempfile.TemporaryDirectory() as tmp:
        for cp,s in selected:
            raw=Path(tmp)/'source.wav'
            raw.unlink(missing_ok=True)
            final=aud/f'{cp}.wav'
            if final.exists(): raise FileExistsError(final)
            subprocess.run(['espeak-ng','-v',VOICE,'-w',str(raw),s],check=True,timeout=30)
            subprocess.run(['ffmpeg','-nostdin','-v','error','-n','-i',str(raw),'-ac','1','-ar','16000','-c:a','pcm_s16le',str(final)], check=True,timeout=30)
            with wave.open(str(final),'rb') as wav:
                if (wav.getframerate(),wav.getnchannels(),wav.getsampwidth())!=(16000,1,2) or wav.getnframes()<1600:
                    raise ValueError('invalid waveform')
                frames=wav.readframes(wav.getnframes())
                if not any(frames): raise ValueError('silent waveform')
            record={'cp':cp,'text':s,'mode':'whisper','voice':VOICE,'source':'espeak-ng',
                    'source_sha256':sha(raw),'wav_sha256':sha(final),'wav':str(Path('audio')/final.name),
                    'sample_rate':16000,'synthetic':True,'evidence_kind':'SYNTHETIC_WHISPER_VARIANT',
                    'status':'UNVERIFIED','engine_version':version}
            f.write(json.dumps(record,ensure_ascii=False)+'\n');f.flush()


def main():
    p=argparse.ArgumentParser()
    p.add_argument('--course-db',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    p.add_argument('--limit',type=int,default=399);p.add_argument('--shards',type=int,default=1);p.add_argument('--shard-index',type=int,default=0)
    a=p.parse_args();generate(a.course_db,a.output,a.limit,a.shards,a.shard_index)

if __name__=='__main__':main()
