"""Research-only bounded rank15 advisory reranking; no acceptance/ASR decision."""
import unittest
from collections.abc import Sequence
import numpy as np


def _onset_array(value):
    try:
        array = np.asarray(value, dtype=float)
    except (TypeError, ValueError, OverflowError):
        return None
    if array.shape != (24, 8) or not np.all(np.isfinite(array)) or not np.all((0 <= array) & (array <= 1)):
        return None
    return array


def rerank_candidates(baseline, query_onset, candidate_onsets, weight, shortlist=8):
    """Return scores in input order. Candidate onset must match its own rank15 reference.

    Zero weight or missing/malformed evidence falls back to unchanged baseline, including
    ties. A finite positive weight reranks only the existing top shortlist; candidates
    outside it are excluded with infinity. This output is never a confirmation of text.
    """
    base = np.asarray(baseline, dtype=float)
    if base.ndim != 1 or not len(base) or not np.all(np.isfinite(base)):
        raise ValueError('finite one-dimensional baseline required')
    if not np.isfinite(weight) or not 0 <= weight <= 0.5 or shortlist < 1:
        raise ValueError('invalid advisory weight or shortlist')
    if weight == 0 or query_onset is None or candidate_onsets is None:
        return base.copy()
    q = _onset_array(query_onset)
    if q is None or not isinstance(candidate_onsets, (Sequence, np.ndarray)) or isinstance(candidate_onsets, (str, bytes)):
        return base.copy()
    try:
        if len(candidate_onsets) != len(base):
            return base.copy()
    except (TypeError, ValueError, OverflowError):
        return base.copy()
    eligible = np.argsort(base, kind='stable')[:shortlist]
    data = []
    for i in eligible:
        try:
            c = _onset_array(candidate_onsets[int(i)])
        except (TypeError, ValueError, OverflowError, IndexError, KeyError):
            return base.copy()
        if c is None:
            return base.copy()
        data.append(c)
    scores = np.full(base.shape, np.inf)
    scores[eligible] = base[eligible] + weight * np.mean(np.abs(np.stack(data) - q), axis=(1, 2))
    return scores


class RerankTest(unittest.TestCase):
    def test_zero_weight_parity_and_ties(self):
        base = np.array([0.2, 0.2, 0.4])
        self.assertTrue(np.array_equal(base, rerank_candidates(base, None, None, 0)))

    def test_missing_onset_fallback(self):
        base = [0.1, 0.2]
        q = np.zeros((24, 8))
        for candidates in (None, [q, None], [q], [q, np.zeros((24, 4))], [q, q + np.nan]):
            self.assertTrue(np.array_equal(base, rerank_candidates(base, q, candidates, 0.5)))

    def test_malformed_evidence_falls_back_with_ties(self):
        base = np.array([0.2, 0.2, 0.4])
        q = np.zeros((24, 8))
        cases = [('bad', [q, q, q]), (q, [q, 'bad', q]), (q, 42),
                 (q, np.array(42)), (q, {0: q, 1: q, 2: q}),
                 (q, [q, [[10**1000] * 8] * 24, q]), ([[1], ['bad']], [q, q, q])]
        for query, candidates in cases:
            actual = rerank_candidates(base, query, candidates, 0.5)
            np.testing.assert_array_equal(base, actual)
            self.assertFalse(np.shares_memory(base, actual))

    def test_invalid_baseline_and_weight_not_hidden(self):
        with self.assertRaises(ValueError):
            rerank_candidates([np.nan], 'bad', 42, 0.5)
        with self.assertRaises(ValueError):
            rerank_candidates(['bad'], 'bad', 42, 0.5)
        with self.assertRaises(ValueError):
            rerank_candidates([0.2], 'bad', 42, 1.0)

    def test_soft_rerank_and_shortlist(self):
        q = np.zeros((24, 8))
        base = [0.1, 0.2, 0.3]
        score = rerank_candidates(base, q, [q + 1, q, q], 0.5, shortlist=2)
        self.assertEqual(1, int(np.argmin(score)))
        self.assertTrue(np.isinf(score[-1]))
        self.assertEqual([0.1, 0.2, 0.3], base)

    def test_illegal_weight_rejected(self):
        with self.assertRaises(ValueError):
            rerank_candidates([0.1], None, None, 1.0)


if __name__ == '__main__':
    unittest.main()
