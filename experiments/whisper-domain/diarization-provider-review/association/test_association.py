import unittest
from association import ActivityAssociation, FRAME, LOOKBACK

def probs(slot=0, p=.95, other=.05):
    a = [other]*8
    a[slot] = p
    return a

def ids(slot=0, serial=1):
    a = [None]*8
    a[slot] = serial
    return a

class Contract(unittest.TestCase):
    def setUp(self):
        self.a = ActivityAssociation()
        self.assertTrue(self.a.start(1))
        self.assertTrue(self.a.advance(1, 480))

    def frame(self, t, slot=0, serial=1, p=None):
        return self.a.offer(1,t,probs(slot) if p is None else p,ids(slot,serial))

    def test_clean_single_active_exact_and_unaligned(self):
        for t in (0,160,320):
            self.assertTrue(self.frame(t))
        self.assertEqual(self.a.associate(1,0,480),(1,1))
        self.assertEqual(self.a.associate(1,3,479),(1,1))
        self.assertIsNone(self.a.associate(1,0,481))

    def test_turn_change_no_mixed_text_duplication(self):
        self.frame(0,0,1); self.frame(160,1,2); self.frame(320,1,2)
        self.assertIsNone(self.a.associate(1,0,480))
        self.assertEqual(self.a.associate(1,160,480),(1,2))

    def test_overlap_even_if_strongest_is_clear(self):
        self.frame(0)
        self.frame(160,p=[.99,.83,0,0,0,0,0,0])
        self.frame(320)
        self.assertIsNone(self.a.associate(1,0,480))
        self.assertIsNone(self.a.associate(1,160,320))

    def test_ambiguous_competitor_below_active(self):
        self.frame(0,p=[.95,.31,0,0,0,0,0,0])
        self.assertIsNone(self.a.associate(1,0,160))

    def test_silence_and_weak(self):
        self.frame(0,p=[.01]*8); self.frame(160,p=probs(p=.72))
        self.assertIsNone(self.a.associate(1,0,320))

    def test_missing_frame(self):
        self.frame(0); self.frame(320)
        self.assertIsNone(self.a.associate(1,0,480))

    def test_slot_reuse_changes_serial(self):
        self.frame(0,0,9); self.frame(160,0,10)
        self.assertIsNone(self.a.associate(1,0,320))

    def test_slot_permutation_preserves_verified_serial(self):
        self.frame(0,0,9); self.frame(160,7,9)
        self.assertEqual(self.a.associate(1,0,320),(1,9))

    def test_no_verified_serial(self):
        self.assertTrue(self.a.offer(1,0,probs(),[None]*8))
        self.assertIsNone(self.a.associate(1,0,160))

    def test_malformed_probability_unknown(self):
        self.assertFalse(self.a.offer(1,0,probs(p=float('nan')),ids()))
        self.assertFalse(self.a.offer(1,160,[.9]*7,ids()))
        self.assertFalse(self.a.offer(1,320,[.9]*8,[1]*8))
        self.assertIsNone(self.a.associate(1,0,480))

    def test_unbounded_integer_and_fake_epoch(self):
        self.assertFalse(self.a.offer(True,0,probs(),ids()))
        self.assertFalse(self.a.offer(1,0,probs(p=10**1000),ids()))
        self.assertIsNone(self.a.associate(1,0,160))
        self.assertFalse(self.a.advance(True,480))

    def test_duplicate_or_reordered_resets(self):
        self.frame(0)
        self.assertFalse(self.frame(0,1,2))
        self.assertIsNone(self.a.associate(1,0,160))
        self.assertFalse(self.frame(160))

    def test_future_or_bad_alignment_resets(self):
        self.frame(0)
        self.assertFalse(self.frame(480))
        self.assertIsNone(self.a.associate(1,0,160))
        self.assertTrue(self.a.start(2)); self.a.advance(2,480)
        self.assertFalse(self.a.offer(2,1,probs(),ids()))
        self.assertFalse(self.a.active)

    def test_epoch_gap_and_late_prior(self):
        self.frame(0)
        self.assertTrue(self.a.start(2))
        self.assertFalse(self.a.offer(1,160,probs(),ids()))
        self.assertFalse(self.a.advance(1,900))
        self.assertFalse(self.a.start(1))
        self.assertTrue(self.a.advance(2,160))
        self.assertTrue(self.a.offer(2,0,probs(),ids()))
        self.assertIsNone(self.a.associate(1,0,160))
        self.assertEqual(self.a.associate(2,0,160),(2,1))

    def test_stop_purges_and_rejects_late(self):
        self.frame(0); self.a.stop()
        self.assertEqual(self.a.retained_count(),0)
        self.assertFalse(self.frame(160)); self.assertFalse(self.a.start(1))
        self.assertIsNone(self.a.associate(1,0,160))

    def test_storage_finite_and_expiry(self):
        self.a.advance(1, LOOKBACK)
        for t in range(0,LOOKBACK,FRAME):
            self.assertTrue(self.frame(t))
        self.assertEqual(self.a.retained_count(),LOOKBACK//FRAME)
        self.a.advance(1,LOOKBACK+FRAME)
        self.assertTrue(self.frame(LOOKBACK))
        self.assertEqual(self.a.retained_count(),LOOKBACK//FRAME)
        self.assertIsNone(self.a.associate(1,0,FRAME))
        self.assertEqual(self.a.associate(1,FRAME,LOOKBACK+FRAME),(1,1))

    def test_reversed_watermark_invalidates(self):
        self.frame(0)
        self.assertFalse(self.a.advance(1,1))
        self.assertIsNone(self.a.associate(1,0,160))

if __name__ == '__main__':
    unittest.main()
