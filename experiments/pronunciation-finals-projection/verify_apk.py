"""Read-only exact experimental finals asset verification for future APK QA."""
import hashlib, pathlib, sys, tempfile, zipfile
NAME='finals-public-experimental-compact-v1.zip'
PREFIX='assets/dictation-finals-experimental/'
SHA='4a2dea6a77c1e87488fce3a80addc1aa102da2198ae36a5c52659fbc6144ea5f'
def verify(apk,source,size=2455303,sha=SHA):
 data=source.read_bytes();assert len(data)==size and hashlib.sha256(data).hexdigest()==sha
 with zipfile.ZipFile(apk) as z:
  names=[x for x in z.namelist() if x.startswith(PREFIX) and not x.endswith('/')];assert names==[PREFIX+NAME]
  assert z.read(PREFIX+NAME)==data
 print('PASS exact public synthetic finals experimental APK asset; not a recognition or runtime claim')
def self_test():
 """No arguments: the same verify() on small generated files; one passes, the others must be refused."""
 data=b'synthetic-finals-fixture'*64;good=hashlib.sha256(data).hexdigest();asset=PREFIX+NAME
 rows=(('matching asset passes',{asset:data},data,True),
       ('missing asset refused',{'assets/other.txt':b'x'},data,False),
       ('extra asset refused',{asset:data,PREFIX+'extra.bin':b'x'},data,False),
       ('altered asset refused',{asset:data[:-1]+b'?'},data,False),
       ('altered source refused',{asset:data},data[:-1]+b'?',False))
 bad=0
 with tempfile.TemporaryDirectory() as d:
  for i,(name,entries,source_bytes,want) in enumerate(rows):
   apk=pathlib.Path(d)/f'{i}.apk';source=pathlib.Path(d)/f'{i}.zip';source.write_bytes(source_bytes)
   with zipfile.ZipFile(apk,'w') as z:
    for entry,content in entries.items():z.writestr(entry,content)
   try:verify(apk,source,len(data),good);got=True
   except AssertionError:got=False
   bad+=got!=want;print(('ok   ' if got==want else 'FAIL ')+name)
 print(f'RESULT {len(rows)-bad}/{len(rows)}')
 return 1 if bad else 0
if __name__=='__main__':
 if len(sys.argv)==1:sys.exit(self_test())
 assert len(sys.argv)==3,'usage: verify_apk.py APK SOURCE_ZIP';verify(pathlib.Path(sys.argv[1]),pathlib.Path(sys.argv[2]))
