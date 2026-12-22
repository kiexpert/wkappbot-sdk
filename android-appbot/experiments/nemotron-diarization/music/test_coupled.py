import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python test_coupled.py --run')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
import unittest,numpy as np
from unittest.mock import patch
from coupled import evaluate,mix,eval_extended,instruments,FS
class Test(unittest.TestCase):
    def test_byte_exact_bypass(self):
        x=np.zeros(FS*6,np.float32);ref=np.zeros((0,len(x)),np.float32)
        with patch('coupled.infer',return_value={'labels':{}}) as m:
            d=evaluate(None,None,x,ref,{})
        self.assertTrue(d['exact_bypass']);self.assertFalse(d['mask']['accepted']);self.assertEqual(m.call_count,1)
        np.testing.assert_array_equal(m.call_args.args[2],x)
    def test_uncorrelated_bypass(self):
        x=np.random.default_rng(9).normal(0,.03,size=FS*8).astype(np.float32);r=np.array([x])
        with patch('coupled.infer',return_value={'labels':{}}) as m:d=evaluate(None,None,x,r,{})
        self.assertTrue(d['exact_bypass']);self.assertEqual(m.call_count,1)
    def test_repeat_preserve(self):
        x=instruments(FS*9,19).astype(np.float32);x*=.7/np.max(abs(x));ref=np.zeros((0,len(x)),np.float32);before=x.copy()
        with patch('coupled.infer',return_value={'labels':{}}) as m:d=evaluate(None,None,x,ref,{})
        self.assertTrue(d['mask']['accepted']);self.assertEqual(m.call_count,2);np.testing.assert_array_equal(x,before)
        self.assertEqual(len(m.call_args.args[2]),len(x))
    def test_input_snr(self):
        a=np.random.default_rng(4).normal(size=(2,FS*8)).astype(np.float32);x,r=mix(a,10,5)
        noise=x-r.sum(0);self.assertAlmostEqual(float(20*np.log10(np.linalg.norm(noise)/np.linalg.norm(r.sum(0)))),10,places=5)
        self.assertLessEqual(np.max(abs(x)),.800001)
    def test_empty_reference(self):
        p=np.zeros((100,8),np.float32);p[:,0]=.9;ref=np.zeros((0,FS),np.float32)
        d=eval_extended(p,ref,.01);self.assertEqual(d['pred_active_slot_frames'],100);self.assertEqual(d['matched_activity_frames'],0)
    def test_permutation_scoring(self):
        r=np.zeros((2,FS*2),np.float32);r[0,:FS]=.1;r[1,FS:]=.1;p=np.zeros((200,8),np.float32);p[:100,4]=1;p[100:,1]=1
        d=eval_extended(p,r,.01);self.assertGreater(d['recall'],.95);self.assertGreater(d['precision'],.95)
if __name__=='__main__':unittest.main(argv=[sys.argv[0]])
