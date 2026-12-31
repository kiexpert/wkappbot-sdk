from pathlib import Path
import sqlite3,json,hashlib
from contextlib import closing
import rank15_core as r
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
def main(P):
 assert H(P.read_bytes())=='22b2f439e891cf7dfb9499051d3804777a01692a7dba6a92bce42f4416c17cb4'
 with closing(sqlite3.connect(P.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)) as c:
  assert c.execute('select count(*) from tokens').fetchone()==(118082,)
  source=set();pcm=set();frames=set()
  for b,p,e in c.execute('select frames_blob,pcm_sha256,extra from tokens'):
   frames.add(H(b))
   if p:pcm.add(p)
   if e:
    x=json.loads(e)
    if isinstance(x,dict):
     for k,v in x.items():
      if isinstance(v,str)and len(v)==64:
       if 'source' in k and 'sha' in k:source.add(v)
       if 'pcm' in k and 'sha' in k:pcm.add(v)
  z=json.loads((D/'candidates.json').read_text());a=z['sources'];o=[q for x in a for q in x['observations']];v=[q for q in o if q['valid']]
  for q in o:assert bool(r.valid_sequence(q['codes']))==q['valid']and H(r.pack_codes(q['codes']))==q['rank_sha']and not q['autoaccept']and not q['standard']and q['confirmed_hits']==0
  sr=[x['source']['source_media_id']for x in a if x['source']['source_sha']in source or x['source']['pcm_sha']in pcm]
  dup=[q for q in v if q['pcm_sha']in pcm or q['rank_sha']in frames]
 result=dict(pool_rows=118082,pool_sha=H(P.read_bytes()),candidate_sha=H((D/'candidates.json').read_bytes()),checked_sources=len(a),checked_observations=len(o),candidate_source_overlap_count=len(sr),candidate_pcm_overlap_count=sum(q['pcm_sha']in pcm for q in v),candidate_frame_overlap_count=sum(q['rank_sha']in frames for q in v),pool_unique_frames=len(frames),pool_known_pcm_hashes=len(pcm),pool_source_sha_fields=len(source),validated_candidate_code_hashes=len(o),eligible_after_full_pool_check=sum(q['candidate_eligible']and q not in dup for q in v)if not sr else None,read_only=True)
 (D/'pool-check.json').write_text(json.dumps(result,indent=2)+'\n');print(result)
 assert not sr and not dup,'full-pool duplicate conflict, retain not import until explicit quarantine'
if __name__=='__main__':
 import argparse
 p=argparse.ArgumentParser(description='Verify exact existing research pool, read-only; explicit run only')
 p.add_argument('--run',action='store_true')
 p.add_argument('--pool',type=Path)
 a=p.parse_args()
 if not a.run:p.print_help()
 elif a.pool is None:p.error('--run requires --pool')
 else:main(a.pool)
