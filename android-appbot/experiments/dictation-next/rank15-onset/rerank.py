"""Research-only bounded rank15 advisory reranking; no acceptance/ASR decision."""
import unittest
import numpy as np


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
    q = np.asarray(query_onset, dtype=float)
    if q.shape != (24, 8) or not np.all(np.isfinite(q)) or not np.all((0 <= q) & (q <= 1)):
        return base.copy()
    if len(candidate_onsets) != len(base):
        return base.copy()
    eligible = np.argsort(base, kind='stable')[:shortlist]
    data = []
    for i in eligible:
        if candidate_onsets[i] is None:
            return base.copy()
        c = np.asarray(candidate_onsets[i], dtype=float)
        if c.shape != q.shape or not np.all(np.isfinite(c)) or not np.all((0 <= c) & (c <= 1)):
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
