"""Verify exact already-public original synthetic GitHub artifact, no arbitrary extraction."""
import argparse,hashlib,json,zipfile
from pathlib import Path
import sidecar as s
ARTIFACT=17868302305;RUN=51837589998;REPO=1217003782;HEAD='9ab087cfc8841e312355eac2d3f0238487e23c03'
NAME='pronunciation-rank15-subset';DBNAME=NAME+'.sqlite';REPORT='pronunciation-rank15-report.json'
def verify_metadata(meta):
 w=meta.get('workflow_run',{});s.require(meta.get('id')==ARTIFACT and meta.get('name')==NAME and meta.get('expired') is False and meta.get('size_in_bytes')==358664 and meta.get('digest')=='sha256:'+s.ARCHIVE,'original artifact unavailable or different')
 s.require(w.get('id')==RUN and w.get('repository_id')==REPO and w.get('head_repository_id')==REPO and w.get('head_sha')==HEAD,'artifact run/head/repository mismatch')
def verify_archive(metadata,archive,dest):
 verify_metadata(json.loads(metadata.read_bytes()));s.require(archive.stat().st_size==358664 and s.sha(archive.read_bytes())==s.ARCHIVE,'archive size/hash mismatch')
 with zipfile.ZipFile(archive) as z:
  infos=z.infolist();s.require(len(infos)==2 and {i.filename for i in infos}=={DBNAME,REPORT},'unexpected artifact entries')
  s.require(z.getinfo(DBNAME).file_size==983040 and z.getinfo(REPORT).file_size<=65536,'entry bounds')
  db=z.read(DBNAME);report=json.loads(z.read(REPORT))
 s.require(s.sha(db)==s.BANK and report.get('database_sha256')==s.BANK and report.get('manifest_sha256')==s.LABELS_SHA and report.get('rows')==2640 and report.get('canonical_ids')==264 and report.get('toolchain',{}).get('packages')==s.PKG,'original artifact report/database mismatch')
 with dest.open('xb') as f:f.write(db)
 try:s.load_original(dest)
 except BaseException:dest.unlink();raise
 print('Exact prior synthetic artifact verified (2640 original rows, no PCM)')
def main():
 p=argparse.ArgumentParser();p.add_argument('--metadata',type=Path,required=True);p.add_argument('--archive',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();verify_archive(a.metadata,a.archive,a.output)
if __name__=='__main__':main()
