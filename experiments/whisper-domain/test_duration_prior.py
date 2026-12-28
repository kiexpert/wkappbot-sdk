import math,unittest
from duration_prior import penalty,rerank
class DurationPriorTest(unittest.TestCase):
    def test_extremes_bounded(self):
        for ms in (.01,1,10,50,1e6):
            self.assertTrue(0<=penalty(ms,700,mode='normal',tempo=1.,observed_kind='ISOLATED_TOTAL')<=.1)
    def test_unknown_active_neutral(self):
        self.assertEqual(penalty(40,700,mode='normal',tempo=1.,observed_kind='ACTIVE'),0)
    def test_whisper_short_neutral_for_human(self):
        self.assertEqual(penalty(30,700,mode='whisper',tempo=1.,observed_kind='HUMAN_WHISPER'),0)
    def test_speed_shift_neutral(self):
        self.assertEqual(penalty(100,700,mode='normal',tempo=2.,observed_kind='ISOLATED_TOTAL'),0)
    def test_wide_tolerance(self):
        self.assertEqual(penalty(350,700,mode='normal',tempo=1.,observed_kind='ISOLATED_TOTAL'),0)
    def test_missing_nonfinite_neutral(self):
        for ms in (None,math.nan,math.inf,0,-1):
            self.assertEqual(penalty(ms,700,mode='normal',tempo=1.,observed_kind='ISOLATED_TOTAL'),0)
    def test_preserve_all_candidates(self):
        rows=[{'cp':1,'score':1.,'expected_ms':700},{'cp':2,'score':.99,'expected_ms':50}]
        out=rerank(rows,ms=50,mode='normal',tempo=1.,observed_kind='ISOLATED_TOTAL')
        self.assertEqual({r['cp'] for r in out},{1,2})
        self.assertEqual(out[0]['cp'],2)
        self.assertNotIn('accepted',out[0])
if __name__=='__main__':unittest.main()
