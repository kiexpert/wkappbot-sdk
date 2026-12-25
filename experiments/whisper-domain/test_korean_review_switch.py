import unittest
import numpy as np
from korean_review_switch import route
class TestRoute(unittest.TestCase):
    def setUp(self):
        self.m=np.ones(100,dtype=np.float32)
        self.p=self.m*.2
        self.z=np.stack([self.m*.5,self.m*.5])
        self.fit={'accepted':True,'post_mismatch_relative':.02}
    def test_eligible_only_review(self):
        self.assertEqual(route(self.m,self.p,self.z,self.fit,['가'],['나'],[['가나다라'],['마바사아']]),'temporal_review')
    def test_high_noise_unresolved(self):
        self.assertEqual(route(self.m,self.m*.8,self.z,self.fit,['가'],['나'],[['가나다라'],['마바사아']]),'unresolved')
    def test_blank_noise_unresolved(self):
        self.assertEqual(route(self.m,self.p,self.z,self.fit,[],[],[[],[]]),'unresolved')
    def test_fit_failure_no_temporal(self):
        self.assertEqual(route(self.m,self.p,self.z,{'accepted':False},['가'],['나'],[['가나다라'],['마바사아']]),'unresolved')
    def test_matching_raw_and_fft(self):
        self.assertEqual(route(self.m,self.p,self.z,{'accepted':False},['가'],['가'],[['가나다라'],[]]),'raw_review')
    def test_duplicate_stream_no_temporal(self):
        self.assertEqual(route(self.m,self.p,self.z,self.fit,['가'],['나'],[['가나다라'],['가나다라']]),'unresolved')
if __name__=='__main__':unittest.main()
