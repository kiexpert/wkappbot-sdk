import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
import unittest
import numpy as np
from evaluate import aligned,metric
class Test(unittest.TestCase):
    def test_global_assignment(self):
        y=np.array([[1,0,0,0],[0,1,0,0],[1,1,0,0],[0,0,1,1]],bool)
        h=np.zeros((4,8),bool);h[:,[5,2,1,7]]=y
        r=aligned(y,h);self.assertEqual(r['tp'],6);self.assertEqual(r['der_proxy'],0)
    def test_extra_slot(self):
        y=np.zeros((2,4),bool); y[0,0]=True
        h=np.zeros((2,8),bool);h[:,2]=True
        r=aligned(y,h);self.assertEqual(r['false_alarm'],1);self.assertEqual(r['der_proxy'],1)
    def test_no_per_frame_relabeling(self):
        y=np.zeros((4,4),bool);y[:,0]=True
        h=np.zeros((4,8),bool);h[:2,0]=True;h[2:,1]=True
        self.assertEqual(aligned(y,h)['confusion'],2)
    def test_range_pins(self):
        from fetch import verified_range,sha
        pin={'span':0,'ch':1,'start':0,'end':1,'sha256':sha(b'x'),'bytes':1}
        self.assertEqual(verified_range((0,1,0,1),pin,b'x'),pin)
        with self.assertRaises(ValueError):verified_range((0,1,0,1),pin,b'y')
if __name__=='__main__': unittest.main()
