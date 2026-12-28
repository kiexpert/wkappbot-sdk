import hashlib,json,sqlite3,tempfile,unittest
from pathlib import Path
from unittest.mock import patch
import numpy as np
from selection import cover,valid_feature,evaluate,evaluation_gate,finalize,verification_counts
from runner import source_id,ESPEAK_SHA,RANK_SHA,ONSET_SHA,EXTRACT_SHA

def blob(rank=(0,1,2,3,4),on=17,sp=50):
 k=0
 for x in rank:k=(k<<3)|x
 return np.full(24,k,dtype='<u2').tobytes()+bytes([on])*96+bytes([sp])*48
def row(slot,label,b):
 return (slot,label,slot%100,0,hashlib.sha256(str(slot).encode()).digest(),hashlib.sha256(b).digest(),b)
def metrics(**kw):
 d={'known_nonleak':64,'known_top1':55,'known_top5':60,'known_within_radius':55,'known_correct_within_radius':52,'known_wrong_candidate':0,'oov_nonleak':16,'oov_false_candidate':0};d.update(kw);return d

class SelectionContract(unittest.TestCase):
 def test_structural_and_max_coverage(self):
  a=blob();b=blob(sp=51);c=blob(rank=(7,6,5,4,3),on=255,sp=255)
  self.assertTrue(valid_feature(a));self.assertFalse(valid_feature(blob(rank=(1,1,2,3,4))))
  self.assertFalse(valid_feature(blob(on=0)));self.assertFalse(valid_feature(a[:-1]))
  x,y=cover([a,b,c],.05);self.assertEqual(x,[0,2]);self.assertEqual(y,[2,1])
  self.assertEqual((x,y),cover([a,b,c],.05))
 def test_tied_oov_and_verification(self):
  a=blob();rows=[row(1,44032,a),row(2,44033,a)]
  r=evaluate([(None,a,False),(44032,a,False)],rows,.1)
  self.assertEqual(r['oov_rejected'],1);self.assertEqual(r['known_top1'],0)
  self.assertEqual(sum(verification_counts([(44032,a,False)],rows,.1).values()),0)
  unique=verification_counts([(44032,a,False),(None,a,False),(44032,a,True)],rows[:1],.1)
  self.assertEqual(sum(unique.values()),1)
 def test_gate_noninferiority_and_reject(self):
  self.assertTrue(evaluation_gate(metrics(),metrics()))
  self.assertFalse(evaluation_gate(metrics(),metrics(known_top1=53)))
  self.assertFalse(evaluation_gate(metrics(),metrics(known_top5=57)))
  self.assertFalse(evaluation_gate(metrics(),metrics(oov_false_candidate=1)))
  self.assertFalse(evaluation_gate(metrics(),metrics(known_wrong_candidate=1)))
  self.assertFalse(evaluation_gate(metrics(known_top1=40),metrics(known_top1=40)))
  self.assertFalse(evaluation_gate(metrics(known_correct_within_radius=40),metrics(known_correct_within_radius=40)))
  self.assertFalse(evaluation_gate(metrics(known_correct_within_radius=0),metrics(known_correct_within_radius=0)))
 def test_status_and_selected_only_schema(self):
  a=blob();b=blob(sp=51);c=blob(rank=(7,6,5,4,3),on=255,sp=255);r0=row(1,44032,a);r1=row(2,44032,b);r2=row(3,44032,c)
  groups={44032:[r0,r1,r2]};freq={(44032,r0[5]):1,(44032,r1[5]):1,(44032,r2[5]):1}
  counts={'successful_observations':5,'cross_label_ambiguous':2,'structurally_invalid':0,'exact_feature_redundant':0,'eligible_distinct':3,'eligible_observations':3}
  ambiguity={hashlib.sha256(blob(sp=12)).digest():(blob(sp=12),{44034:1,44035:1})}
  for upstream,pass_gate in ((True,True),(True,False),(False,True)):
   with self.subTest(upstream=upstream,pass_gate=pass_gate),tempfile.TemporaryDirectory() as t:
    p=Path(t);cat=p/'catalog.sqlite';cat.write_bytes(b'fixture');m=p/'manifest.json';jar=p/'extract.jar';jar.write_bytes(b'fixture exact runtime');jar_sha=hashlib.sha256(jar.read_bytes()).hexdigest()
    m.write_text(json.dumps({'stage':'qualification','source_id':source_id(),'catalog_sha256':hashlib.sha256(b'fixture').hexdigest(),'quality_gate':upstream,'partition':'residue-v2','engine_sha':ESPEAK_SHA,'rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'extract_binary_sha':jar_sha,'status_counts':{'ok':5,'no_rank':1}}))
    with patch('selection.pilot_radius',return_value=(.1,{'radius':.1})),patch('selection.load_provisional',return_value=(groups,counts,set(),freq,ambiguity)),patch('selection.probe_queries',return_value=[(44032,a,False)]),patch('selection.evaluate',side_effect=[metrics(),metrics(oov_false_candidate=0 if pass_gate else 1)]):
     jar.write_bytes(b'changed runtime')
     with self.assertRaisesRegex(ValueError,'heldout extractor binary'):
      finalize(p,cat,m,p,p,p,p/'selected.sqlite')
     self.assertFalse((p/'selected.sqlite').exists())
     jar.write_bytes(b'fixture exact runtime')
     finalize(p,cat,m,p,p,p,p/'selected.sqlite')
    d=sqlite3.connect(p/'selected.sqlite');status='representative' if pass_gate and upstream else 'collected_candidate'
    self.assertEqual(d.execute('select status,confidence,review_only,covered_distinct,verification_count from representative where slot=1').fetchone(),(status,None,1,2,1))
    self.assertEqual(d.execute('select count(*) from representative').fetchone()[0],2)
    self.assertEqual(d.execute('select status,verification_count from representative where slot=3').fetchone(),('collected_candidate',0))
    self.assertEqual(d.execute("select value from metadata where key='extract_binary_sha'").fetchone()[0],jar_sha)
    self.assertEqual(d.execute('select status from ambiguity_class').fetchone()[0],'ambiguous')
    self.assertEqual(d.execute('select count(*) from ambiguity_label').fetchone()[0],2)
    self.assertEqual(d.execute("select count from status_count where status='standard'").fetchone()[0],0)
    self.assertEqual(d.execute("select count from status_count where reason='covered_redundant_region_member'").fetchone()[0],1)
    d.close();out=json.loads(m.read_text())
    self.assertFalse(out['active_import_allowed']);self.assertEqual(out['qualification_review_gate'],pass_gate and upstream)
    self.assertEqual(out['selection']['representative_status_count'],int(pass_gate and upstream))
    self.assertEqual(out['selection']['collected_candidate_status_count'],2-int(pass_gate and upstream))
if __name__=='__main__':unittest.main()
