import json,pathlib,unittest
import numpy as np
from evaluate import evidence,choose_rule,accepted,WIN
class Count(unittest.TestCase):
    def test_two_numeric_components(self):
        x=np.random.default_rng(9).normal(size=(2,WIN));m=x.sum(0);f=evidence(m,x*100)
        self.assertGreater(f[0],.6);self.assertLess(f[1],.001);self.assertLess(f[2],.02)
    def test_singular_silence_invalid(self):
        x=np.ones((2,WIN));self.assertIsNone(evidence(x.sum(0),x));self.assertIsNone(evidence(np.zeros(WIN),x))
        with self.assertRaises(ValueError):evidence(np.zeros(2),x)
    def test_rule_rejects_false_positive_and_no_coverage(self):
        row={'baseline':True,'positive':True,'evidence':[(.3,.1,.1),(.3,.1,.1)]}
        neg={**row,'positive':False};self.assertIsNone(choose_rule([row,neg]));self.assertIsNone(choose_rule([neg]))
    def test_chooser_cannot_accept_unlinked(self):
        pos={'baseline':True,'positive':True,'evidence':[(.4,.1,.1),(.4,.1,.1)]}
        neg={**pos,'baseline':False,'positive':False};t=choose_rule([pos,neg]);self.assertIsNotNone(t);self.assertFalse(accepted(neg,t))
    def test_saved_measurement(self):
        r=json.loads(pathlib.Path(__file__).with_name('report.json').read_text());rule=choose_rule(r['dev']);self.assertEqual(list(rule) if rule else None,r['rule']);self.assertEqual(r['group_overlap'],0)
        for key in ('dev','heldout'):
            for name,s in r[key+'_summary'].items():
                rows=[z for z in r[key] if z['condition']==name];self.assertEqual(s['count'],len(rows));self.assertEqual(s['baseline'],sum(z['baseline'] for z in rows));self.assertEqual(s['gated'],sum(accepted(z,rule) for z in rows) if rule else 0)
if __name__=='__main__':unittest.main()
