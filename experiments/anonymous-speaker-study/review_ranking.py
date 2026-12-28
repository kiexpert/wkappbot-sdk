"""Research-only anonymous candidate ordering. No identity, audio, or auto-accept."""
from dataclasses import dataclass
import math
from typing import Optional

# Deliberately illustrative, not trained or calibrated.
WEIGHTS = (0.40, 0.20, 0.10, 0.20, 0.10)


@dataclass(frozen=True)
class Candidate:
    # Opaque anonymous candidate number for one current segment/session only.
    index: int
    similarity: Optional[float]
    continuity: Optional[float]
    duration_support: Optional[float]
    independent_observations: Optional[int]
    noise_conflict: Optional[float]


@dataclass(frozen=True)
class Ranked:
    candidate: Candidate
    lower: float
    upper: float
    unknown: tuple[str, ...]


@dataclass(frozen=True)
class Review:
    ranked: tuple[Ranked, ...]
    # A priority hint is not a confirmed label or an accepted word.
    priority: Optional[int]
    margin: Optional[float]
    reason: str
    calibrated_probability: None = None
    automatic_accept: bool = False
    hard_exclude: bool = False


def _bounded(value):
    if value is None:
        return None
    if type(value) not in (float, int) or not math.isfinite(value) or not 0.0 <= value <= 1.0:
        raise ValueError("expected finite normalized evidence or None")
    return float(value)


def bounds(candidate: Candidate) -> Ranked:
    """Conservative evidence interval; missing dimensions are not set to zero."""
    if type(candidate.index) is not int or candidate.index < 0:
        raise ValueError("invalid anonymous candidate index")
    count = candidate.independent_observations
    if count is not None and (type(count) is not int or count < 0):
        raise ValueError("expected declared independently observed count or None")
    # Distinct detector outputs alone do not justify independent observations.
    support = None if count is None else min(count, 2) / 2.0
    conflict = _bounded(candidate.noise_conflict)
    fields = ("similarity", "continuity", "duration_support", "independent_observations", "noise_conflict")
    values = (_bounded(candidate.similarity), _bounded(candidate.continuity),
              _bounded(candidate.duration_support), support,
              None if conflict is None else 1.0 - conflict)
    lower = sum(w * v for w, v in zip(WEIGHTS, values) if v is not None)
    upper = lower + sum(w for w, v in zip(WEIGHTS, values) if v is None)
    return Ranked(candidate, min(1.0, lower), min(1.0, upper),
                  tuple(k for k, v in zip(fields, values) if v is None))


def review(candidates, *, overlap=False) -> Review:
    """Order all candidates; priority only if conservative margin is convincing."""
    if type(overlap) is not bool:
        raise ValueError("invalid overlap evidence")
    ranked = tuple(sorted((bounds(c) for c in candidates),
                          key=lambda r: (-r.lower, -r.upper, r.candidate.index)))
    if len({r.candidate.index for r in ranked}) != len(ranked):
        raise ValueError("duplicate candidate index")
    if not ranked:
        return Review(ranked, None, None, "no_candidate")
    if len(ranked) == 1:
        return Review(ranked, None, None, "no_competitor")
    best = ranked[0]
    margin = best.lower - max(r.upper for r in ranked[1:])
    # Preserve every competitor including incomplete or conflicting evidence.
    if overlap:
        return Review(ranked, None, margin, "overlap_unresolved")
    if best.unknown:
        return Review(ranked, None, margin, "missing_evidence")
    c = best.candidate
    if c.noise_conflict > 0.20:
        return Review(ranked, None, margin, "noise_conflict")
    if c.independent_observations < 2:
        return Review(ranked, None, margin, "insufficient_independent_observations")
    if c.similarity < 0.70 or best.lower < 0.75:
        return Review(ranked, None, margin, "weak_evidence")
    if margin < 0.10:
        return Review(ranked, None, margin, "ambiguous_margin")
    return Review(ranked, c.index, margin, "review_priority_only")
