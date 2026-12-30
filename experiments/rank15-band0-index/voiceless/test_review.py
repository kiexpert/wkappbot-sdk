"""Pure offline checks of measured receipt, exact projection and candidate guard."""
import collections,hashlib,json,unittest
from pathlib import Path
import sys
D=Path(__file__).resolve().parent
sys.path.insert(0,str(D.parent))
import band0_index as b
from compare import collisions
D=Path(__file__).resolve().parent
H=lambda z:hashlib.sha256(z).hexdigest()
class TestReview(unittest.TestCase):
    def setUp(self):
        self.data=json.loads((D/'observations.json').read_text())
        self.res=json.loads((D/'comparison.json').read_text())
    def test_exact_sources_and_codes(self):
        self.assertEqual(len(self.data['sources']),7)
        self.assertEqual(len({r['source_sha'] for r in self.data['sources']}),7)
        self.assertEqual(len(self.data['rows']),28)
        self.assertEqual(len({r['pcm_sha'] for r in self.data['rows']}),28)
        self.assertEqual(sum(len(r['codes']) for r in self.data['rows']),2295)
        for r in self.data['rows']:
            self.assertTrue(b.valid_sequence(r['codes']))
            raw=b.pack_codes(r['codes']);self.assertEqual(H(raw),r['rank_sha'])
            self.assertEqual(b.blob_lower15(raw),raw)
            out=b.encode_frames_no_band0(raw)
            self.assertEqual(H(out),r['b2_sha'])
            self.assertEqual(b.unpack_codes(out),r['b2_codes'])
            self.assertEqual(r['bit15'],'UNKNOWN')
            self.assertFalse(r['known_label'] or r['autoaccept'] or r['training'] or r['standard'] or r['hits'])
    def test_collisions(self):
        self.assertEqual(collisions(self.data['rows'],b),self.res['collisions_all'])
        self.assertEqual(collisions([r for r in self.data['rows'] if r['rate']==1],b),self.res['collisions_original_only'])
        self.assertEqual(self.res['collisions_all']['raw_unique'],204)
        self.assertEqual(self.res['collisions_all']['b2_unique'],164)
        self.assertEqual(self.res['collisions_all']['projection_merged_cross_source_groups'],20)
    def test_ood_guard(self):
        self.assertEqual(self.res['receipt_sha'],H((D/'observations.json').read_bytes()))
        for arm,expected in (('full8',0),('B2',3)):
            a=self.res['results'][arm]
            self.assertEqual(a['overflow'],expected)
            for q in a['query_metrics']:
                self.assertEqual(q['status']=='SHORTLIST_OVERFLOW',q['selected']>40)
                if q['status']=='SHORTLIST_OVERFLOW':self.assertEqual(q['candidate_count'],0)
if __name__=='__main__':unittest.main()
