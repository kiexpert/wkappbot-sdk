"""Review-only representative selection and independent machine-TTS QA.

Provisional feature chunks are not durable dictionary imports. Final output is
selected representatives only; all raw PCM stays in process. Distances are a
research acoustic proxy, not a calibrated human speech recognizer.
"""
import argparse,hashlib,json,sqlite3,time
from pathlib import Path
import numpy as np
from runner import Extract,spectra,synth,sha,VERSION,source_id,ESPEAK_SHA,RANK_SHA,ONSET_SHA,EXTRACT_SHA
from catalog import PILOT_MANIFEST,verify_feature_core,file_sha,req
MAX_RANK=32768
BITS=np.array([i.bit_count() for i in range(MAX_RANK)],dtype=np.uint8)

def decode(blobs):
 raw=np.frombuffer(b''.join(blobs),dtype='u1').reshape(-1,192)
 rank=raw[:,:48].copy().view('<u2')
 pack=raw[:,48:144]
 rise=np.stack([pack>>4,pack&15],axis=-1).reshape(-1,192)
 return rank,rise,raw[:,144:].copy()

def valid_feature(blob):
 if len(blob)!=192:return False
 rank,on,sp=decode([blob])
 if np.any(rank>=MAX_RANK):return False
 # rank15 is five unique ranked band IDs in each sample.
 for token in rank[0]:
  if len({(int(token)>>(3*k))&7 for k in range(5)})!=5:return False
 return np.any(on) and np.any(sp)

def distances(q,bank):
 """Fixed normalized weighted rank bit, onset and spectral L1 proxy [0,1]."""
 a,b,c=q;x,y,z=bank
 rank=BITS[np.bitwise_xor(a,x)].sum(1,dtype='u4')/(24*15)
 onset=np.abs(b.astype('i2')-y.astype('i2')).sum(1)/(192*15)
 spectral=np.abs(c.astype('i2')-z.astype('i2')).sum(1)/(48*255)
 return .5*rank+.3*onset+.2*spectral

def pilot_radius(manifest,root):
 """Frozen prior independent recipe split, radius p90 nearest of dev only."""
 req(file_sha(manifest)==PILOT_MANIFEST,'wrong frozen dev manifest')
 m=json.loads(manifest.read_text());rows=[]
 for s in m['shards']:
  paths=list(root.rglob(s['asset_name']));req(len(paths)==1,'missing/duplicate dev chunk')
  p=paths[0];req(file_sha(p)==s['sha256'],'dev chunk hash mismatch')
  d=sqlite3.connect(p.resolve().as_uri()+'?mode=ro',uri=True)
  rows.extend(d.execute("SELECT recipe,data FROM attempt JOIN feature ON feature.hash=attempt.feature_sha WHERE status='ok' ORDER BY recipe"));d.close()
 req(len(rows)==100 and {x[0] for x in rows}==set(range(100)),'dev recipe coverage mismatch')
 train=[b for k,b in rows if k%5!=0 and valid_feature(b)]
 dev=[b for k,b in rows if k%5==0 and valid_feature(b)]
 req(len(train)>=60 and len(dev)>=15,'insufficient structurally valid dev')
 bank=decode(train)
 ds=[float(distances(tuple(x[0] for x in decode([b])),bank).min()) for b in dev]
 radius=float(np.quantile(ds,.9,method='higher'))
 req(0<radius<.5,'invalid dev radius')
 baseline=sum(x<=radius for x in ds);variants=[]
 # Predeclared regional compression policies; use prior known recipe-dev only.
 for factor in (1.0,.75,.5,.25):
  cr=radius*factor;indices,_=cover(train,cr);selected=decode([train[i] for i in indices])
  covered=sum(float(distances(tuple(x[0] for x in decode([q])),selected).min())<=radius for q in dev)
  variants.append({'factor':factor,'cover_radius':cr,'representatives':len(indices),'dev_covered':covered})
 viable=[q for q in variants if q['dev_covered']>=baseline]
 # A no-pruning fallback retains all regional candidates if none pass.
 best=min(viable,key=lambda q:(q['representatives'],-q['cover_radius'])) if viable else {'factor':0,'cover_radius':0.0,'representatives':len(train),'dev_covered':baseline}
 return radius,{'train':len(train),'dev':len(dev),'radius':radius,'cover_radius':best['cover_radius'],'dev_covered':baseline,'variants':variants,'selected_policy':best,'policy':'query radius p90 higher nearest train; regional radius chosen from predeclared factors by known prior pilot recipe-dev noninferiority only, no official heldout tuning'}

