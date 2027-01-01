"""Select measured RIR files from the official AIR archive by bounded HTTP ranges."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import urllib.request
import zipfile

URL='https://www.iks.rwth-aachen.de/fileadmin/user_upload/downloads/forschung/tools-downloads/air_database_release_1_4.zip'
SIZE=202650373
LIMIT=12_000_000
class RemoteZip(io.RawIOBase):
    def __init__(self):
        self.pos=0;self.total=0;self.cache=[]
    def seekable(self): return True
    def readable(self): return True
    def tell(self): return self.pos
    def seek(self,off,whence=0):
        p=off if whence==0 else self.pos+off if whence==1 else SIZE+off
        if p<0:raise ValueError('invalid seek')
        self.pos=p;return p
    def read(self,n=-1):
        if n<0:n=SIZE-self.pos
        n=min(n,max(SIZE-self.pos,0))
        if not n:return b''
        start=self.pos;end=start+n
        for a,b,d in self.cache:
            if a<=start and end<=b:self.pos=end;return d[start-a:end-a]
        if self.total+n>LIMIT:raise ValueError('bounded retrieval limit')
        req=urllib.request.Request(URL,headers={'Range':f'bytes={start}-{end-1}'})
        with urllib.request.urlopen(req,timeout=25) as r:
            if r.status!=206 or r.headers.get('Content-Range')!=f'bytes {start}-{end-1}/{SIZE}':
                raise ValueError('public range not supported; stop without full archive retrieval')
            data=r.read(n+1)
        if len(data)!=n:raise ValueError('range mismatch')
        self.cache.append((start,end,data));self.total+=n;self.pos=end;return data
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--list',action='store_true');p.add_argument('--run',action='store_true')
    p.add_argument('--files',nargs='+')
    p.add_argument('--output',type=Path)
    a=p.parse_args()
    if not (a.list or a.run):p.print_help();return
    f=RemoteZip()
    with zipfile.ZipFile(f) as z:
        if a.list:
            for r in z.infolist():
                if r.filename.lower().endswith(('.wav','.mat','.txt','license','license.md')):
                    print(r.filename,r.file_size,r.compress_size)
            return
        if not a.files or a.output is None or a.output.exists():p.error('--run requires exact names and new output dir')
        data=[]
        for n in a.files:
            r=z.getinfo(n)
            if r.file_size>4_000_000 or not n.lower().endswith(('.wav','.mat','.txt','license','license.md')):raise ValueError('bounded file policy')
            b=z.read(r)
            data.append((n,b,r.CRC))
        a.output.mkdir()
        receipts=[]
        for n,b,crc in data:
            dest=a.output/Path(n).name
            dest.write_bytes(b)
            receipts.append(dict(member=n,sha256=hashlib.sha256(b).hexdigest(),size=len(b),crc32=hex(crc)))
        (a.output/'receipt.json').write_text(json.dumps(dict(source=URL,archive_size=SIZE,downloaded_bytes=f.total,files=receipts),indent=2)+'\n')
if __name__=='__main__':main()
