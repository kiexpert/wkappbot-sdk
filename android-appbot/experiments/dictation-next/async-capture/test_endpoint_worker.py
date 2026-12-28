import unittest, threading, time
from endpoint_worker import OrderedWorkerProof

def wait_for(pred):
    end=time.monotonic()+3
    while not pred():
        if time.monotonic()>=end: raise AssertionError('timeout')
        time.sleep(.001)
def marker(n):return bytes([n])*320

class WorkerTest(unittest.TestCase):
    def test_slow_asr_does_not_block_segmentation_or_ui_and_orders_results(self):
        entered,release=threading.Event(),threading.Event()
        refs=[]
        def decode(b,c):
            refs.append(b); value=b[0]
            if value==1: entered.set(); assert release.wait(3)
            return value
        p=OrderedWorkerProof(3,decode)
        try:
            self.assertEqual(p.submit(marker(1)),'ACCEPTED');self.assertTrue(entered.wait(2))
            done=threading.Event();calls=[]
            def segmentation_ui():
                calls.extend([p.submit(marker(2)),p.submit(marker(3)),p.submit(marker(4)),p.poll()]);done.set()
            t=threading.Thread(target=segmentation_ui);t.start()
            self.assertTrue(done.wait(2)); t.join()
            self.assertEqual(calls,['ACCEPTED','ACCEPTED','FULL',None]); self.assertFalse(release.is_set())
            wait_for(lambda:p.snapshot()['ready']==2)
            self.assertEqual(p.snapshot()['depth'],3);self.assertEqual(p.snapshot()['rejected'],1)
            self.assertIsNone(p.poll());release.set();wait_for(lambda:p.snapshot()['ready']==3)
            self.assertEqual([p.poll() for _ in range(3)],[(0,0,'OK',1),(0,1,'OK',2),(0,2,'OK',3)])
            self.assertTrue(all(not any(b) for b in refs))
        finally:release.set();p.close()

    def test_cancel_wipes_pending_and_blocks_stale_inflight(self):
        entered,release=threading.Event(),threading.Event(); refs=[]; cancels=[]
        def decode(b,c):
            refs.append(b);cancels.append(c);value=b[0]
            if value==1: entered.set();assert release.wait(3)
            return value
        p=OrderedWorkerProof(2,decode,1)
        try:
            p.submit(marker(1));self.assertTrue(entered.wait(2));p.submit(marker(2));pending=p.pending[0].marker
            p.cancel();self.assertTrue(cancels[0].is_set());self.assertFalse(any(pending));self.assertIsNone(p.poll())
            self.assertEqual(p.submit(marker(3)),'ACCEPTED');self.assertEqual(p.snapshot()['depth'],2)
            release.set();wait_for(lambda:p.snapshot()['ready']==1)
            self.assertEqual(p.poll(),(1,0,'OK',3)); self.assertEqual(p.snapshot()['stale'],1)
            self.assertTrue(all(not any(b) for b in refs));self.assertIsNone(p.poll())
        finally:release.set();p.close()
        self.assertEqual(p.submit(marker(4)),'CLOSED')

    def test_error_is_ordered_terminal_and_does_not_deadlock(self):
        def decode(b,c):
            if b[0]==1: raise ValueError('synthetic failure')
            return b[0]
        p=OrderedWorkerProof(2,decode)
        try:
            p.submit(marker(1)); p.submit(marker(2));wait_for(lambda:p.snapshot()['ready']==2)
            self.assertEqual(p.poll(),(0,0,'ERROR',None));self.assertEqual(p.poll(),(0,1,'OK',2));self.assertEqual(p.snapshot()['depth'],0)
        finally:p.close()

    def test_cancel_clears_ready_and_stop_rejects_late_result(self):
        entered,release=threading.Event(),threading.Event()
        def decode(b,c):
            if b[0]==2:entered.set();assert release.wait(3)
            return b[0]
        p=OrderedWorkerProof(2,decode)
        try:
            p.submit(marker(1));wait_for(lambda:p.snapshot()['ready']==1);p.submit(marker(2));self.assertTrue(entered.wait(2))
            p.cancel(close=True);self.assertIsNone(p.poll());self.assertEqual(p.submit(marker(3)),'CLOSED')
            release.set();wait_for(lambda:p.snapshot()['running']==0);self.assertIsNone(p.poll());self.assertEqual(p.snapshot()['stale'],1)
        finally:release.set();p.close()

if __name__=='__main__':unittest.main()
