"""Restore exact public CC0 pronunciation recordings locally, never modify the receipt."""
import argparse
import hashlib
import json
from pathlib import Path
import time
import urllib.error
import urllib.request

D = Path(__file__).resolve().parent
UA = 'Rank15 acoustic research audit/1.0; public CC0 pronunciation metadata'

def restore():
    sources = json.loads((D/'sources.json').read_text())
    for r in sources:
        if r['license'] != 'CC0' or not r['source_url'].startswith('https://upload.wikimedia.org/'):
            raise ValueError('unexpected license or media origin')
        out = D/'wav'/f"{int(r['pageid'])}.wav"
        out.parent.mkdir(exist_ok=True)
        try:
            if out.exists():
                data = out.read_bytes()
            else:
                with urllib.request.urlopen(urllib.request.Request(r['source_url'],headers={'User-Agent':UA}),timeout=15) as f:
                    data = f.read(500001)
                time.sleep(.3)
        except urllib.error.HTTPError as ex:
            if ex.code == 429:
                print('Source rate limited; stopped. Receipt unchanged.')
                return 1
            raise
        if len(data)!=r['source_size'] or hashlib.sha256(data).hexdigest()!=r['sha256'] or hashlib.sha1(data).hexdigest()!=r['sha1']:
            raise ValueError('source bytes do not match the recorded receipt')
        if not out.exists():
            out.write_bytes(data)
        print('verified',r['pageid'],r['label'])
    return 0

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run',action='store_true')
    if parser.parse_args().run:raise SystemExit(restore())
    parser.print_help()
