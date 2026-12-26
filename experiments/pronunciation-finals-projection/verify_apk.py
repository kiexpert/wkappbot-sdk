"""Read-only exact experimental finals asset verification for future APK QA."""
import hashlib, pathlib, sys, zipfile
NAME='finals-public-experimental-compact-v1.zip'
PREFIX='assets/dictation-finals-experimental/'
SHA='4a2dea6a77c1e87488fce3a80addc1aa102da2198ae36a5c52659fbc6144ea5f'
def verify(apk,source):
 data=source.read_bytes();assert len(data)==2455303 and hashlib.sha256(data).hexdigest()==SHA
 with zipfile.ZipFile(apk) as z:
  names=[x for x in z.namelist() if x.startswith(PREFIX) and not x.endswith('/')];assert names==[PREFIX+NAME]
  assert z.read(PREFIX+NAME)==data
 print('PASS exact public synthetic finals experimental APK asset; not a recognition or runtime claim')
if __name__=='__main__':
 assert len(sys.argv)==3,'usage: verify_apk.py APK SOURCE_ZIP';verify(pathlib.Path(sys.argv[1]),pathlib.Path(sys.argv[2]))
