"""Asset-free deterministic research fixture tests (not performance claims)."""
import unittest
from fractions import Fraction
from grouped_review import (CandidateLink, ObservedView, candidate_links,
                            grouped_rows, FULL_MASK)


def hexkey(value):
    return f"{value:064x}"


def view(value, observed=FULL_MASK):
    return ObservedView(hexkey(value), hexkey(observed))


class GroupedReviewTests(unittest.TestCase):
    def test_boundary_ties_preserved(self):
        bank = [hexkey(0), hexkey(3), hexkey(7)]
        links = candidate_links(bank, "v1", [view(1)], shortlist=1)
        self.assertEqual([link.standard for link in links], bank[:2])
        self.assertEqual([link.distance for link in links], [Fraction(1, 256)] * 2)

    def test_masked_payload_is_not_evidence(self):
        bank = [hexkey(0), hexkey(1)]
        links = candidate_links(bank, "v", [view(1, 2)], shortlist=1)
        self.assertEqual(len(links), 2)
        self.assertTrue(all(link.distance_num == 0 and link.distance_den == 1 for link in links))
        self.assertEqual(candidate_links(bank, "v", [view(1, 0)]), ())

    def test_multi_view_corrects_independent_fixture(self):
        bank = [hexkey(0), hexkey(3)]
        observations = [view(3), view(0), view(0)]
        self.assertEqual(candidate_links(bank, "v", observations[:1], shortlist=1)[0].standard, bank[1])
        for method in ("sum", "majority"):
            self.assertEqual(candidate_links(bank, "v", observations, shortlist=1, method=method)[0].standard, bank[0])

    def test_majority_tie_does_not_guess(self):
        bank = [hexkey(0), hexkey(1)]
        self.assertEqual(candidate_links(bank, "v", [view(1, 1), view(0, 1)],
                                         shortlist=1, method="majority"), ())

    def test_sum_counts_observed_positions_with_multiplicity(self):
        bank = [hexkey(0), hexkey(1)]
        links = candidate_links(bank, "v", [view(0, 1), view(0, 1)])
        self.assertEqual(links[0].distance_den, 2)
        self.assertEqual(links[1].distance, 1)

    def test_group_order_reproducible_and_multiple_links(self):
        a, b = hexkey(0), hexkey(1)
        bank = [b, a]
        links = [CandidateLink(a, "v2", 1, 2), CandidateLink(a, "v1", 2, 4),
                 CandidateLink(b, "v1", 1, 8)]
        rows = grouped_rows(bank, links)
        self.assertEqual(rows, grouped_rows(reversed(bank), reversed(links)))
        self.assertEqual([(r.standard, r.link.variant if r.link else None) for r in rows],
                         [(a, None), (a, "v1"), (a, "v2"), (b, None), (b, "v1")])
        self.assertEqual(bank, [b, a])

    def test_invalid_inputs(self):
        a = hexkey(0)
        for fn in (lambda: candidate_links([a, a], "v", [view(0)]),
                   lambda: candidate_links([a], "v", [view(0)], shortlist=True),
                   lambda: candidate_links([a], "v", [view(0)], method="oracle"),
                   lambda: ObservedView("bad", a),
                   lambda: CandidateLink(a, "v", True, 1),
                   lambda: CandidateLink(a, "v", 2, 1),
                   lambda: grouped_rows([a], [CandidateLink(hexkey(1), "v", 0, 1)]),
                   lambda: grouped_rows([a], [CandidateLink(a, "v", 0, 1)] * 2)):
            with self.assertRaises(ValueError):
                fn()


if __name__ == "__main__":
    unittest.main()
