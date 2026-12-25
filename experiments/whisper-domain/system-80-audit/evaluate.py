"""Audit existing deterministic search without model calls or automatic acceptance."""
import argparse,csv,hashlib,json,pathlib,sqlite3,statistics,subprocess,sys,tempfile,time
from collections import Counter
import numpy as np
DB_HASH='cedf950525e1640c7569aec924d985073077c7cc9f34105e55cc9320bb3903b0'
PINNED_HUMAN={ord('강'):'32b9da05ea989e978a2e2cba5728eb604203daaea897d71ef6e2937f3d43497b',ord('구'):'9b24fe10c81060c66c8034305e7e5c4d4fd491b9e941994a9234df6820588d11',ord('문'):'4bff8f72432db0351346bb31c53c49b7129e1413457edd0cd635619bcfe0b5fb',ord('잎'):'8e226c2a178ee4904a685188cc8f3aed37f57a156dff7d86bbc549792a39cbd1',ord('차'):'cf184350b1718d18b56580d46497afdcd39ad81e0d9362cc1ba3ea3837e30515'}
EPS=1e-7
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def rank_info(cp,ids,scores,target):
 labels=cp[ids]
 if not len(ids):return {'candidate_count':0,'top1_guaranteed':False,'top5_guaranteed':False,'top1_unique':False,'target_in_shortlist':False}
 tied=np.flatnonzero(scores<=scores[0]+EPS)
 target_pos=np.flatnonzero(labels==target)
 hi=None;lo=None
 if len(target_pos):
  s=scores[target_pos[0]]
  lo=1+int(np.sum(scores<s-EPS));hi=int(np.sum(scores<=s+EPS))
 return {'candidate_count':len(ids),'top1_tie_count':len(tied),'top1_unique':len(tied)==1,'target_in_shortlist':bool(len(target_pos)),'rank_interval':[lo,hi] if lo else None,'first_cp':int(labels[0]),'top1_guaranteed':bool(hi==1),'top5_guaranteed':bool(hi and hi<=5),'top5_possible':bool(lo and lo<=5),'first_error':int(labels[0]!=target),'margin':float(scores[1]-scores[0]) if len(ids)>1 else None}
def summary(rows,key):
 rs=[r[key] for r in rows];n=len(rs);known=sum(r[key]['in_vocab'] for r in rows)
 return {'n':n,'in_vocab':known,'candidate_rows':sum(x['compact']['candidate_count']>0 for x in rs),'guaranteed_top1':sum(x['compact']['top1_guaranteed'] for x in rs),'guaranteed_top5':sum(x['compact']['top5_guaranteed'] for x in rs),'full_top1':sum(x['spectral_full']['top1_guaranteed'] for x in rs),'full_top5':sum(x['spectral_full']['top5_guaranteed'] for x in rs),'hypothetical_forced_single_char_errors':sum(x['compact']['first_error'] for x in rs),'unique_agreement_review_eligible':sum(x['agreement_unique_review'] for x in rs),'unique_agreement_correct':sum(x['agreement_unique_review'] and x['compact']['top1_guaranteed'] for x in rs),'accepted':0,'abstention':n,'total_input_duration_s':sum(x['input_duration_s'] for x in rs),'total_host_wall_s':sum(x['wall_s'] for x in rs),'aggregate_rtf':sum(x['wall_s'] for x in rs)/sum(x['input_duration_s'] for x in rs),'median_host_wall_s':statistics.median(x['wall_s'] for x in rs),'median_rtf':statistics.median(x['rtf'] for x in rs),'total_excess_s':sum(x['excess_s'] for x in rs)}
