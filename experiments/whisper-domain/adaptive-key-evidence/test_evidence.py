"""Toy deterministic fixtures only; no actual personal, video or audio data."""
from fractions import Fraction
import unittest
from evidence import AdaptiveEvidence, Evidence, LabelProof, Outcome, Provenance, LevelOneSeed, SeedOrigin, SeedLabelProof, SeedBudget, RedundancyReview, plan_seed_budget, CoverageFixture, representative_plan


def key(value):
    return f"{value:064x}"


def opaque(value):
    return f"{value:032x}"


OWNER = Provenance.OWNER_CONFIRMED_SPEECH
MEDIA = Provenance.KNOWN_MEDIA
OWNER_PROOF = LabelProof.OWNER_ALIGNED_CORRECTION
MEDIA_PROOF = LabelProof.VERIFIED_MEDIA_ALIGNMENT


def event(number, group, label="가", variant=9, provenance=OWNER,
          proof=OWNER_PROOF, authorized=True):
    return Evidence(opaque(number), opaque(group), key(variant), label,
                    provenance, proof, authorized)


class LedgerTests(unittest.TestCase):
    def setUp(self):
        self.base = {"가": key(1), "나": key(2), "다": key(1)}
        self.ledger = AdaptiveEvidence(self.base)

    def test_canonical_only_initial_and_immutable(self):
        before = self.ledger.grouped(OWNER)
        self.assertEqual(before[0].labels, ("가", "다"))
        self.assertTrue(all(not row.variant_links for row in before))
        self.base["가"] = key(7)
        with self.assertRaises(TypeError):
            self.ledger.canonical["가"] = key(7)
        self.assertEqual(self.ledger.canonical["가"], key(1))
        self.ledger.record(event(1, 1))
        self.assertEqual([(g.standard_key, g.labels) for g in before],
                         [(g.standard_key, g.labels) for g in self.ledger.grouped(OWNER)])

    def test_group_counts_and_conflicts(self):
        for record in (event(1, 1), event(2, 1), event(3, 2)):
            self.assertEqual(self.ledger.record(record), Outcome.RECORDED)
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].supporting_groups, 2)
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].support_fraction, 1)
        self.ledger.record(event(4, 3, "나"))
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].support_fraction, Fraction(2, 3))
        self.ledger.record(event(5, 1, "나"))
        rows = self.ledger.rank(key(9), OWNER)
        self.assertEqual([r.support_fraction for r in rows], [Fraction(1, 3)] * 2)
        self.assertEqual([r.conflicting_groups for r in rows], [1, 1])

    def test_provenance_separation(self):
        self.ledger.record(event(1, 1))
        self.assertEqual(self.ledger.record(event(2, 1, provenance=MEDIA, proof=MEDIA_PROOF)), Outcome.CONFLICT)
        self.ledger.record(event(3, 2, "나", provenance=MEDIA, proof=MEDIA_PROOF))
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].label, "가")
        self.assertEqual(self.ledger.rank(key(9), MEDIA)[0].label, "나")
        self.assertEqual(self.ledger.rank(key(9), Provenance.UNKNOWN), ())

    def test_missing_proof_never_self_trains(self):
        rows = (event(1, 1, proof=LabelProof.PREDICTION),
                event(2, 2, provenance=Provenance.UNKNOWN),
                event(3, 3, provenance=Provenance.AMBIGUOUS),
                event(4, 4, authorized=False),
                event(5, 5, provenance=MEDIA),
                event(6, 6, label="X"))
        self.assertTrue(all(self.ledger.record(r) == Outcome.UNASSIGNED for r in rows))
        self.assertEqual(self.ledger.inspect(), ())

    def test_replay_mutation_and_removal(self):
        original = event(1, 1)
        self.ledger.record(original)
        self.assertEqual(self.ledger.record(original), Outcome.REPLAY)
        self.assertEqual(self.ledger.record(event(1, 2, "나")), Outcome.CONFLICT)
        self.ledger.record(event(2, 2, "나"))
        self.assertEqual(len(self.ledger.inspect()), 2)
        self.assertTrue(self.ledger.remove(opaque(2)))
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].support_fraction, 1)
        self.assertEqual(self.ledger.record(event(2, 2, "나")), Outcome.REPLAY)
        self.assertFalse(self.ledger.remove(opaque(2)))

    def test_ties_and_variants_not_forced_into_one_group(self):
        self.ledger.record(event(1, 1))
        self.ledger.record(event(2, 2, "나"))
        self.ledger.record(event(3, 3, "가", variant=8))
        self.ledger.record(event(4, 4, "다"))
        rows = self.ledger.grouped(OWNER)
        self.assertEqual([r.standard_key for r in rows], [key(1), key(2)])
        self.assertEqual([(v, c.label) for v,c in rows[0].variant_links],
                         [(key(8), "가"), (key(9), "가"), (key(9), "다")])
        self.assertEqual(rows[1].variant_links[0][0], key(9))
        self.assertEqual(self.ledger.rank(key(9), OWNER)[0].support_fraction, Fraction(1, 3))

    def test_level_one_seed_tiers_are_not_votes(self):
        fixture = LevelOneSeed("가", key(9), key(11), SeedOrigin.SYNTHETIC_DECLARED,
                               SeedLabelProof.DECLARED_SYNTHETIC_LABEL, True)
        real_tag_fixture = LevelOneSeed("나", key(9), key(12), SeedOrigin.INDEPENDENT_VERIFIED,
                                        SeedLabelProof.INDEPENDENT_ALIGNED_LABEL, True)
        ledger = AdaptiveEvidence(self.base, [fixture, real_tag_fixture])
        self.assertEqual(ledger.rank(key(9), OWNER), ())
        self.assertEqual(ledger.rank(key(9), MEDIA), ())
        self.assertEqual(ledger.grouped(OWNER)[0].level_one_seeds, (fixture,))
        self.assertEqual(ledger.grouped(OWNER)[1].level_one_seeds, (real_tag_fixture,))
        ledger.record(event(1, 1, label="나"))
        self.assertEqual(ledger.rank(key(9), OWNER)[0].supporting_groups, 1)
        self.assertEqual(ledger.level_one_seeds, (fixture, real_tag_fixture))

    def test_seed_rejects_unknown_qc_mismatch_duplicate_or_standard(self):
        def seed(label="가", variant=9, quality=True,
                 origin=SeedOrigin.SYNTHETIC_DECLARED,
                 proof=SeedLabelProof.DECLARED_SYNTHETIC_LABEL):
            return LevelOneSeed(label, key(variant), key(11), origin, proof, quality)
        for fixtures in ([seed(label="X")], [seed(variant=1)], [seed(quality=False)],
                         [seed(origin=SeedOrigin.INDEPENDENT_VERIFIED)],
                         [seed(), seed()]):
            with self.assertRaises(ValueError):
                AdaptiveEvidence(self.base, fixtures)

    def test_budget_abstains_without_measured_redundancy(self):
        a = LevelOneSeed("가", key(8), key(11), SeedOrigin.SYNTHETIC_DECLARED,
                         SeedLabelProof.DECLARED_SYNTHETIC_LABEL, True)
        b = LevelOneSeed("가", key(9), key(12), SeedOrigin.SYNTHETIC_DECLARED,
                         SeedLabelProof.DECLARED_SYNTHETIC_LABEL, True)
        ledger = AdaptiveEvidence(self.base, [a, b])
        budget = SeedBudget(1, 1)
        self.assertFalse(plan_seed_budget(ledger, budget).fits)
        self.assertFalse(plan_seed_budget(ledger, budget,
                         [RedundancyReview(a, b, key(13), False, 0, 0, 100, 0)]).fits)
        self.assertFalse(plan_seed_budget(ledger, budget,
                         [RedundancyReview(a, b, key(13), True, 1, 0, 100, 0)]).fits)
        review = RedundancyReview(a, b, key(13), True, 0, 0, 100, 0)
        plan = plan_seed_budget(ledger, budget, [review])
        self.assertTrue(plan.fits)
        self.assertEqual(plan.retained, (b,))
        self.assertEqual(plan.excluded_redundant, (a,))
        self.assertEqual(ledger.level_one_seeds, (a, b))
        self.assertFalse(plan_seed_budget(ledger, SeedBudget(0, 0), [review]).fits)

    def test_coverage_plan_chooses_gain_not_duplicate_or_unknown(self):
        def seed(value, artifact):
            return LevelOneSeed("가", key(value), key(artifact),
                                SeedOrigin.INDEPENDENT_VERIFIED,
                                SeedLabelProof.INDEPENDENT_ALIGNED_LABEL, True)
        # Synthetic numeric fixtures only. Independently verified tag is a
        # mock contract input, not actual pronunciation proof.
        a, duplicate, bad = seed(0b11110000, 101), seed(0b11110000, 102), seed(0b11001100, 103)
        ledger = AdaptiveEvidence({"가": key(0), "나": key(255)}, [a, duplicate, bad])
        dev = [CoverageFixture(key(201), key(0b11110000), "가"),
               CoverageFixture(key(202), key(0b11110001), "가"),
               CoverageFixture(key(203), key(0b11001100), None)]
        holdout = [CoverageFixture(key(301), key(0b11110010), "가"),
                   CoverageFixture(key(302), key(0b11001101), None)]
        plan = representative_plan(ledger, SeedBudget(3, 3), dev, holdout, radius=1)
        self.assertEqual(plan.selected, (a,))
        self.assertEqual(plan.development_before.correct, 0)
        self.assertEqual(plan.development_after.correct, 2)
        self.assertEqual(plan.development_after.unknown_matched, 0)
        self.assertEqual(plan.holdout_after.correct, 1)
        self.assertEqual(plan.holdout_after.unknown_matched, 0)
        # Replace holdout with contradictory outcomes: selection is unchanged.
        changed = [CoverageFixture(key(401), key(0b11110010), "나")]
        other = representative_plan(ledger, SeedBudget(3, 3), dev, changed, radius=1)
        self.assertEqual(other.selected, plan.selected)
        self.assertEqual(other.holdout_after.wrong, 1)
        with self.assertRaises(ValueError):
            representative_plan(ledger, SeedBudget(3, 3), dev, dev, radius=1)

    def test_order_independent_distinct_event_fold(self):
        rows = [event(1, 1), event(2, 2, "나"), event(3, 3)]
        other = AdaptiveEvidence(self.base)
        for row in rows:
            self.ledger.record(row)
        for row in reversed(rows):
            other.record(row)
        self.assertEqual(self.ledger.grouped(OWNER), other.grouped(OWNER))
        self.assertEqual(self.ledger.inspect(), other.inspect())


if __name__ == "__main__":
    unittest.main()
