import json
import tempfile
import unittest
from pathlib import Path
import numpy as np
import audit

class AuditTest(unittest.TestCase):
    def test_all_codepoints_roundtrip(self):
        self.assertTrue(all(audit.compose(audit.decompose(cp))==cp for cp in audit.CP))
    def test_group_is_source_based(self):
        self.assertEqual('holdout',audit.group('00'*32))
        self.assertEqual('development',audit.group('ff'*32))
    def test_pair_scope_and_unique(self):
        for name,pairs in audit.contrast_pairs():
            self.assertEqual(len(set(pairs)),len(pairs))
            self.assertTrue(all(a<b and sum(x!=y for x,y in zip(audit.decompose(a),audit.decompose(b)))==1 for a,b in pairs))
    def test_measured_radii_and_missing_speed(self):
        a=('a',(np.zeros((24,12)),np.zeros((8,12))),{'1.0':[.1,.2],'1.5':[.2,.3]})
        b=('b',(np.ones((24,12)),np.ones((8,12))),{'1.0':[.1,.2],'4.0':[.95,1.]})
        dist,w=audit.pair_witness(a,b)
        self.assertEqual([1.,1.],dist); self.assertEqual({'1.0','any_observed_speed'},set(w))
        self.assertTrue(all(x>0 for x in w['1.0']))
        self.assertTrue(all(x<0 for x in w['any_observed_speed']))
    def test_equal_centroid_cannot_be_positive(self):
        a=('a',(np.zeros((24,12)),np.zeros((8,12))),{'1.0':[0.,0.]})
        _,w=audit.pair_witness(a,a)
        self.assertTrue(all(x<0 for x in w['1.0']))
    def test_archived_report_aggregate_invariants(self):
        r=json.loads(Path(__file__).with_name('report.json').read_text())
        self.assertEqual(audit.DB_SHA,r['source_db_sha256'])
        self.assertEqual(0,r['source_group_intersection'])
        self.assertEqual(4320,sum(r['source_groups'].values()))
        self.assertEqual(11172,sum(r['labels'].values()))
        self.assertEqual(66987,r['valid_views'])
        for family, data in r['families'].items():
            self.assertEqual(data['total_pairs'],data['cross_split_omitted']+sum(data[k]['pairs'] for k in ('development','holdout')))
            for split in ('development','holdout'):
                v=data[split]
                self.assertLessEqual(v['same_source_hash'],v['pairs'])
                for speed, counts in v['witness'].items():
                    self.assertLessEqual(counts['eligible'],v['pairs'])
                    for field in ('positive_mfcc','positive_landmark'):
                        self.assertLessEqual(counts[field],counts['eligible'])
                    if speed!='4.0':self.assertEqual(v['pairs'],counts['eligible'])
        self.assertEqual(0,r['families']['onset_plain_tense_aspirated']['holdout']['witness']['any_observed_speed']['positive_mfcc'])
        self.assertEqual(877,r['families']['coda_same_class_spelling']['holdout']['same_source_hash'])

    def test_reject_unapproved_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/'fake.sqlite';p.write_bytes(b'not a DB')
            with self.assertRaisesRegex(ValueError,'unapproved DB bytes'):audit.load(p)

if __name__=='__main__':unittest.main()