def cover(blobs,radius):
 """Greedy deterministic maximum newly-covered observations; no fixed quota."""
 if not blobs:return [],[]
 bank=decode(blobs);n=len(blobs)
 adj=np.stack([distances(tuple(x[i] for x in bank),bank)<=radius for i in range(n)])
 remain=np.ones(n,dtype=bool);selected=[];counts=[]
 while remain.any():
  gains=(adj&remain[None,:]).sum(1);j=int(np.argmax(gains))
  req(gains[j]>0,'coverage graph broken')
  selected.append(j);counts.append(int(gains[j]));remain &= ~adj[j]
 return selected,counts

def load_provisional(shards,catalog):
 """Exact cross-label PCM/feature collisions are metadata-only, not candidates."""
 d=sqlite3.connect(catalog.resolve().as_uri()+'?mode=ro',uri=True)
 obs=list(d.execute("SELECT slot,canonical,recipe,chunk,pcm,feature FROM obs WHERE status='ok' ORDER BY slot"))
 all_pcm={r[4].hex() for r in obs};bad_pcm={r[0] for r in d.execute('SELECT hash FROM pcm WHERE ambiguous')}
 bad_feature={r[0] for r in d.execute('SELECT hash FROM feature WHERE ambiguous')}
 d.close()
 paths=list(shards.rglob('*.sqlite'));features={};by_chunk={}
 for p in paths:
  c=sqlite3.connect(p.resolve().as_uri()+'?mode=ro',uri=True);m=dict(c.execute('SELECT * FROM metadata'));j=int(m['shard'])
  req(j not in by_chunk,'duplicate provisional chunk')
  by_chunk[j]=True
  for h,b in c.execute('SELECT hash,data FROM feature'):
   req(sha(b)==h,'provisional feature SHA mismatch')
   if h in features:req(features[h]==b,'conflicting feature bytes')
   features[h]=b
  c.close()
 groups={};ambiguity={};counts={'successful_observations':len(obs),'cross_label_ambiguous':0,'structurally_invalid':0,'exact_feature_redundant':0,'eligible_distinct':0}
 eligible_obs=0;seen=set();frequency={}
 for slot,label,recipe,chunk,ph,fh in obs:
  blob=features[fh.hex()]
  if ph in bad_pcm or fh in bad_feature:
   counts['cross_label_ambiguous']+=1
   item=ambiguity.setdefault(fh,(blob if valid_feature(blob) else None,{}))
   item[1][label]=item[1].get(label,0)+1
   continue
  if not valid_feature(blob):counts['structurally_invalid']+=1;continue
  eligible_obs+=1;key=(label,fh)
  frequency[key]=frequency.get(key,0)+1
  if key in seen:counts['exact_feature_redundant']+=1;continue
  seen.add(key);groups.setdefault(label,[]).append((slot,label,recipe,chunk,ph,fh,blob));counts['eligible_distinct']+=1
 counts['eligible_observations']=eligible_obs
 return groups,counts,all_pcm,frequency,ambiguity

def select(groups,radius,frequency):
 selected=[];covered=0;represented=0
 for label,rows in sorted(groups.items()):
  chosen,counts=cover([r[-1] for r in rows],radius)
  req(sum(counts)==len(rows),'uncovered structural candidate')
  if chosen:represented+=1
  # Weighted exact duplicate observations remain metadata only. Assign to first
  # covering representative in stable greedy order, preserving count not blobs.
  bank=decode([r[-1] for r in rows]);remain=np.ones(len(rows),dtype=bool)
  for j in chosen:
   ds=distances(tuple(x[j] for x in bank),bank)
   mask=(ds<=radius)&remain
   n=sum(frequency[(label,rows[i][5])] for i in np.flatnonzero(mask))
   selected.append((rows[j],int(mask.sum()),n,float(ds[mask].max()),float(ds[mask].mean())));covered+=n;remain &= ~mask
 return selected,{'represented_labels':represented,'selected_representatives':len(selected),'covered_eligible_observations':covered,'covered_eligible_distinct':sum(x[1] for x in selected)}

