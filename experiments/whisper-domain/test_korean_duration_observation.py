import unittest
import numpy as np
from types import SimpleNamespace
from korean_duration_observation import active,timestamps
class TestDuration(unittest.TestCase):
    def test_silence(self):
        self.assertEqual(active(np.zeros(16000),25)['occupancy_ms'],0)
    def test_noncontiguous_active(self):
        x=np.zeros(48000);x[1000:9000]=.1;x[32000:41000]=.1
        a=active(x,25);self.assertGreater(a['span_ms'],a['occupancy_ms']);self.assertLess(a['occupancy_ms'],3000)
    def test_lower_threshold_more_activity(self):
        x=np.zeros(16000);x[1000:9000]=.1;x[9000:14000]=.004
        self.assertGreaterEqual(active(x,30)['occupancy_ms'],active(x,20)['occupancy_ms'])
    def test_missing_data(self):
        r=SimpleNamespace(tokens=['a'],timestamps=[],durations=[],ys_log_probs=[])
        self.assertFalse(timestamps(r,16000)['usable_start_sequence'])
    def test_duplicate_not_duration(self):
        r=SimpleNamespace(tokens=['a','b','c'],timestamps=[.1,.1,.2],durations=[],ys_log_probs=[])
        z=timestamps(r,16000);self.assertEqual(z['duplicate_start_count'],1);self.assertEqual(z['duration_count'],0)
    def test_reject_bad_timestamps(self):
        for t in ([.2,.1],[0,1.2],[float('nan'),.1]):
            r=SimpleNamespace(tokens=['a','b'],timestamps=t,durations=[],ys_log_probs=[])
            self.assertFalse(timestamps(r,16000)['usable_start_sequence'])
if __name__=='__main__':unittest.main()
