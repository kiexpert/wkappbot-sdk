#!/usr/bin/env python3
"""Synthetic-only references for the original SDK RetrySoundCode rank15 sketch.
No sound files, no recognized answers. PCM exists in process memory only.
"""
import argparse, array, hashlib, json, math, pathlib, sqlite3, struct, subprocess, sys
RATES = {'1': '', '1.5': 'atempo=1.5', '2': 'atempo=2', '3': 'atempo=2,atempo=1.5', '4': 'atempo=2,atempo=2'}
VOICES = {'normal': 'ko', 'whisper_variant': 'ko+whisper'}
N, HOP, MAX_CODES = 512, 160, 128
EDGES = (70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197)
HANN = [.5-.5*math.cos(2*math.pi*i/(N-1)) for i in range(N)]
BAND = [next((b for b in range(8) if EDGES[b]<=i*16000.0/N<EDGES[b+1]), -1) for i in range(N//2+1)]
SOURCE = '3715d97235e2372d28a6c08c7ccfc0fbd2ff3eac:RetrySoundCode'
def sha(data): return hashlib.sha256(data).hexdigest()
def labels(path):
    data=path.read_bytes(); r=json.loads(data)
    if not isinstance(r,list) or len(r)!=264: raise ValueError('expected 264 manifest rows')
    ids=[]; spell=[]
    for row in r:
        if not isinstance(row,dict) or set(row)!= {'id','spelling'}: raise ValueError('invalid row')
        i,s=row['id'],row['spelling']
        if type(i)!=int or not isinstance(s,str) or len(s)!=1 or not 0xac00<=ord(s)<=0xd7a3: raise ValueError('invalid id/spelling')
        ids.append(i);spell.append(s)
    if ids!=list(range(634,898)) or len(set(spell))!=264: raise ValueError('manifest identity mismatch')
    return [(i,s) for i,s in zip(ids,spell)],sha(data)
def fft(re,im):
    j=0
    for i in range(1,N):
        bit=N>>1
        while j&bit: j^=bit;bit>>=1
        j^=bit
        if i<j: re[i],re[j]=re[j],re[i]
    size=2
    while size<=N:
        angle=-2*math.pi/size;wr=math.cos(angle);wi=math.sin(angle)
        for start in range(0,N,size):
            r=1.;q=0.
            for i in range(start,start+size//2):
                k=i+size//2;tr=r*re[k]-q*im[k];ti=r*im[k]+q*re[k]
                re[k]=re[i]-tr;im[k]=im[i]-ti;re[i]+=tr;im[i]+=ti
                nr=r*wr-q*wi;q=r*wi+q*wr;r=nr
        size*=2
def sketch(raw):
    if not 1024<=len(raw)<=576000 or len(raw)%2: raise ValueError('invalid pcm')
    pcm=array.array('h',raw)
    if sys.byteorder!='little': pcm.byteswap()
    frames=(len(pcm)-N)//HOP+1;step=(frames+MAX_CODES-1)//MAX_CODES;result=[]
    for frame in range(0,frames,step):
        power=0.;re=[];im=[0.]*N
        for i in range(N):
            x=pcm[frame*HOP+i]/32768.;power+=x*x;re.append(x*HANN[i])
        if power<N*1e-6:continue
        fft(re,im);energy=[0.]*8
        for i,b in enumerate(BAND):
            if b>=0:energy[b]+=re[i]*re[i]+im[i]*im[i]
        code=0
        for b in sorted(range(8),key=lambda b:(-energy[b],b))[:5]:code=(code<<3)|b
        result.append(code)
    return struct.pack('<'+'H'*len(result),*result)
def run(args,raw=None):
    return subprocess.run(args,input=raw,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=30).stdout
def pcm_from_wav(raw):
    return run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-c:a','pcm_s16le','-f','s16le','pipe:1'],raw)
def tempo(raw,r):
    if r=='1':return raw
    return run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',RATES[r],'-ar','16000','-ac','1','-c:a','pcm_s16le','-f','s16le','pipe:1'],raw)
def versions():
    es=run(['espeak-ng','--version']).decode().split(' Data at:')[0].strip()
    if not es.endswith('1.51'): raise ValueError('expected runner eSpeak-NG 1.51')
    ff=run(['ffmpeg','-version']).decode().splitlines()[0]
    if not ff.startswith('ffmpeg version 6.1.1'): raise ValueError('expected Ubuntu runner FFmpeg 6.1.1')
    pkg=run(['dpkg-query','-W','-f=${Package}=${Version}\n','espeak-ng','ffmpeg']).decode().strip()
    return es,ff,pkg
SCHEMA="""CREATE TABLE meta(key TEXT PRIMARY KEY,value TEXT NOT NULL) WITHOUT ROWID;
CREATE TABLE reference(canonical_id INTEGER NOT NULL CHECK(canonical_id BETWEEN 634 AND 897),spelling TEXT NOT NULL CHECK(length(spelling)=1),mode TEXT NOT NULL CHECK(mode IN ('normal','whisper_variant')),rate TEXT NOT NULL CHECK(rate IN ('1','1.5','2','3','4')),voice TEXT NOT NULL,base_pcm_sha256 TEXT NOT NULL,pcm_sha256 TEXT NOT NULL,rank15_sha256 TEXT NOT NULL,base_samples INTEGER NOT NULL CHECK(base_samples BETWEEN 512 AND 288000),samples INTEGER NOT NULL CHECK(samples BETWEEN 512 AND 288000),effective_rate REAL NOT NULL CHECK(effective_rate>0),rank15 BLOB NOT NULL CHECK(length(rank15) BETWEEN 2 AND 256 AND length(rank15)%2=0),provenance TEXT NOT NULL CHECK(provenance='SYNTHETIC_ONLY'),auto_accept INTEGER NOT NULL CHECK(auto_accept=0),PRIMARY KEY(canonical_id,mode,rate)) WITHOUT ROWID;"""
def insert(c,rows,meta):
    c.executescript(SCHEMA);c.executemany('INSERT INTO meta VALUES(?,?)',sorted(meta.items()))
    c.executemany('INSERT INTO reference VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)',rows);c.commit()
    assert c.execute('pragma integrity_check').fetchone()==('ok',)
def row_key(r):return r[0],r[2],r[3]
def validate(rows,wanted):
    if len(rows)!=len(wanted) or {row_key(r) for r in rows}!=wanted:raise ValueError('missing/extra/duplicate references')
    for r in rows:
        i,s,m,t,v,bh,ph,kh,bn,n,er,k,p,a=r
        if v!=VOICES[m] or p!='SYNTHETIC_ONLY' or a!=0 or sha(k)!=kh or len(k)%2 or not 2<=len(k)<=256 or not math.isclose(er,bn/n,abs_tol=1e-12):raise ValueError('reference mismatch')
        if any(code>=32768 or len({(code>>j)&7 for j in (12,9,6,3,0)})!=5 for (code,) in struct.iter_unpack('<H',k)):raise ValueError('invalid rank15 code')
        if any(len(h)!=64 or any(c not in '0123456789abcdef' for c in h) for h in (bh,ph,kh)):raise ValueError('hash mismatch')
        if t=='1' and (bh!=ph or bn!=n):raise ValueError('bad base lineage')
    bases={(r[0],r[2]):(r[5],r[8]) for r in rows if r[3]=='1'}
    if any(bases.get((r[0],r[2]))!=(r[5],r[8]) for r in rows):raise ValueError('inconsistent tempo lineage')
def gen(q):
    m,md=labels(q.manifest); es,ff,pkg=versions(); voice=VOICES[q.mode]
    if not 0<=q.shard<8:raise ValueError('bad shard')
    # explicit voice preflight; avoid fallback by requiring Korean and variant names
    voices=run(['espeak-ng','--voices=ko']).decode()
    if not any(len(s.split())>=2 and s.split()[1]=='ko' for s in voices.splitlines()):raise ValueError('Korean voice missing')
    run(['espeak-ng','-v',voice,'-q','-x','가'])
    selected=m[q.shard::8];rows=[]
    for i,s in selected:
        wav=run(['espeak-ng','--stdout','-v',voice,'-s','160',s])
        raw=pcm_from_wav(wav)
        if not raw or not any(raw):raise ValueError('silent source')
        # 200ms pads both ends once before tempo conversion, fixed across all five rates
        base=bytes(6400)+raw+bytes(6400);bn=len(base)//2;bh=sha(base)
        for r in RATES:
            x=tempo(base,r);n=len(x)//2;k=sketch(x)
            if not k or not any(x):raise ValueError('empty ranked reference '+s+' '+r)
            rows.append((i,s,q.mode,r,voice,bh,sha(x),sha(k),bn,n,bn/n,k,'SYNTHETIC_ONLY',0))
    validate(rows,{(i,q.mode,r) for i,s in selected for r in RATES})
    meta={'manifest_sha256':md,'source':SOURCE,'extractor':'rank15_source_port_v1','espeak':es,'ffmpeg':ff,'packages':pkg,'mode':q.mode,'shard':str(q.shard)}
    if q.output.exists():raise FileExistsError(q.output)
    with sqlite3.connect(q.output) as c:insert(c,rows,meta)
    print('synthetic_rank15',q.mode,q.shard,len(rows),sha(q.output.read_bytes()))
def aggregate(q):
    m,md=labels(q.manifest); expected={(i,mode,r) for i,s in m for mode in VOICES for r in RATES}; allrows=[]; common=None; shards=set(); hashes={}
    files=sorted(q.input.rglob('rank15-*.sqlite'))
    if len(files)!=16:raise ValueError('expected exactly 16 shards')
    for path in files:
        with sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True) as c:
            if c.execute('pragma integrity_check').fetchone()!=('ok',):raise ValueError('shard corruption')
            meta=dict(c.execute('SELECT * FROM meta'));rows=c.execute('SELECT * FROM reference').fetchall()
        mode=meta.pop('mode');shard=int(meta.pop('shard'))
        if (mode,shard) in shards or mode not in VOICES or not 0<=shard<8 or meta['manifest_sha256']!=md or meta['source']!=SOURCE:raise ValueError('bad shard')
        shards.add((mode,shard))
        if common is None:common=meta
        elif meta!=common:raise ValueError('toolchain mismatch')
        part=m[shard::8];validate(rows,{(i,mode,r) for i,s in part for r in RATES})
        allrows.extend(rows);hashes[path.name]=sha(path.read_bytes())
    validate(allrows,expected)
    if any(dict(m)[r[0]]!=r[1] for r in allrows):raise ValueError('wrong spelling')
    if q.output.exists():raise FileExistsError(q.output)
    with sqlite3.connect(q.output) as c:insert(c,allrows,common)
    report={'scope':'synthetic-only, no WAV/PCM retention, candidate references not recognition','rows':len(allrows),'canonical_ids':len(m),'manifest_sha256':md,'database_sha256':sha(q.output.read_bytes()),'shards':hashes,'toolchain':common}
    q.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps(report))
def main():
    p=argparse.ArgumentParser();s=p.add_subparsers(dest='command',required=True)
    g=s.add_parser('generate');g.add_argument('--manifest',type=pathlib.Path,required=True);g.add_argument('--mode',choices=VOICES,required=True);g.add_argument('--shard',type=int,required=True);g.add_argument('--output',type=pathlib.Path,required=True);g.set_defaults(func=gen)
    a=s.add_parser('aggregate');a.add_argument('--manifest',type=pathlib.Path,required=True);a.add_argument('--input',type=pathlib.Path,required=True);a.add_argument('--output',type=pathlib.Path,required=True);a.add_argument('--report',type=pathlib.Path,required=True);a.set_defaults(func=aggregate)
    q=p.parse_args();q.func(q)
if __name__=='__main__':main()
