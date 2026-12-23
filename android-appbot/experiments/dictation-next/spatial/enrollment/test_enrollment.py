import unittest
import numpy as np
from enrollment import accepted_lag,enrollment,review_candidate,SR,MIN_SAMPLES,FRAME

class EnrollmentTests(unittest.TestCase):
    def setUp(self):
        n=MIN_SAMPLES
        s=np.random.default_rng(20261223).normal(size=n)
        self.s=s*.2/np.max(abs(s))
        self.p=np.full(n//FRAME,.9)
    def stereo(self,lag):
        t=np.arange(len(self.s))
        r=np.interp(t-lag,t,self.s,left=0,right=0)
        return np.stack([self.s,r])
    def test_agreement_and_nonmutation(self):
        x=self.stereo(-3);old=x.copy();p=self.p.copy()
        lag,e=enrollment(x,p)
        self.assertEqual(lag,-3.)
        self.assertTrue(all(z['voiced']>=5 and z['score']>=.5 and z['margin']>=.08 for z in e))
        y,evidence,track=review_candidate(x,p)
        self.assertEqual(y.shape,(x.shape[1],));self.assertTrue(np.isfinite(y).all())
        self.assertEqual(evidence,e);self.assertTrue(np.all(track[:int(2.4*SR/128)]==-3.))
        np.testing.assert_array_equal(x,old);np.testing.assert_array_equal(p,self.p)
    def test_direction_disagreement_abstains(self):
        d=np.where(np.arange(len(self.s))<int(1.2*SR),-3.,3.)
        x=self.stereo(d);y,e,track=review_candidate(x,self.p)
        self.assertIsNone(y);self.assertIsNone(track)
        self.assertEqual([z['lag'] for z in e],[-3.,3.])
        self.assertTrue(all(z['score']>=.5 and z['margin']>=.08 for z in e))
    def test_no_voicing_abstains(self):
        x=self.stereo(-3);y,e,_=review_candidate(x,np.zeros_like(self.p));self.assertIsNone(y)
        self.assertEqual([z['voiced'] for z in e],[0,0])
    def test_one_interval_only_abstains(self):
        p=self.p.copy();p[len(p)//2:]=0
        lag,e=enrollment(self.stereo(-3),p);self.assertIsNone(lag);self.assertEqual(e[1]['voiced'],0)
    def test_gate_threshold(self):
        a={'voiced':5,'lag':-3.,'score':.5,'margin':.08}
        self.assertEqual(accepted_lag(a,dict(a,lag=-2.5)),-2.75)
        self.assertIsNone(accepted_lag(a,dict(a,lag=-2.499)))
        for k,v in [('score',.499),('margin',.079),('voiced',4),('lag',float('nan'))]:
            self.assertIsNone(accepted_lag(a,dict(a,**{k:v})))
    def test_malformed_rejected(self):
        x=self.stereo(-3)
        for bad,p in [(x[0],self.p),(x[:,:-1],self.p),(x,self.p[:-1]),(x,np.ones_like(self.p)*1.1)]:
            with self.assertRaises(ValueError):enrollment(bad,p)
        x[0,0]=float('nan')
        with self.assertRaises(ValueError):enrollment(x,self.p)
if __name__=='__main__':unittest.main()
