import threading,time,unittest
from source_worker import SourceWorkerProof

def marker(n):return bytes([n])*320
def until(pred):
    limit=time.monotonic()+3
    while not pred():
        if time.monotonic()>limit:raise AssertionError('timeout')
        time.sleep(.001)

class SourceWorkerTest(unittest.TestCase):
    def test_slow_A_does_not_block_B_and_same_source_is_ordered(self):
        entered=threading.Event();release=threading.Event()
        def decode(b,c):
            v=b[0]
            if v==1:entered.set();assert release.wait(3)
            return v
        p=SourceWorkerProof(('A','B'),4,decode)
        try:
            self.assertEqual(p.submit('A',0,0,marker(1)),'ACCEPTED');self.assertTrue(entered.wait(2))
            self.assertEqual(p.submit('A',1,0,marker(2)),'ACCEPTED')
            self.assertEqual(p.submit('B',0,0,marker(3)),'ACCEPTED')
            self.assertEqual(p.submit('B',1,0,marker(4)),'ACCEPTED')
            until(lambda:p.snapshot()['ready']==3)
            self.assertFalse(release.is_set());self.assertIsNone(p.poll('A'))
            self.assertEqual(p.poll('B'),('B',0,0,'OK',3));self.assertEqual(p.poll('B'),('B',1,0,'OK',4))
            release.set();until(lambda:p.snapshot()['ready']==2)
            self.assertEqual(p.poll('A'),('A',0,0,'OK',1));self.assertEqual(p.poll('A'),('A',1,0,'OK',2))
        finally:release.set();p.close()

    def test_latest_revision_supersedes_running_and_stale_failure(self):
        entered=threading.Event();release=threading.Event();refs=[];cancel=[]
        def decode(b,c):
            refs.append(b);v=b[0]
            if v==1:cancel.append(c);entered.set();assert release.wait(3);raise ValueError('old error')
            return v
        p=SourceWorkerProof(('A',),3,decode)
        try:
            p.submit('A',0,0,marker(1));self.assertTrue(entered.wait(2))
            self.assertEqual(p.submit('A',0,1,marker(2)),'ACCEPTED');self.assertTrue(cancel[0].is_set())
            self.assertEqual(p.submit('A',0,0,marker(3)),'STALE_OR_GAP')
            until(lambda:p.snapshot()['ready']==1);self.assertEqual(p.poll('A'),('A',0,1,'OK',2))
            release.set();until(lambda:p.snapshot()['running']==0);self.assertEqual(p.snapshot()['stale'],1);self.assertIsNone(p.poll('A'))
            self.assertTrue(all(not any(b) for b in refs));self.assertEqual(p.submit('A',0,2,marker(4)),'STALE_OR_GAP')
        finally:release.set();p.close()

    def test_pressure_does_not_cancel_old_on_rejected_revision_and_ready_replaces(self):
        entered=threading.Event();release=threading.Event();cancel=[]
        def decode(b,c):
            if b[0]==1:cancel.append(c);entered.set();assert release.wait(3)
            return b[0]
        p=SourceWorkerProof(('A','B'),2,decode)
        try:
            p.submit('A',0,0,marker(1));self.assertTrue(entered.wait(2));p.submit('B',0,0,marker(2));until(lambda:p.snapshot()['ready']==1)
            self.assertEqual(p.submit('A',0,1,marker(3)),'FULL');self.assertFalse(cancel[0].is_set())
            self.assertEqual(p.submit('B',0,1,marker(4)),'ACCEPTED') # ready slot replacement allowed at full capacity
            until(lambda:p.snapshot()['ready']==1);self.assertEqual(p.poll('B'),('B',0,1,'OK',4));self.assertEqual(p.snapshot()['rejected'],1)
            release.set();until(lambda:p.snapshot()['ready']==1);self.assertEqual(p.poll('A'),('A',0,0,'OK',1))
        finally:release.set();p.close()

    def test_per_source_revoke_wipes_pending_clears_ready_and_rejects_late(self):
        entered=threading.Event();release=threading.Event();refs=[];cancel=[]
        def decode(b,c):
            refs.append(b);v=b[0]
            if v==1:cancel.append(c);entered.set();assert release.wait(3)
            return v
        p=SourceWorkerProof(('A','B'),4,decode,workers=1)
        try:
            p.submit('A',0,0,marker(7));until(lambda:p.snapshot()['ready']==1)
            p.submit('A',1,0,marker(1));self.assertTrue(entered.wait(2));p.submit('A',2,0,marker(2));pending=p.pending[0].marker;p.submit('B',0,0,marker(5))
            p.revoke('A');self.assertTrue(cancel[0].is_set());self.assertFalse(any(pending));self.assertIsNone(p.poll('A'))
            self.assertEqual(p.submit('A',3,0,marker(6)),'REVOKED_OR_UNKNOWN');self.assertEqual(p.submit('C',0,0,marker(8)),'REVOKED_OR_UNKNOWN')
            release.set();until(lambda:p.snapshot()['ready']==1);self.assertEqual(p.poll('B'),('B',0,0,'OK',5));self.assertEqual(p.snapshot()['stale'],1);self.assertTrue(all(not any(b) for b in refs))
        finally:release.set();p.close()
        self.assertEqual(p.submit('B',1,0,marker(6)),'CLOSED');self.assertIsNone(p.poll('B'))

    def test_gap_reject_error_terminal_and_pending_revision_replacement(self):
        entered=threading.Event();release=threading.Event()
        def decode(b,c):
            v=b[0]
            if v==1:entered.set();assert release.wait(3);raise ValueError('synthetic error')
            return v
        p=SourceWorkerProof(('A',),2,decode,workers=1)
        try:
            self.assertEqual(p.submit('A',1,0,marker(2)),'STALE_OR_GAP');p.submit('A',0,0,marker(1));self.assertTrue(entered.wait(2))
            p.submit('A',1,0,marker(2));old=p.pending[0].marker
            self.assertEqual(p.submit('A',1,1,marker(3)),'ACCEPTED');self.assertFalse(any(old));release.set();until(lambda:p.snapshot()['ready']==2)
            self.assertEqual(p.poll('A'),('A',0,0,'ERROR',None));self.assertEqual(p.poll('A'),('A',1,1,'OK',3))
        finally:release.set();p.close()
if __name__=='__main__':unittest.main()
