import json,pathlib,unittest
import numpy as np
from evaluate import HOP,link

class Links(unittest.TestCase):
    def setUp(self):
        self.x=np.random.default_rng(41).normal(size=(2,HOP))
        self.mix=self.x.sum(0)
    def test_swap(self):self.assertEqual(link(self.x,self.x[::-1],self.mix),(1,0))
    def test_polarity_gain(self):self.assertEqual(link(self.x,self.x*np.array([1.2,-2])[:,None],self.mix),(0,1))
    def test_ambiguous_duplicate(self):
        dup=np.repeat(self.x[:1],2,axis=0)
        self.assertIsNone(link(dup,dup,self.mix))
    def test_weak_and_silent(self):
        self.assertIsNone(link(self.x,self.x*np.array([1,.001])[:,None],self.mix))
        self.assertIsNone(link(self.x,self.x,np.zeros(HOP)))
    def test_invalid(self):
        with self.assertRaises(ValueError):link(self.x,self.x,np.zeros(1))
        y=self.x.copy();y[0,0]=np.nan
        with self.assertRaises(ValueError):link(y,self.x,self.mix)
    def test_actual_negative_control_preserved(self):
        r=json.loads(pathlib.Path(__file__).with_name('report.json').read_text());a=r['aggregate']
        self.assertEqual(a['edges'],len(r['rows']));self.assertEqual(a['edges'],8)
        self.assertEqual(a['index_correct'],sum(x['index_correct'] for x in r['rows']))
        self.assertEqual(a['link_correct'],sum(x['link_correct'] is True for x in r['rows']))
        self.assertEqual(a['link_accepted_and_quality_positive'],sum(x['link_accepted'] and x['oracle_source_quality_positive'] for x in r['rows']))
        self.assertEqual(a['single_source_false_two_output_link'],sum(x['accepted_two_output_link'] for x in r['single_source_controls']))
        self.assertGreater(a['single_source_false_two_output_link'],0)
if __name__=='__main__':unittest.main()
