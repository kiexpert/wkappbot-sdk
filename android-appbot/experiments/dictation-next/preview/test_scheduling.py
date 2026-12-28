import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python test_scheduling.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
import unittest,numpy as np
from scheduling import *
class Test(unittest.TestCase):
    def test_exact_patch(self):
        d=patch('오늘 오후 맑음','오늘 저녁 맑음')
        self.assertEqual(d['replacement'],'저녁');self.assertGreater(d['suffix_kept'],0)
        self.assertEqual(patch('a','a')['removed'],0)
    def test_no_future_latest(self):
        x=np.ones(8*FS,np.float32);calls=[]
        def d(y):calls.append(len(y));np.testing.assert_array_equal(y,x[:len(y)]);return 'abc',2.6,5.
        z=schedule(x,d,'adaptive','abc','abc')
        self.assertEqual(calls[-1],len(x));self.assertTrue(z['baseline_exact'])
        self.assertTrue(all(e['start_s']+1e-6>=e['prefix_s'] for e in z['events']))
    def test_stale_not_published(self):
        z=schedule(np.ones(4*FS),lambda y:('yes',3.,4.),'adaptive','yes','yes')
        self.assertEqual(z['discarded_stale'],1);self.assertIsNone(z['raw']['first_s'])
    def test_quiet_only_preview(self):
        x=np.r_[np.ones(FS),np.zeros(2*FS),np.ones(2*FS)].astype(np.float32);seen=[]
        z=schedule(x,lambda y:(seen.append(y.copy()) or 'a',.1,.2),'adaptive','a','a')
        self.assertGreater(z['quiet_skips'],0);np.testing.assert_array_equal(seen[-1],x)
    def test_silence(self):
        z=schedule(np.zeros(5*FS),lambda y:(_ for _ in ()).throw(AssertionError('no decode')),'adaptive','','')
        self.assertTrue(z['silence_rejected'])
    def test_fixed_skip(self):
        z=schedule(np.ones(12*FS),lambda y:('a',4.1,7.),'fixed2','a','a')
        self.assertGreater(z['pending_skips'],0);self.assertTrue(z['baseline_exact'])
if __name__=='__main__':unittest.main(argv=[__file__])
