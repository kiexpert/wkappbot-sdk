"""Fetch only fixed public corpus inputs and optional exact Tiny model into ignored cache."""
import sys as _sys
if __name__ == "__main__":
 if "--fetch" not in _sys.argv[1:]:
  print("Review-only: explicit --fetch required; no work performed.")
  raise SystemExit(0)
 _sys.argv.remove("--fetch")
import argparse,hashlib,json,pathlib,urllib.request,subprocess
REV='1fe937899f828af822293d05e086200946088bdf';ROOT=pathlib.Path('cache')
EXPECTED={
150:(104,'104_003_1364','8766d86efb76183aa8a5c505cc49c7658f9cfe64834bb03fdd028710fccd07a9','73540af97c9f3bb2289a6c4d355d496ba5b14bd45c13a15793d0ff2d376ddb0a'),
350:(121,'121_003_1851','673d66f663e2a8df5e33e35a28d63a6d7536a137bca4d1ac9202320347618fe7','ea239497dd11025d89e7c0fd81f4ca975502e68efb5dfaac67b40897f20b5a37'),
250:(137,'137_003_2500','e50b043753c0ea09840b43e4523765a92bc9639e5bb09af20e5deacaf6089843','7c00f65ee60487a37684ebc58949353ded49a4ed70fb42adc3989c1f0ec0f6c'),
180:(147,'147_003_0165','43fa49897c95423df783efa1902f418000d81ef46a02165575eba0bd496df017','6303b214ff420e3ef94bdd7c6e4b2b74099bdf41826863cbefb1f7e83ed0bdbe'),
30:(105,'105_003_2266','d83bf4849354b0583c7a484763890d4c7ef633c3155511a4173d0cd8da040f7e','5e1be8888388ec65d7e3d3d4e820de2a6ea99ff47b74f46efe0879d305baa6bc'),
300:(112,'112_003_2156','0338513edca02a79edd4218f1a2184d63b239b9e1064e39302881d6b4cb54a52','57df2e7b89e144548898efdb1d2d6f21d8554e97fb18ff961254ba8db6eded4f')}
MODEL='https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-tiny.bin';MODEL_SHA='be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21'
def sha(x):return hashlib.sha256(x).hexdigest()
def fetch(row):
 sid,sample,flac_hash,pcm_hash=EXPECTED[row];base='https://datasets-server.huggingface.co/rows?dataset=kresnik%2Fzeroth_korean&config=default&split=test&offset={}&length=1'
 r=json.load(urllib.request.urlopen(base.format(row),timeout=35))['rows'][0]['row'];assert (r['speaker_id'],r['id'])==(sid,sample);src=r['audio'][0]['src'];assert src.split('/--/')[1]==REV
 f=ROOT/f'{row}.flac';data=f.read_bytes() if f.exists() else urllib.request.urlopen(src,timeout=45).read();assert sha(data)==flac_hash;f.write_bytes(data)
 pcm=subprocess.check_output(['ffmpeg','-v','error','-i',str(f),'-ac','1','-ar','16000','-f','f32le','-']);assert sha(pcm)==pcm_hash;(ROOT/f'{row}.f32').write_bytes(pcm)
 return dict(row=row,source='kresnik/zeroth_korean',revision=REV,speaker_id=sid,id=sample,reference=r['text'],sha256=flac_hash,pcm_sha256=pcm_hash,seconds=len(pcm)/64000)
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--model',action='store_true',help='also fetch exact 77,691,713-byte Tiny weights');args=p.parse_args();ROOT.mkdir(exist_ok=True)
 meta=[fetch(r) for r in EXPECTED];(ROOT/'meta.json').write_text(json.dumps(meta[:4],ensure_ascii=False,indent=2));(ROOT/'heldout_meta.json').write_text(json.dumps(meta[4:],ensure_ascii=False,indent=2))
 if args.model:
  target=ROOT/'ggml-tiny.bin';data=target.read_bytes() if target.exists() else urllib.request.urlopen(MODEL,timeout=180).read();assert len(data)==77691713 and sha(data)==MODEL_SHA;target.write_bytes(data)
