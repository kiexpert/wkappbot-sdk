"""Synthetic-fixture adaptive review ledger, not a production trust provider.

The existing text archive cannot authenticate acoustic alignment or source
provenance. A future trusted provider would have to validate those facts
before constructing these inputs. This module performs no capture, inference,
identity enrollment, persistence, network, automatic acceptance, or learning
from its own predictions.
"""
from dataclasses import dataclass
from fractions import Fraction
from collections import defaultdict
from types import MappingProxyType
from enum import Enum
import re


class Provenance(Enum):
    OWNER_CONFIRMED_SPEECH = "owner_confirmed_speech"
    KNOWN_MEDIA = "known_media"
    UNKNOWN = "unknown"
    AMBIGUOUS = "ambiguous"


class LabelProof(Enum):
    OWNER_ALIGNED_CORRECTION = "owner_aligned_correction"
    VERIFIED_MEDIA_ALIGNMENT = "verified_media_alignment"
    PREDICTION = "prediction"
    UNKNOWN = "unknown"


class SeedOrigin(Enum):
    SYNTHETIC_DECLARED = "synthetic_declared"
    INDEPENDENT_VERIFIED = "independent_verified"


class SeedLabelProof(Enum):
    DECLARED_SYNTHETIC_LABEL = "declared_synthetic_label"
    INDEPENDENT_ALIGNED_LABEL = "independent_aligned_label"


@dataclass(frozen=True)
class LevelOneSeed:
    """Explicit externally QC-checked source variant (fixture contract only).

    Artifact SHA names immutable source evidence; this module neither verifies
    bytes nor computes acoustic quality. Synthetic declared labels never count
    as independent real observations or correction support.
    """
    label: str
    variant_key: str
    artifact_sha256: str
    origin: SeedOrigin
    label_proof: SeedLabelProof
    quality_checked: bool

    def __post_init__(self):
        _hex(self.variant_key, 64)
        _hex(self.artifact_sha256, 64)
        if not isinstance(self.label, str) or not self.label:
            raise ValueError("invalid seed label")
        if not isinstance(self.origin, SeedOrigin) or not isinstance(self.label_proof, SeedLabelProof):
            raise ValueError("invalid seed origin")
        if type(self.quality_checked) is not bool:
            raise ValueError("invalid quality flag")


class Outcome(Enum):
    RECORDED = "recorded"
    UNASSIGNED = "unassigned"
    REPLAY = "replay"
    CONFLICT = "conflict"


PROOFS = {
    Provenance.OWNER_CONFIRMED_SPEECH: LabelProof.OWNER_ALIGNED_CORRECTION,
    Provenance.KNOWN_MEDIA: LabelProof.VERIFIED_MEDIA_ALIGNMENT,
}


def _hex(value, length):
    if not isinstance(value, str) or re.fullmatch(r"[0-9a-f]{%d}" % length, value) is None:
        raise ValueError("invalid opaque fixture ID or compact key")
    return value


@dataclass(frozen=True)
class Evidence:
    # Opaque observation ID must be stable for repeat processing of the same
    # observation; distinct group ID is a trusted source/session bundle, not
    # inferred identity. These IDs are in-memory synthetic fixtures only.
    observation_id: str
    source_group: str
    variant_key: str
    label: str
    provenance: Provenance
    label_proof: LabelProof
    locally_authorized: bool

    def __post_init__(self):
        _hex(self.observation_id, 32)
        _hex(self.source_group, 32)
        _hex(self.variant_key, 64)
        if not isinstance(self.label, str) or not self.label:
            raise ValueError("invalid label")
        if not isinstance(self.provenance, Provenance) or not isinstance(self.label_proof, LabelProof):
            raise ValueError("invalid evidence category")
        if type(self.locally_authorized) is not bool:
            raise ValueError("invalid authorization flag")


@dataclass(frozen=True)
class Candidate:
    label: str
    standard_key: str
    supporting_groups: int
    all_groups: int
    conflicting_groups: int

    @property
    def support_fraction(self):
        return Fraction(self.supporting_groups, self.all_groups)


