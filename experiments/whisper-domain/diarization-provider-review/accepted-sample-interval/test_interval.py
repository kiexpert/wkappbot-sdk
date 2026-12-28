import unittest
from interval import Ledger

class Proof(unittest.TestCase):
    def setUp(self):
        self.l=Ledger();self.route=object();self.live=True
    def read(self,n=320,gap=False):
        return self.l.consume(self.route,n,gap,current=lambda:self.live)
    def finish(self,s,success=True):
        return self.l.lexical_result(s,current=lambda:self.live,successful=success)
    def test_partial_exact_count(self):
        self.assertIsNone(self.read(100))
        a=self.read(270);self.assertEqual((a.start,a.end),(0,320))
        self.l.start(a,0)
        b=self.read(270);self.assertEqual((b.start,b.end),(320,640))
        self.l.append(b)
        s=self.l.retain(640);self.assertEqual((s.start,s.end),(0,640))
        self.assertIs(self.finish(s),s);self.assertIsNone(self.finish(s))
    def test_actual_lead_and_tail(self):
        for _ in range(15):self.read()
        f=self.read();self.l.start(f,10)
        for _ in range(32):self.l.append(self.read())
        s=self.l.retain((43-27)*320)
        self.assertEqual((s.start,s.end),(5*320,21*320))
    def test_gap_mid_partial_new_run(self):
        a=self.read();self.l.start(a,0)
        self.assertIsNone(self.read(100))
        self.assertIsNone(self.read(220,True))
        b=self.read(100);self.assertIsNot(a.run,b.run)
        self.assertEqual((b.start,b.end),(0,320))
        with self.assertRaises(ValueError):self.l.append(b)
    def test_route_change_and_late_result(self):
        a=self.read();self.l.start(a,0);s=self.l.retain(320)
        self.route=object();b=self.read()
        self.assertIsNot(s.run,b.run);self.assertIsNone(self.finish(s))
    def test_new_read_invalidates_pending_result(self):
        a=self.read();self.l.start(a,0);s=self.l.retain(320)
        b=self.read();self.assertIsNone(self.finish(s))
        self.l.start(b,0);new=self.l.retain(320)
        self.assertIsNone(self.finish(s));self.assertIs(self.finish(new),new)
    def test_revoked_after_native_work(self):
        a=self.read();self.l.start(a,0);s=self.l.retain(320)
        self.live=False;self.assertIsNone(self.finish(s));self.assertIsNone(self.read())
    def test_failed_decode_and_discard(self):
        a=self.read();self.l.start(a,0);s=self.l.retain(320)
        self.assertIsNone(self.finish(s,False));self.assertIsNone(self.finish(s))
        b=self.read();self.l.start(b,0);self.l.discard()
        with self.assertRaises(ValueError):self.l.retain(320)
    def test_unproved_extent_rejected(self):
        a=self.read()
        with self.assertRaises(ValueError):self.l.start(a,1)
        self.l.start(a,0)
        for n in [0,321,640,True]:
            with self.assertRaises(ValueError):self.l.retain(n)
        with self.assertRaises(ValueError):self.l.append(a)
        b=self.read();c=self.read()
        with self.assertRaises(ValueError):self.l.append(c)
    def test_no_wallclock_or_sequence_guess(self):
        for n in [1,1,318]:f=self.read(n)
        self.assertEqual((f.start,f.end),(0,320))
        self.l.start(f,0);self.l.append(self.read())
        self.assertEqual(self.l.retain(320).end,320)
    def test_bad_counts(self):
        for n in [0,-1,321,True,12.5]:
            with self.assertRaises(ValueError):self.read(n)

if __name__=="__main__":unittest.main()