def probe_queries(dep,all_pcm):
 """Disjoint recipe speed/pitch, no target text or alignment used in comparator."""
 labels=sorted({0xac00+(i*173)%11172 for i in range(64)})
 entries=[]
 for i,c in enumerate(labels):
  entries.append({'id':f'K{i}','text':chr(c),'voice':'ko+m3' if i%2==0 else 'ko+whisperf','speed':173 if i%2==0 else 215,'pitch':57 if i%2==0 else 63})
 # Out of vocabulary means not an isolated modern Hangul label.
 oov=['가나다','서버','클라우드','문장','안녕하세요','abc','cat','blue','double u','hello','123','Kubernetes']
 for i,t in enumerate(oov):entries.append({'id':f'O{i}','text':t,'voice':'ko+m3' if i<5 else 'en-us','speed':173,'pitch':57})
 out=[];ext=Extract(dep)
 def one(i,pcm):
  if pcm is None:return (i,None,False)
  if sha(pcm.tobytes()) in all_pcm:return (i,None,True)
  r=ext.get(np.pad(pcm,(3200,3200)))
  feat=r+spectra(pcm) if r is not None else None
  return (i,feat if feat and valid_feature(feat) else None,False)
 try:
  for i,pcm,_,err in synth(entries,dep):out.append(one(i,pcm))
  rng=np.random.default_rng(260126)
  for i in range(4):
   pcm=np.zeros(4800,dtype='<i2') if i==0 else np.rint(rng.normal(0,50*i,4800)).clip(-32768,32767).astype('<i2')
   out.append(one(f'N{i}',pcm));pcm.fill(0)
  ext.close()
 except BaseException:
  if ext.p.poll() is None:ext.p.kill();ext.p.wait()
  raise
 return [(labels[int(i[1:])] if i.startswith('K') else None,b,leak) for i,b,leak in out]

def evaluate(queries,rows,radius):
 if not rows:return {'known':sum(x[0] is not None for x in queries),'known_nonleak':0,'known_top1':0,'known_top5':0,'known_within_radius':0,'oov':sum(x[0] is None for x in queries),'oov_rejected':0}
 bank=decode([z[-1] for z in rows]);lab=np.array([z[1] for z in rows])
 labels,idx=np.unique(lab,return_inverse=True)
 result=dict.fromkeys(('known','known_nonleak','known_top1','known_top5','known_within_radius','known_correct_within_radius','known_wrong_candidate','known_unavailable','oov','oov_nonleak','oov_rejected','oov_false_candidate','leak_excluded'),0)
 for target,feat,leak in queries:
  prefix='known' if target is not None else 'oov';result[prefix]+=1
  if leak:result['leak_excluded']+=1;continue
  result[prefix+'_nonleak']+=1
  if feat is None:
   result['known_unavailable' if target is not None else 'oov_rejected']+=1;continue
  dist=distances(tuple(x[0] for x in decode([feat])),bank)
  best=np.full(len(labels),np.inf);np.minimum.at(best,idx,dist)
  d=float(best.min());ties=labels[best==d]
  unique=len(ties)==1
  if target is None:result['oov_rejected' if d>radius or not unique else 'oov_false_candidate']+=1;continue
  if unique and d<=radius and ties[0]!=target:result['known_wrong_candidate']+=1
  hits=np.flatnonzero(labels==target)
  if not len(hits):continue
  td=best[hits[0]]
  result['known_top1']+=int(unique and ties[0]==target)
  result['known_top5']+=int((best<=td).sum()<=5)
  result['known_within_radius']+=int(td<=radius)
  result['known_correct_within_radius']+=int(unique and ties[0]==target and d<=radius)
 return result