@dataclass(frozen=True)
class CanonicalGroup:
    standard_key: str
    labels: tuple
    # Review candidates only; a variant may have links to multiple groups.
    variant_links: tuple
    level_one_seeds: tuple


class AdaptiveEvidence:
    def __init__(self, canonical, level_one_seeds=()):
        # Separate immutable spelling→standard association; multiple spellings
        # may share a key without falsely resolving that collision.
        backbone = dict(canonical)
        if not backbone or any(not isinstance(label, str) or not label for label in backbone):
            raise ValueError("invalid canonical inventory")
        for key in backbone.values():
            _hex(key, 64)
        self._canonical = MappingProxyType(backbone)
        seed_proofs = {
            SeedOrigin.SYNTHETIC_DECLARED: SeedLabelProof.DECLARED_SYNTHETIC_LABEL,
            SeedOrigin.INDEPENDENT_VERIFIED: SeedLabelProof.INDEPENDENT_ALIGNED_LABEL,
        }
        seeds = []
        seen = set()
        for seed in level_one_seeds:
            if (not isinstance(seed, LevelOneSeed) or seed.label not in backbone
                    or not seed.quality_checked or seed.label_proof != seed_proofs[seed.origin]
                    or seed.variant_key == backbone[seed.label]):
                raise ValueError("inadmissible level-one seed")
            source = (seed.label, seed.variant_key, seed.artifact_sha256)
            if source in seen:
                raise ValueError("duplicate level-one seed source")
            seen.add(source)
            seeds.append(seed)
        self._seeds = tuple(sorted(seeds, key=lambda seed: (
            backbone[seed.label], seed.variant_key, seed.label, seed.artifact_sha256,
            seed.origin.value)))
        self._records = {}
        self._removed = set()
        self._group_classes = {}

    @property
    def canonical(self):
        return self._canonical

    @property
    def level_one_seeds(self):
        return self._seeds

    def record(self, evidence):
        if not isinstance(evidence, Evidence):
            raise ValueError("invalid evidence")
        # Exact existing observation IDs cannot become a new vote by replay,
        # mutation, or reintroduction after deletion during this ledger lifetime.
        if evidence.observation_id in self._removed:
            return Outcome.REPLAY
        old = self._records.get(evidence.observation_id)
        if old is not None:
            return Outcome.REPLAY if old == evidence else Outcome.CONFLICT
        if (not evidence.locally_authorized or evidence.provenance not in PROOFS
                or evidence.label_proof != PROOFS[evidence.provenance]
                or evidence.label not in self._canonical):
            return Outcome.UNASSIGNED
        prior = self._group_classes.get(evidence.source_group)
        if prior is not None and prior != evidence.provenance:
            return Outcome.CONFLICT
        self._group_classes[evidence.source_group] = evidence.provenance
        self._records[evidence.observation_id] = evidence
        return Outcome.RECORDED

    def inspect(self):
        return tuple(self._records[k] for k in sorted(self._records))

    def remove(self, observation_id):
        _hex(observation_id, 32)
        if observation_id not in self._records:
            return False
        del self._records[observation_id]
        self._removed.add(observation_id)
        return True

    def rank(self, variant_key, provenance):
        _hex(variant_key, 64)
        if not isinstance(provenance, Provenance):
            raise ValueError("invalid provenance")
        if provenance not in PROOFS:
            return ()
        groups = defaultdict(set)
        for evidence in self._records.values():
            if evidence.variant_key == variant_key and evidence.provenance == provenance:
                groups[evidence.source_group].add(evidence.label)
        # Uncertain evidence cannot recruit itself. Repeated group has one
        # vote at most. Both contrary labels and conflicting groups remain in
        # the denominator; a conflict contributes zero supporting votes.
        if not groups:
            return ()
        labels = set().union(*groups.values())
        conflicts = sum(len(group) > 1 for group in groups.values())
        candidates = [Candidate(label, self._canonical[label],
                                sum(group == {label} for group in groups.values()),
                                len(groups), conflicts) for label in labels]
        return tuple(sorted(candidates, key=lambda row: (-row.support_fraction, row.standard_key, row.label)))

    def grouped(self, provenance):
        if not isinstance(provenance, Provenance):
            raise ValueError("invalid provenance")
        labels = defaultdict(list)
        for label, key in self._canonical.items():
            labels[key].append(label)
        links = defaultdict(list)
        seeds = defaultdict(list)
        for seed in self._seeds:
            seeds[self._canonical[seed.label]].append(seed)
        variants = {r.variant_key for r in self._records.values() if r.provenance == provenance}
        for variant in variants:
            for candidate in self.rank(variant, provenance):
                links[candidate.standard_key].append((variant, candidate))
        return tuple(CanonicalGroup(key, tuple(sorted(labels[key])),
                                   tuple(sorted(links[key], key=lambda link: (
                                       -link[1].support_fraction, link[0], link[1].label))), tuple(seeds[key]))
                     for key in sorted(labels))


