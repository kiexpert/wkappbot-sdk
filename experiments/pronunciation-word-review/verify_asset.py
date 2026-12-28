"""Standalone review asset structural/provenance check; no external deps or audio."""
import argparse,hashlib,json,sqlite3,struct,math
from pathlib import Path
DIM=324
VERSIONS={'rank15-original-source-a970dc7e':'rank','band-onset-pooled24x8-source-e78b33fd':'rise','spectral-landmark-324-f64-v1':'spectral'}
def sha(x):return hashlib.sha256(x).hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--asset',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--fixture',type=Path);q=p.parse_args();m=json.loads(q.manifest.read_text());assert sha(q.asset.read_bytes())==m['asset_sha256'] and m['holdout_rows']==m['raw_audio_rows']==m['canonical_user_data_rows']==m['auto_accept']==0
 c=sqlite3.connect(q.asset.resolve().as_uri()+'?mode=ro',uri=True);c.execute('pragma query_only=on');assert c.execute('pragma integrity_check').fetchone()==('ok',) and not c.execute('pragma foreign_key_check').fetchall() and c.execute('pragma user_version').fetchone()==(1,);assert set(dict(c.execute('select version,count(*) from feature_object group by version')))==set(VERSIONS)
 for ver,h,b in c.execute('select * from feature_object'):
  assert sha(b)==h
  if VERSIONS[ver]=='rank':assert 2<=len(b)<=256 and len(b)%2==0 and all(v<32768 and len({(v>>j)&7 for j in (12,9,6,3,0)})==5 for (v,) in struct.iter_unpack('<H',b))
  elif VERSIONS[ver]=='rise':assert len(b)==192 and max(b)<=15
  else:assert len(b)==DIM*8 and all(math.isfinite(x) for x in struct.unpack('<324d',b))
 assert c.execute('select count(*),sum(auto_accept),sum(human_confirmed) from reference').fetchone()==(1352,0,0);assert c.execute('select count(*),sum(canonical_user_label) from label').fetchone()==(49,0);assert c.execute('select count(*) from approved_trend16_review').fetchone()==(96,);assert c.execute('select count(*) from experimental_word_review').fetchone()==(1352,);assert c.execute('select count(*) from ambiguity_group where auto_mapping<>0').fetchone()==(0,)
 mean,scale,mh,sh=c.execute('select mean_le_f64,scale_le_f64,mean_sha256,scale_sha256 from normalizer').fetchone();assert sha(mean)==mh and sha(scale)==sh;mu=struct.unpack('<324d',mean);sd=struct.unpack('<324d',scale);assert all(math.isfinite(x) for x in mu) and all(math.isfinite(x) and x>0 for x in sd)
 rows=c.execute('select text,landmark_le_f64 from approved_trend16_review order by id').fetchall();assert len({x[0] for x in rows})==16;assert all(len(x[1])==DIM*8 for x in rows)
 # Non-holdout scoring fixture using one retained training vector; no new accuracy claim.
 query=rows[0][1];qq=[(a-b)/d for a,b,d in zip(struct.unpack('<324d',query),mu,sd)];cost={}
 for label,vector in rows:
  z=[(a-b)/d for a,b,d in zip(struct.unpack('<324d',vector),mu,sd)];v=sum(abs(a-b) for a,b in zip(qq,z));cost[label]=min(cost.get(label,v),v)
 assert min(cost.values())==0.0 and rows[0][0] in [l for l,v in cost.items() if v==0.0]
 if q.fixture:
  # Simple binary input consumed by host Kotlin scorer; training vector only, never bundled in app.
  with q.fixture.open('wb') as f:
   f.write(struct.pack('>I',len(rows)));f.write(mean);f.write(scale);f.write(query)
   for label,vector in rows:
    b=label.encode();f.write(struct.pack('>I',len(b)));f.write(b);f.write(vector)
   f.write(struct.pack('>I',len(cost)))
   for label,value in sorted(cost.items()):
    b=label.encode();f.write(struct.pack('>I',len(b)));f.write(b);f.write(struct.pack('>d',value))
 try:c.execute('delete from reference')
 except sqlite3.OperationalError:pass
 else:raise AssertionError('read-only guard failed')
 c.close();print('review asset verified: 49 labels,1352 provenance links,96 approved machine-ref view, read-only, all encodings/digests and no automatic acceptance')
if __name__=='__main__':main()
