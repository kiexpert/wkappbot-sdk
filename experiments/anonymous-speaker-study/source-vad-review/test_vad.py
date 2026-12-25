import json,pathlib,unittest
import numpy as np
from evaluate import summarize,accept,choose,FIXED,calibrated
class VAD(unittest.TestCase):
    def test_simultaneous_not_sequential(self):
        a=np.r_[np.ones(6),np.zeros(6)];b=1-a
        self.assertEqual(summarize(a,b)['0.5']['joint'],0)
        x=summarize(a,a)['0.5'];self.assertEqual((x['joint'],x['longest']),(6,6))
    def test_minimum_run(self):
        a=np.tile([1.,0.],8);v=summarize(a,a);self.assertFalse(accept({'baseline':True,'vad':[v,v]},FIXED))
    def test_bad_input(self):
        for b in (np.zeros(1),np.array([0.,np.nan]),np.array([0.,2.])):
            with self.assertRaises(ValueError):summarize(np.ones(2),b)
    def test_shared_gain(self):
        x=np.random.default_rng(7).normal(size=(2,100));m=x.sum(0)*.03;z=calibrated(m,x*100)
        self.assertAlmostEqual(float(np.linalg.norm(z[0])/np.linalg.norm(z[1])),float(np.linalg.norm(x[0])/np.linalg.norm(x[1])),places=5)
        self.assertFalse(calibrated(np.zeros(100),x).any())
    def test_report(self):
        r=json.loads(pathlib.Path(__file__).with_name('report.json').read_text());rule=choose(r['dev']);self.assertEqual(list(rule) if rule else None,r['dev_selected_rule'])
        for split in ('dev','heldout'):
            for k,s in r[split+'_summary'].items():
                rr=[z for z in r[split] if z['condition']==k];self.assertEqual(s['count'],len(rr));self.assertEqual(s['baseline'],sum(z['baseline'] for z in rr));self.assertEqual(s['fixed_gate'],sum(accept(z,FIXED) for z in rr));self.assertEqual(s['dev_rule_gate'],sum(accept(z,rule) for z in rr) if rule else 0)
if __name__=='__main__':unittest.main()