@dataclass(frozen=True)
class SeedBudget:
    """Configurable group-wide/total limits, not measured optimal values."""
    total: int
    per_group: int

    def __post_init__(self):
        if any(type(v) is not int or v < 0 for v in (self.total, self.per_group)):
            raise ValueError("invalid budget")


@dataclass(frozen=True)
class RedundancyReview:
    """Fixture contract for an external independent measured comparison.

    No such actual report is obtained here. Never infer quality from a hash.
    """
    candidate: LevelOneSeed
    replacement: LevelOneSeed
    report_sha256: str
    independent_holdout: bool
    accuracy_loss: int
    ambiguity_increase: int
    bytes_saved: int
    latency_increase_us: int

    def admissible(self):
        _hex(self.report_sha256, 64)
        if any(type(v) is not int for v in (self.accuracy_loss, self.ambiguity_increase,
                                           self.bytes_saved, self.latency_increase_us)):
            raise ValueError("invalid measured outcome")
        return (isinstance(self.candidate, LevelOneSeed)
                and isinstance(self.replacement, LevelOneSeed)
                and self.candidate != self.replacement
                and self.candidate.label == self.replacement.label
                and self.candidate.origin == self.replacement.origin
                and self.independent_holdout is True and self.accuracy_loss == 0
                and self.ambiguity_increase <= 0 and self.bytes_saved > 0
                and self.latency_increase_us <= 0)


@dataclass(frozen=True)
class BudgetPlan:
    fits: bool
    retained: tuple
    excluded_redundant: tuple


def plan_seed_budget(ledger, budget, reviews=()):
    """Non-mutating plan or complete abstention; no canonical/real evidence removal."""
    if not isinstance(ledger, AdaptiveEvidence) or not isinstance(budget, SeedBudget):
        raise ValueError("invalid budget context")
    initial = ledger.level_one_seeds
    remaining = set(initial)
    protected = set()

    def group(seed):
        return ledger.canonical[seed.label]

    def over():
        per_group = defaultdict(set)
        for seed in remaining:
            per_group[group(seed)].add(seed.variant_key)
        return ({key for key, variants in per_group.items() if len(variants) > budget.per_group},
                sum(map(len, per_group.values())) > budget.total)

    candidates = []
    for review in reviews:
        if not isinstance(review, RedundancyReview):
            raise ValueError("invalid report")
        if (review.admissible() and review.candidate in remaining
                and review.replacement in remaining
                and review.candidate.origin == SeedOrigin.SYNTHETIC_DECLARED):
            candidates.append(review)
    candidates.sort(key=lambda r: (-r.bytes_saved, r.candidate.variant_key,
                                    r.candidate.label, r.candidate.artifact_sha256,
                                    r.replacement.variant_key, r.replacement.artifact_sha256,
                                    r.report_sha256))
    for review in candidates:
        oversized, total_oversized = over()
        if not oversized and not total_oversized:
            break
        seed, replacement = review.candidate, review.replacement
        if (seed in remaining and replacement in remaining and seed not in protected
                and (group(seed) in oversized or total_oversized)):
            remaining.remove(seed)
            protected.add(replacement)
    oversized, total_oversized = over()
    if oversized or total_oversized:
        return BudgetPlan(False, initial, ())
    return BudgetPlan(True, tuple(s for s in initial if s in remaining),
                      tuple(s for s in initial if s not in remaining))


