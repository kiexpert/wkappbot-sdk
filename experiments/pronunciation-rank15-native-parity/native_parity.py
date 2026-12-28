#!/usr/bin/env python3
"""Run exact original Kotlin rank15 vs Python port on identical synthetic PCM in RAM."""
import argparse, hashlib, json, math, pathlib, sqlite3, struct, subprocess, sys, time
ROOT=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(ROOT.parent/'pronunciation-rank15-subset'))
import rank15_subset as r
SRC_HASH='a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4'
OLD=[(1,'다'),(2,'이'),(3,'는'),(4,'에'),(5,'의'),(6,'을'),(7,'니'),(8,'하'),(9,'은'),(10,'가'),(11,'지'),(12,'로')]
def exact(stream,n):
    result=bytearray()
    while len(result)<n:
        b=stream.read(n-len(result))
        if not b:raise EOFError('native worker truncated response')
        result.extend(b)
    return bytes(result)
class Native:
    def __init__(self, executable):
        self.proc=subprocess.Popen([str(executable)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=None)
    def sketch(self,raw):
        if len(raw)%2 or not 1024<=len(raw)<=576000:raise ValueError('invalid PCM size')
        p=self.proc
        p.stdin.write(struct.pack('>I',len(raw)//2));p.stdin.write(raw);p.stdin.flush()
        n=struct.unpack('>I',exact(p.stdout,4))[0]
        if n>256 or n%2:raise ValueError('invalid native response')
        return exact(p.stdout,n)
    def close(self):
        self.proc.stdin.close()
        if self.proc.wait(timeout=30):raise RuntimeError('native worker failed')
        self.proc.stdout.close()
    def abort(self):
        self.proc.kill();self.proc.wait(timeout=30)
def verify_source(source):
    h=r.sha(source.read_bytes())
    if h!=SRC_HASH:raise ValueError('original source SHA mismatch; deliberate review required')
    return h
def fixtures():
    yield 'silence',bytes(1024)
    for n in (512,6400,288000):
        yield f'tone_{n}',struct.pack('<'+'h'*n,*(round(14000*math.sin(2*math.pi*1550*i/16000)) for i in range(n)))
    yield 'fullscale',struct.pack('<'+'h'*512,*([-32768,32767]*256))
def checked(native,raw,case):
    expected=r.sketch(raw);actual=native.sketch(raw)
    if actual!=expected:raise ValueError(f'native mismatch case={case}, expected={r.sha(expected)}, native={r.sha(actual)}')
    return actual
def main():
    p=argparse.ArgumentParser();p.add_argument('--native',type=pathlib.Path,required=True);p.add_argument('--source',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);p.add_argument('--report',type=pathlib.Path,required=True);q=p.parse_args()
    if q.output.exists() or q.report.exists():raise FileExistsError('fresh output required')
    source_sha=verify_source(q.source);m,md=r.labels(q.manifest)
    native=Native(q.native.resolve());rows=[];oldrows=[];frames=0;oldframes=0;fixture_count=0;t0=time.monotonic()
    try:
        for label,x in fixtures():
            checked(native,x,label);fixture_count+=1
        es,ff,pkg=r.versions();voices=r.run(['espeak-ng','--voices=ko']).decode()
        if not any(len(s.split())>=2 and s.split()[1]=='ko' for s in voices.splitlines()):raise ValueError('Korean voice missing')
        for mode,voice in r.VOICES.items():
            r.run(['espeak-ng','-v',voice,'-q','-x','가'])
            for i,s in OLD+m:
                wav=r.run(['espeak-ng','--stdout','-v',voice,'-s','160',s])
                raw=r.pcm_from_wav(wav)
                if not raw or not any(raw):raise ValueError('silent source')
                base=bytes(6400)+raw+bytes(6400);bn=len(base)//2;bh=r.sha(base)
                for rate in r.RATES:
                    x=r.tempo(base,rate);n=len(x)//2
                    k=checked(native,x,f'{i}/{mode}/{rate}')
                    if not k or not any(x):raise ValueError('empty ranked reference')
                    row=(i,s,mode,rate,voice,bh,r.sha(x),r.sha(k),bn,n,bn/n,k,'SYNTHETIC_ONLY',0)
                    if i>=634:rows.append(row);frames+=len(k)//2
                    else:oldrows.append(row);oldframes+=len(k)//2
        native.close()
    except BaseException:
        native.abort();raise
    r.validate(rows,{(i,mode,rate) for i,s in m for mode in r.VOICES for rate in r.RATES})
    r.validate(oldrows,{(i,mode,rate) for i,s in OLD for mode in r.VOICES for rate in r.RATES})
    common={'manifest_sha256':md,'source':r.SOURCE,'source_sha256':source_sha,'extractor':'original_kotlin_retry_sound_code','espeak':es,'ffmpeg':ff,'packages':pkg,'kotlin':'2.0.20','java':'17'}
    with sqlite3.connect(q.output) as c:r.insert(c,rows,common)
    if len(rows)!=2640 or len(oldrows)!=120 or fixture_count!=5:raise ValueError('coverage mismatch')
    report={'scope':'synthetic only, exact Kotlin parity on regenerated PCM; not recognition','new_references':len(rows),'new_native_equal':len(rows),'new_rank_frames':frames,'old_references':len(oldrows),'old_native_equal':len(oldrows),'old_rank_frames':oldframes,'fixture_count':fixture_count,'native_mismatch':0,'database_sha256':r.sha(q.output.read_bytes()),'toolchain':common,'elapsed_seconds':round(time.monotonic()-t0,2)}
    q.report.write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report))
if __name__=='__main__':main()
