import basic,unittest,numpy as np
class Coverage(unittest.TestCase):
 def test_complete_grid(self):
  k=set().union(*(basic.expected(i,m) for i in range(8) for m in basic.MODES));self.assertEqual(len(k),3192);self.assertEqual(len({x[0] for x in k}),399);self.assertEqual(sum(x[3]=='REFERENCE' for x in k),2394);self.assertEqual(sum(x[3]=='HOLDOUT' for x in k),798)
  self.assertTrue(all((ord(x)-0xac00)%28==0 for x in basic.CV))
 def test_shards_disjoint(self):
  seen=set()
  for m in basic.MODES:
   for i in range(8):
    k=basic.expected(i,m);self.assertFalse(seen&k);seen|=k
 def test_dtw_known(self):
  pop=np.array([i.bit_count() for i in range(32768)],dtype='u1');q=np.zeros(24,dtype='u2');r=np.array([q,np.ones(24,dtype='u2'),np.full(24,3,dtype='u2')]);self.assertEqual(basic.dtw24(q,r,pop).tolist(),[0,48,96])
if __name__=='__main__':unittest.main()