def main():
 p=argparse.ArgumentParser();p.add_argument('--db',required=True,type=pathlib.Path);p.add_argument('--public-dir',required=True,type=pathlib.Path);p.add_argument('--output',required=True,type=pathlib.Path);a=p.parse_args();assert not a.output.exists()
 root=pathlib.Path(__file__).resolve().parents[2];dep=root/'dictation-v3-pipeline/portable-deps'
 # These are the official checked-out source modules, not caller-supplied dependency roots.
 sys.path.insert(0,str(dep/'feature'));sys.path.insert(0,str(dep/'pilot/phase4'))
 from pattern_search import Search
 from full_compact_index import write_index,FullIndex
 from compact_token_v2 import CompactSearch,pack,encode
 from build_fast import wav
 assert sha(a.db)==DB_HASH
 sources=json.loads((a.public_dir/'manifest.json').read_text());assert len(sources)==5 and {r['codepoint']:r['source_sha256'] for r in sources}==PINNED_HUMAN
 assert all(sha(a.public_dir/r['file'])==r['source_sha256'] and r['license']=='CC0-1.0' for r in sources)
 rank_file=root/'pronunciation-tts/priority.csv';cp=[int(r['cp']) for r in csv.DictReader(rank_file.open()) if r['frequency_rank'] and 1<=int(r['frequency_rank'])<=399];assert len(cp)==399
 with tempfile.TemporaryDirectory() as td:
  temp=pathlib.Path(td);sub=temp/'sub.sqlite';index=temp/'full.idx'
  with sqlite3.connect(sub) as c:
   c.execute('ATTACH DATABASE ? AS full',(str(a.db.resolve()),))
   c.execute('CREATE TABLE stable_candidate AS SELECT * FROM full.stable_candidate WHERE cp IN ('+','.join('?' for _ in cp)+')',cp)
  st=time.perf_counter();full=Search(a.db);head,bits=write_index(full,a.db,index);full_compact=FullIndex(index,DB_HASH);full_setup=time.perf_counter()-st
  st=time.perf_counter();small=Search(sub);small_compact=CompactSearch(small);small_setup=time.perf_counter()-st
  assert len(full.cp)==11172 and len(small.cp)==399
  report={'status':'partial','source_checkout':subprocess.check_output(['git','-C',str(root.parent),'rev-parse','HEAD'],text=True).strip(),'reference_db_sha256':DB_HASH,'priority_sha256':sha(rank_file),'source_provenance':'CC0 isolated Korean public samples already used in earlier independent human holdout; not new speakers or new clips; synthetic reference only','numpy':np.__version__,'reference_sizes':{'full':len(full.cp),'top399':len(small.cp)},'setup_s':{'full':full_setup,'top399':small_setup},'full_index_sha256':sha(index),'full_index_unique_tokens':len({r.tobytes() for r in bits}),'policy':'review-only; all abstain from acceptance. Diagnostic gate unique top1 in both full spectral and compact rerank and same first codepoint (not calibrated).','rows':[]}
  for r in sources:
   target=r['codepoint'];row={'codepoint':target,'source_page':r['source_page'],'source_sha256':r['source_sha256']}
   for key,engine,compact in [('top399',small,small_compact),('full',full,full_compact)]:
    st=time.perf_counter();out=temp/'query.wav'
    subprocess.run(['ffmpeg','-nostdin','-y','-v','error','-i',str(a.public_dir/r['file']),'-ar','16000','-ac','1','-c:a','pcm_s16le',str(out)],check=True)
    sr,samples=wav(out);assert sr==16000;dur=len(samples)/sr
    pre=time.perf_counter();q=engine.prepare(out);token=encode(pack(q));feature=time.perf_counter()-pre
    lookup=time.perf_counter();ids=compact.shortlist(token,32);s=.65*engine.dist(0,q[0],ids)+.35*engine.dist(1,q[1],ids);order=np.lexsort((engine.cp[ids],s));cr=rank_info(engine.cp,ids[order],s[order],target);compact_s=time.perf_counter()-lookup
    lookup=time.perf_counter();ids,s=engine.scores(q,shortlist=len(engine.cp));fr=rank_info(engine.cp,ids,s,target);full_s=time.perf_counter()-lookup
    wall=time.perf_counter()-st
    row[key]={'input_duration_s':dur,'wall_s':wall,'rtf':wall/dur,'excess_s':max(0.,wall-dur),'feature_s':feature,'compact_lookup_s':compact_s,'full_spectral_lookup_s':full_s,'compact':cr,'spectral_full':fr,'in_vocab':bool(target in engine.cp),'agreement_unique_review':cr['top1_unique'] and fr['top1_unique'] and cr['first_cp']==fr['first_cp'],'accepted':False}
   report['rows'].append(row)
   a.output.with_name('checkpoint.json').write_text(json.dumps(report,indent=2)+'\n')
   print(target,[(k,row[k]['compact']['top1_guaranteed'],row[k]['compact']['top5_guaranteed'],row[k]['agreement_unique_review'],row[k]['wall_s']) for k in ('top399','full')],flush=True)
  report['status']='complete';report['aggregate']={k:summary(report['rows'],k) for k in ('top399','full')}
  a.output.write_text(json.dumps(report,indent=2)+'\n')
if __name__=='__main__':main()