@dataclass(frozen=True)
class CoverageFixture:
    """Externally labeled development or evaluation fixture, no audio."""
    source_artifact: str
    key: str
    label: str | None

    def __post_init__(self):
        _hex(self.source_artifact, 64)
        _hex(self.key, 64)
        if self.label is not None and (not isinstance(self.label, str) or not self.label):
            raise ValueError("invalid fixture label")


@dataclass(frozen=True)
class CoverageCounts:
    correct: int
    wrong: int
    ambiguous: int
    unknown_matched: int
    no_match: int


@dataclass(frozen=True)
class RepresentativePlan:
    selected: tuple
    development_before: CoverageCounts
    development_after: CoverageCounts
    holdout_before: CoverageCounts
    holdout_after: CoverageCounts


def representative_plan(ledger, budget, development, holdout, radius):
    """Toy greedy development coverage plan; holdout never influences choice.

    Only independently checked seed labels may be considered. Inputs and
    source independence are contract fixtures, not verified real recordings.
    Fixed explicit radius; keep every alias on nearest distance ties. Each
    selected seed link costs one unit, not inferred bytes. This proposes a
    subset without mutating the complete evidence inventory or accepting
    predictions. Real DB bytes/latency must be measured separately.
    """
    if not isinstance(ledger, AdaptiveEvidence) or not isinstance(budget, SeedBudget):
        raise ValueError("invalid plan context")
    if type(radius) is not int or not 0 <= radius <= 256:
        raise ValueError("invalid radius")
    development, holdout = tuple(development), tuple(holdout)
    if not development or not holdout:
        raise ValueError("development and independent holdout required")
    for row in development + holdout:
        if not isinstance(row, CoverageFixture) or (row.label is not None and row.label not in ledger.canonical):
            raise ValueError("invalid coverage fixture")
    dev_sources = {row.source_artifact for row in development}
    hold_sources = {row.source_artifact for row in holdout}
    seed_sources = {seed.artifact_sha256 for seed in ledger.level_one_seeds}
    if (len(dev_sources) != len(development) or len(hold_sources) != len(holdout)
            or dev_sources & hold_sources or (dev_sources | hold_sources) & seed_sources):
        raise ValueError("fixture source overlap")

    def measure(rows, selected):
        points = [(int(key, 16), label) for label, key in ledger.canonical.items()]
        points.extend((int(seed.variant_key, 16), seed.label) for seed in selected)
        counts = [0] * 5
        for row in rows:
            q = int(row.key, 16)
            distances = [((q ^ key).bit_count(), label) for key, label in points]
            best = min(d for d, _ in distances)
            labels = {label for d, label in distances if d == best}
            if best > radius:
                counts[4] += 1
            elif len(labels) > 1:
                counts[2] += 1
            elif row.label is None:
                counts[3] += 1
            elif labels == {row.label}:
                counts[0] += 1
            else:
                counts[1] += 1
        return CoverageCounts(*counts)

    selected = []
    remaining = [s for s in ledger.level_one_seeds if s.origin == SeedOrigin.INDEPENDENT_VERIFIED]
    baseline = measure(development, ())
    dev = baseline
    while len(selected) < budget.total:
        eligible = []
        for seed in remaining:
            if any(s.label == seed.label and s.variant_key == seed.variant_key for s in selected):
                continue
            group = ledger.canonical[seed.label]
            if sum(ledger.canonical[s.label] == group for s in selected) >= budget.per_group:
                continue
            candidate = measure(development, selected + [seed])
            gain = candidate.correct - dev.correct
            if (gain > 0 and candidate.wrong <= dev.wrong
                    and candidate.ambiguous <= dev.ambiguous
                    and candidate.unknown_matched <= dev.unknown_matched):
                eligible.append((-gain, seed.variant_key, seed.label, seed.artifact_sha256,
                                 seed, candidate))
        if not eligible:
            break
        _, _, _, _, seed, dev = min(eligible, key=lambda item: item[:4])
        selected.append(seed)
        remaining.remove(seed)
    return RepresentativePlan(tuple(selected), baseline, dev,
                              measure(holdout, ()), measure(holdout, selected))
