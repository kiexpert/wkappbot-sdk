#!/usr/bin/env python3
"""Restore only pinned public review data/codes; no audio or owner/device data."""
import argparse,gzip,hashlib,json,pathlib,shutil,urllib.request
BASE='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
def sha(path):
    with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    modes=ap.add_mutually_exclusive_group()
    modes.add_argument('--run',action='store_true',help='restore pinned public input files')
    modes.add_argument('--verify-existing',action='store_true',help='offline exact input verification')
    args=ap.parse_args()
    if not (args.run or args.verify_existing):
        ap.print_help(); print('Help only; no downloads or checks performed.'); return
    manifest=pathlib.Path(__file__).with_name('restore-input-manifest.json');rows=json.loads(manifest.read_text())
    for row in rows:
        p=pathlib.Path(row['path']);assert not p.is_absolute() and '..' not in p.parts
        if not p.exists():
            if args.verify_existing:raise FileNotFoundError(p)
            p.parent.mkdir(parents=True,exist_ok=True);temp=p.with_suffix(p.suffix+'.download')
            try:
                with urllib.request.urlopen(row['url'],timeout=120) as src,temp.open('xb') as out:
                    # Only known exact inputs; cap protects disk from a bad redirect.
                    limit=35_000_000 if p.name=='main_pool.sqlite.gz' else 2_000_000
                    remain=limit
                    while data:=src.read(min(65536,remain+1)):
                        remain-=len(data)
                        if remain<0:raise ValueError('size cap')
                        out.write(data)
                if sha(temp)!=row['sha256']:raise ValueError('input SHA mismatch: '+str(p))
                temp.rename(p)
            finally:temp.unlink(missing_ok=True)
        if sha(p)!=row['sha256']:raise ValueError('existing SHA mismatch: '+str(p))
    p=pathlib.Path('main_pool.sqlite')
    if not p.exists():
        if args.verify_existing:raise FileNotFoundError(p)
        temp=p.with_suffix('.sqlite.tmp')
        try:
            with gzip.open('main_pool.sqlite.gz','rb') as src,temp.open('xb') as out:shutil.copyfileobj(src,out)
            if sha(temp)!=BASE:raise ValueError('raw official bank SHA mismatch')
            temp.rename(p)
        finally:temp.unlink(missing_ok=True)
    if sha(p)!=BASE:raise ValueError('existing official bank SHA mismatch')
    print(f'{len(rows)} exact inputs verified; official bank SHA verified')
if __name__=='__main__':main()
