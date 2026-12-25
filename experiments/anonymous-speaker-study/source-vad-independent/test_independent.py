import json,pathlib,unittest
from evaluate import V
class Independent(unittest.TestCase):
    @classmethod
    def setUpClass(cls):cls.r=json.loads(pathlib.Path(__file__).with_name('report.json').read_text())
    def test_frozen_rule(self):self.assertEqual(self.r['fixed_rule'],list(V.FIXED));self.assertEqual(V.FIXED,(.5,.1,5))
    def test_independence_boundaries(self):
        self.assertEqual(self.r['selected_distinct_sentence_ids'],8);self.assertEqual(self.r['excluded_sentence_ids'],12);self.assertIn('person-level disjointness not established',self.r['scope'])
    def test_actual_counts(self):
        self.assertEqual(len(self.r['rows']),24)
        for k,s in self.r['summary'].items():
            rows=[r for r in self.r['rows'] if r['condition']==k];self.assertEqual(s['count'],4);self.assertEqual(len(rows),4)
            self.assertEqual(s['baseline'],sum(r['baseline'] for r in rows));self.assertEqual(s['fixed_gate'],sum(V.accept(r,V.FIXED) for r in rows))
            for r in rows:self.assertEqual(r['fixed_gate'],V.accept(r,V.FIXED))
    def test_no_synthetic_reference_or_output_fields(self):
        for r in self.r['rows']:
            self.assertEqual(set(r),{'pair','condition','positive','baseline','vad','separator_seconds','vad_seconds','fixed_gate'})
if __name__=='__main__':unittest.main()
