"""Deterministic synthetic feature fixtures, no audio or model inference."""
from dataclasses import replace
import unittest
from review_ranking import Candidate, bounds, review

GOOD = Candidate(1, .95, .9, .8, 2, .05)
OTHER = Candidate(2, .3, .4, .5, 2, .1)


class ReviewRankingTests(unittest.TestCase):
    def assert_preservation(self, result, candidates):
        self.assertCountEqual([r.candidate for r in result.ranked], candidates)
        self.assertIsNone(result.calibrated_probability)
        self.assertFalse(result.automatic_accept)
        self.assertFalse(result.hard_exclude)

    def test_dominant_review_priority_only(self):
        result = review([OTHER, GOOD])
        self.assertEqual(result.priority, 1)
        self.assertEqual(result.reason, "review_priority_only")
        self.assertAlmostEqual(result.ranked[0].lower, .935)
        self.assertAlmostEqual(result.ranked[0].upper, .935)
        self.assertGreater(result.margin, .10)
        self.assert_preservation(result, [OTHER, GOOD])

    def test_equal_score_no_arbitrary_winner(self):
        peer = replace(GOOD, index=2)
        result = review([peer, GOOD])
        self.assertIsNone(result.priority)
        self.assertEqual(result.reason, "ambiguous_margin")
        self.assertEqual(result.margin, 0)
        self.assertEqual([r.candidate.index for r in result.ranked], [1, 2])
        self.assert_preservation(result, [peer, GOOD])

    def test_missing_evidence_interval(self):
        c = replace(GOOD, continuity=None, duration_support=None)
        r = bounds(c)
        self.assertAlmostEqual(r.upper - r.lower, .30)
        self.assertEqual(r.unknown, ("continuity", "duration_support"))
        result = review([c, OTHER])
        self.assertIsNone(result.priority)
        self.assertEqual(result.reason, "missing_evidence")
        self.assert_preservation(result, [c, OTHER])

    def test_unknown_competitor_can_prevent_priority(self):
        peer = Candidate(2, None, None, None, None, None)
        result = review([GOOD, peer])
        self.assertLess(result.margin, 0)
        self.assertIsNone(result.priority)
        self.assertEqual(result.reason, "ambiguous_margin")
        self.assert_preservation(result, [GOOD, peer])

    def test_overlap_no_priority(self):
        result = review([GOOD, OTHER], overlap=True)
        self.assertIsNone(result.priority)
        self.assertEqual(result.reason, "overlap_unresolved")
        self.assert_preservation(result, [GOOD, OTHER])

    def test_noise_conflict_overrides_similarity(self):
        c = replace(GOOD, noise_conflict=.6)
        result = review([c, OTHER])
        self.assertEqual(result.reason, "noise_conflict")
        self.assertIsNone(result.priority)
        self.assert_preservation(result, [c, OTHER])

    def test_insufficient_independent_evidence(self):
        c = replace(GOOD, independent_observations=1)
        result = review([c, OTHER])
        self.assertEqual(result.reason, "insufficient_independent_observations")
        self.assertIsNone(result.priority)
        self.assert_preservation(result, [c, OTHER])

    def test_zero_is_known_weak_not_missing(self):
        c = replace(GOOD, similarity=.4, continuity=.0)
        result = review([c, OTHER])
        self.assertEqual(result.reason, "weak_evidence")
        self.assertIsNone(result.priority)
        self.assert_preservation(result, [c, OTHER])

    def test_no_competitor_and_no_candidates(self):
        for candidates, reason in (([], "no_candidate"), ([GOOD], "no_competitor")):
            result = review(candidates)
            self.assertEqual(result.reason, reason)
            self.assertIsNone(result.priority)
            self.assertIsNone(result.margin)
            self.assert_preservation(result, candidates)

    def test_independent_count_is_bounded(self):
        self.assertEqual(bounds(GOOD).lower, bounds(replace(GOOD, independent_observations=100)).lower)

    def test_bad_input_rejected_without_mutation(self):
        for c in (replace(GOOD, similarity=float("nan")), replace(GOOD, continuity=2),
                  replace(GOOD, duration_support=True), replace(GOOD, independent_observations=-1),
                  replace(GOOD, noise_conflict=float("inf")), replace(GOOD, index=True)):
            with self.assertRaises(ValueError):
                review([c, OTHER])
        with self.assertRaises(ValueError):
            review([GOOD, GOOD])
        with self.assertRaises(ValueError):
            review([GOOD, OTHER], overlap="unknown")


if __name__ == "__main__":
    unittest.main()
