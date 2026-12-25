import unittest
import hashlib,json,math,statistics
from pathlib import Path
import numpy as np
from evaluate import rank_info,summary,DB_HASH,PINNED_HUMAN
class Test(unittest.TestCase):
 def test_ties(self):
  x=rank_info(np.array([1,2,3]),np.array([0,1,2]),np.array([.1,.1,.2]),2)
  self.assertFalse(x['top1_guaranteed']);self.assertFalse(x['top1_unique']);self.assertEqual(x['rank_interval'],[1,2])
 def test_oov(self):
  x=rank_info(np.array([1]),np.array([0]),np.array([.1]),2)
  self.assertEqual(x['first_error'],1);self.assertFalse(x['target_in_shortlist'])
class ArchivedReport(unittest.TestCase):
 def setUp(self):
  p=Path(__file__).with_name('report.json')
  b=p.read_bytes()
  self.assertEqual(hashlib.sha256(b).hexdigest(),'c7f12cc9e2e4acba058f08cf60f9b424b2c07964211de23174ce49b97a1dcf8d')
  self.r=json.loads(b)
 def test_provenance_schema(self):
  r=self.r
  self.assertEqual(set(r),{'status','reference_db_sha256','priority_sha256','source_provenance','numpy','reference_sizes','setup_s','full_index_sha256','full_index_unique_tokens','policy','rows','aggregate','source_checkout'})
  self.assertEqual(r['status'],'complete')
  self.assertEqual(r['reference_db_sha256'],DB_HASH)
  self.assertEqual(r['source_checkout'],'fe97e7235733f7b5a286df7e820e2379417ee015')
  self.assertIn('CC0 isolated Korean public samples',r['source_provenance'])
  self.assertIn('synthetic reference only',r['source_provenance'])
  self.assertIn('all abstain from acceptance',r['policy'])
  self.assertEqual(r['reference_sizes'],{'full':11172,'top399':399})
  self.assertEqual(r['full_index_unique_tokens'],4320)
  self.assertEqual(len(r['rows']),5)
  self.assertEqual({x['codepoint']:x['source_sha256'] for x in r['rows']},PINNED_HUMAN)
  for row in r['rows']:
   self.assertEqual(set(row),{'codepoint','source_page','source_sha256','top399','full'})
   self.assertTrue(row['source_page'].startswith('https://commons.wikimedia.org/wiki/File:'))
   for k in ('top399','full'):
    q=row[k]
    self.assertEqual(set(q),{'input_duration_s','wall_s','rtf','excess_s','feature_s','compact_lookup_s','full_spectral_lookup_s','compact','spectral_full','in_vocab','agreement_unique_review','accepted'})
    for rank in (q['compact'],q['spectral_full']):
     self.assertEqual(set(rank),{'candidate_count','top1_tie_count','top1_unique','target_in_shortlist','rank_interval','first_cp','top1_guaranteed','top5_guaranteed','top5_possible','first_error','margin'})
     self.assertEqual(rank['first_error'],int(rank['first_cp']!=row['codepoint']))
     self.assertEqual(rank['top1_unique'],rank['top1_tie_count']==1)
     ri=rank['rank_interval']
     self.assertEqual(rank['target_in_shortlist'],ri is not None)
     self.assertEqual(rank['top1_guaranteed'],bool(ri and ri[1]==1))
     self.assertEqual(rank['top5_guaranteed'],bool(ri and ri[1]<=5))
     self.assertEqual(rank['top5_possible'],bool(ri and ri[0]<=5))
    self.assertFalse(q['accepted'])
 def test_aggregate_result_and_latency(self):
  r=self.r
  for k,known,agree in (('top399',4,4),('full',5,0)):
   rows=[x[k] for x in r['rows']];actual=r['aggregate'][k]
   expected={'n':5,'in_vocab':known,'candidate_rows':5,'guaranteed_top1':0,'guaranteed_top5':0,'full_top1':0,'full_top5':0,'hypothetical_forced_single_char_errors':5,'unique_agreement_review_eligible':agree,'unique_agreement_correct':0,'accepted':0,'abstention':5}
   for key,value in expected.items():self.assertEqual(actual[key],value,key)
   calculated=summary(r['rows'],k)
   self.assertEqual(set(calculated),set(actual))
   for key,value in calculated.items():
    if isinstance(value,float):self.assertAlmostEqual(actual[key],value,places=10,msg=key)
    else:self.assertEqual(actual[key],value,key)
   for q in rows:
    self.assertGreater(q['input_duration_s'],0)
    self.assertGreaterEqual(q['wall_s'],0)
    self.assertAlmostEqual(q['rtf'],q['wall_s']/q['input_duration_s'],places=12)
    self.assertAlmostEqual(q['excess_s'],max(0,q['wall_s']-q['input_duration_s']),places=12)
    self.assertLessEqual(sum(q[x] for x in ('feature_s','compact_lookup_s','full_spectral_lookup_s')),q['wall_s']+1e-10)
    c,f=q['compact'],q['spectral_full']
    self.assertEqual(q['agreement_unique_review'],c['top1_unique'] and f['top1_unique'] and c['first_cp']==f['first_cp'])
   self.assertGreater(r['setup_s'][k],0)
if __name__=='__main__':unittest.main()