def evaluation_gate(a,b):
 return bool(a.get('known_nonleak',0)>=50 and b.get('known_nonleak',0)==a.get('known_nonleak',0)
  and b.get('known_top1',0)>=a.get('known_top1',0)-1 and b.get('known_top5',0)>=a.get('known_top5',0)-2
  and b.get('known_within_radius',0)>=a.get('known_within_radius',0)-2
  and b.get('known_correct_within_radius',0)>=max(1,a.get('known_correct_within_radius',0)-1)
  and 100*b.get('known_top1',0)>=80*b.get('known_nonleak',0)
  and 100*b.get('known_correct_within_radius',0)>=80*b.get('known_nonleak',0)
  and b.get('known_wrong_candidate',1)==0
  and b.get('oov_nonleak',0)>=12 and b.get('oov_false_candidate',1)==0)

def verification_counts(queries,rows,radius):
 counts={r[0]:0 for r in rows}
 if not rows:return counts
 bank=decode([r[-1] for r in rows])
 for target,feat,leak in queries:
  if target is None or feat is None or leak:continue
  d=distances(tuple(x[0] for x in decode([feat])),bank)
  near=np.flatnonzero(d==d.min())
  # No forced representative or label when equally close, even within one label.
  if len(near)==1 and d[near[0]]<=radius and rows[near[0]][1]==target:counts[rows[near[0]][0]]+=1
 return counts

