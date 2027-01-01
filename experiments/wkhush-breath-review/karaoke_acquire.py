import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python karaoke_acquire.py --output DIR")
    raise SystemExit(0)
import hashlib, urllib.request, urllib.parse, pathlib, concurrent.futures
root=None
sources=[
('solo','Foster_-_Schumann-Heink_-_Old_Folks_at_Home_(rec._1918).ogg','92b23eff07dd3493eaa0eadf0f69909bbfd0f53b','YouTube-derived archival 1918 PD'),
('chorus','Down_the_Field_(1)_Yale_Songs_Medley_Shannon_Four_(1922).ogg','9154571016967fd64a785fdaa4c4a049b6d31f49','YouTube-derived archival 1922 PD'),
('piano','Felix_Arndt_"From_Soup_to_Nuts"_(February_20,_1914)_Victor_17558_=_ragtime_composer_of_"Nola"_piano.ogg','bf8c57d524422c569eb3fdbcba3ef2df519606e5','YouTube-derived archival 1914 PD instrumental'),
('arirang','Arirang.ogg','c11a1f9f5512c86c327ff980f419cd03e7097660','US Army official PD chorus 2005'),
('arirang_strings','Arirang_(USAS).ogg','47a9aaad664be10cc87d11d31a5ad1ab035bf252','US Army official PD tenor strings 2007')]
def get(row):
 key,name,expected,license=row
 h=hashlib.md5(name.encode()).hexdigest();url=f'https://upload.wikimedia.org/wikipedia/commons/{h[0]}/{h[:2]}/'+urllib.parse.quote(name)
 p=root/(key+'.ogg')
 if not p.exists():
  b=urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':'WkHush research benchmark/1.0 (public-domain audio validation)'}),timeout=45).read()
  assert hashlib.sha1(b).hexdigest()==expected,(key,hashlib.sha1(b).hexdigest())
  p.write_bytes(b)
 b=p.read_bytes();assert hashlib.sha1(b).hexdigest()==expected
 return dict(id=key,commons='https://commons.wikimedia.org/wiki/File:'+urllib.parse.quote(name),url=url,sha1=expected,sha256=hashlib.sha256(b).hexdigest(),bytes=len(b),rights=license)
if __name__=='__main__':
 import argparse,json
 p=argparse.ArgumentParser(description='Acquire only the five pinned public-domain recordings into a private working directory');p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();root=a.output.resolve();root.mkdir(parents=True,exist_ok=True)
 with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool: rows=list(pool.map(get,sources))
 (root/'inputs.json').write_text(json.dumps(rows,indent=2))
 print(json.dumps(rows,indent=2))
