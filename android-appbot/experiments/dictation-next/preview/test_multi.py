import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python test_multi.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
import unittest,numpy as np
from multi import run,FS
class Test(unittest.TestCase):
    def test_priority_and_exact(self):
        clips=[np.ones(5*FS,np.float32),np.ones(6*FS,np.float32)*2];starts=[0,.2]
        for policy in ('fixed-rr','adaptive-fair'):
            def decode(i,x,kind):
                np.testing.assert_array_equal(x,clips[i][:len(x)])
                return str(i),2.4,4.5
            r=run(clips,starts,decode,policy)
            dispatch=r['dispatch']
            for j,e in enumerate(dispatch):
                if e['kind']=='preview':
                    for i,a in enumerate(starts):
                        if a+len(clips[i])/FS<=e['start']:
                            self.assertTrue(any(d['source']==i and d['kind']=='final' for d in dispatch[:j]))
            self.assertEqual([s['final']['samples'] for s in r['streams']],[len(c) for c in clips])
            self.assertEqual([s['final']['text'] for s in r['streams']],['0','1'])
    def test_fair_four(self):
        clips=[np.ones(9*FS,np.float32) for _ in range(4)]
        r=run(clips,[0]*4,lambda i,x,k:(str(i),.8,1.5),'adaptive-fair')
        self.assertEqual(r['streams_without_nonempty_preview'],0)
        self.assertTrue(all(s['first_preview_s'] is not None for s in r['streams']))
        self.assertLessEqual(r['max_ready_pending'],4)
    def test_stale_discard(self):
        r=run([np.ones(3*FS,np.float32)],[0],lambda i,x,k:('real',2.,3.),'fixed-rr')
        self.assertEqual(r['streams'][0]['discarded'],1);self.assertIsNone(r['streams'][0]['first_preview_s'])
    def test_exact_quiet_final(self):
        x=np.r_[np.ones(FS),np.zeros(2*FS),np.ones(2*FS)].astype(np.float32)
        def d(i,y,k):
            if k=='final':np.testing.assert_array_equal(x,y)
            return 'one',.2,.3
        r=run([x],[0],d,'adaptive-fair');self.assertGreater(r['streams'][0]['quiet_skips'],0)
if __name__=='__main__':unittest.main(argv=[__file__])