def finalize(shards,catalog,manifest,dev_manifest,dev_chunks,dep,out):
 verify_feature_core();radius,dev=pilot_radius(dev_manifest,dev_chunks)
 m=json.loads(manifest.read_text());req(m['stage']=='qualification' and m['source_id']==source_id(),'wrong qualification manifest')
 req(file_sha(catalog)==m['catalog_sha256'],'catalog digest mismatch')
 req(m.get('partition')=='residue-v2' and all(m.get(k)==v for k,v in {'engine_sha':ESPEAK_SHA,'rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA}.items()) and len(m.get('extract_binary_sha',''))==64 and all(x in '0123456789abcdef' for x in m['extract_binary_sha']),'missing or mismatched exact source/runtime provenance')
 req(file_sha(dep/'extract.jar')==m['extract_binary_sha'],'heldout extractor binary differs from collection runtime')
 groups,counts,all_pcm,freq,ambiguity=load_provisional(shards,catalog)
 cover_radius=dev.get('cover_radius',radius)
 chosen,coverage=select(groups,cover_radius,freq)
 req(coverage['covered_eligible_observations']==counts['eligible_observations'],'eligible coverage lost')
 queries=probe_queries(dep,all_pcm)
 complete=[r for v in groups.values() for r in v];representatives=[x[0] for x in chosen]
 a=evaluate(queries,complete,radius);b=evaluate(queries,representatives,radius);gate=bool(m['quality_gate']) and evaluation_gate(a,b)
 verified=verification_counts(queries,representatives,radius)
 if out.exists():raise FileExistsError(out)
 db=sqlite3.connect(out)
 db.executescript("""CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL);
 CREATE TABLE representative(slot INTEGER PRIMARY KEY,canonical INTEGER,recipe INTEGER,chunk INTEGER,pcm_sha BLOB,feature_sha BLOB,data BLOB CHECK(length(data)=192),covered_distinct INTEGER,covered_observations INTEGER,max_distance REAL,mean_distance REAL,verification_count INTEGER,confidence REAL CHECK(confidence IS NULL),status TEXT CHECK(status IN ('representative','collected_candidate')),review_only INTEGER CHECK(review_only=1));
 CREATE TABLE ambiguity_class(feature_sha BLOB PRIMARY KEY,data BLOB CHECK(data IS NULL OR length(data)=192),status TEXT CHECK(status='ambiguous'),review_only INTEGER CHECK(review_only=1));
 CREATE TABLE ambiguity_label(feature_sha BLOB REFERENCES ambiguity_class(feature_sha),canonical INTEGER,observations INTEGER,PRIMARY KEY(feature_sha,canonical));
 CREATE TABLE status_count(status TEXT,reason TEXT,count INTEGER,PRIMARY KEY(status,reason));""")
 rep_count=sum(gate and verified[r[0]]>0 for r,_,_,_,_ in chosen)
 db.executemany('INSERT INTO representative VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,1)',[(*r[:6],r[6],n,obs,md,avg,verified[r[0]],None,'representative' if gate and verified[r[0]]>0 else 'collected_candidate') for r,n,obs,md,avg in chosen])
 db.executemany('INSERT INTO status_count VALUES (?,?,?)',[('representative','independently_verified_and_global_gate',rep_count),('collected_candidate','selected_review_only_unqualified',len(chosen)-rep_count),('standard','new_standard_created',0),('ambiguous','exact_cross_label_observations',counts['cross_label_ambiguous']),('excluded','structurally_invalid',counts['structurally_invalid']),('excluded','exact_feature_duplicate',counts['exact_feature_redundant']),('excluded','covered_redundant_region_member',counts['eligible_distinct']-len(chosen))]+[('excluded',k,v) for k,v in m['status_counts'].items() if k!='ok'])
 for h,(blob,ls) in sorted(ambiguity.items()):
  req(len(ls)>=2,'ambiguous feature class missing cross-label evidence')
  db.execute('INSERT INTO ambiguity_class VALUES (?,?,?,1)',(h,blob,'ambiguous'))
  db.executemany('INSERT INTO ambiguity_label VALUES (?,?,?)',[(h,k,n) for k,n in sorted(ls.items())])
 db.executemany('INSERT INTO metadata VALUES (?,?)',{'schema':VERSION,'source_id':source_id(),'selection':'greedy-max-coverage-v1','query_radius':str(radius),'coverage_radius':str(cover_radius),'review_only':'true','raw_output':'0','promotion':'0','prior_standard_changed':'false','qualification_status_schema':'v1:standard/representative/collected_candidate/ambiguous/excluded','canonical_relationship':'immutable Unicode standard label; no new acoustic standard','confidence':'uncalibrated null; independent verification_count separate','qualification_gate':str(gate).lower(),'partition':m['partition'],'engine_sha':m['engine_sha'],'rank_source_sha':m['rank_source_sha'],'onset_source_sha':m['onset_source_sha'],'extract_source_sha':m['extract_source_sha'],'extract_binary_sha':m['extract_binary_sha']}.items())
 db.commit();req(db.execute('PRAGMA integrity_check').fetchone()==('ok',),'selected DB integrity');db.close()
 m['selection']={'policy':dev,'counts':counts,**coverage,'ambiguity_classes':len(ambiguity),'ambiguity_valid_feature_classes':sum(x[0] is not None for x in ambiguity.values()),'ambiguity_label_links':sum(len(x[1]) for x in ambiguity.values()),'ambiguity_scope':'exact synthetic cross-label waveform/feature equivalence; not verified human homophone; no forced unique label','redundant_distinct_removed':counts['eligible_distinct']-coverage['selected_representatives'],'selected_db_sha256':file_sha(out),'selected_db_bytes':out.stat().st_size,'prior_verified_refs_changed':0,'heldout_scope':'64 independent requested machine voice/rate/pitch recipes, plus 12 non-isolated labels and 4 generated nonspeech; no human accuracy or autoaccept','all_eligible':a,'representatives':b,'noninferiority_gate':'independent known top1 and correct radius-match both >=80%; top1 and correct match no worse by >1, top5/radius coverage no worse by >2; zero wrong known/OOV candidates, >=50 known and >=12 OOV nonleak; aggregate quality AND selection gate; per-region verification_count>0; no automatic import'}
 # This is a research gate for further scaling only, not runtime activation.
 m['selection_gate']=evaluation_gate(a,b)
 m['selection_status']='qualified_review_candidate' if gate else 'provisional_archive_only'
 m['active_import_allowed']=False
 m['selection']['representative_status_count']=rep_count
 m['selection']['collected_candidate_status_count']=len(chosen)-rep_count
 m['selection']['independently_verified_representatives']=sum(x>0 for x in verified.values())
 m['selection']['independent_verification_count']=sum(verified.values())
 m['qualification_review_gate']=bool(m['quality_gate'] and m['selection_gate'])
 manifest.write_text(json.dumps(m,indent=2,sort_keys=True))
 print(json.dumps(m['selection'],sort_keys=True))

def main():
 p=argparse.ArgumentParser()
 for n in ('shards','catalog','manifest','dev-manifest','dev-chunks','deps','output'):p.add_argument('--'+n,type=Path,required=True)
 x=p.parse_args();finalize(x.shards,x.catalog,x.manifest,x.dev_manifest,x.dev_chunks,x.deps,x.output)
if __name__=='__main__':main()
