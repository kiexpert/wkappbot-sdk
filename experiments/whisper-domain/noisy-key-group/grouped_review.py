"""Research-only compact-key candidate scoring and grouped presentation.

No learning, identity, automatic acceptance, or production integration.
Distances are exact observed mismatch ratios, not calibrated probabilities.
"""
from dataclasses import dataclass
from fractions import Fraction
import re

KEY_BITS = 256
FULL_MASK = (1 << KEY_BITS) - 1


def _key_int(key: str) -> int:
    if not isinstance(key, str) or not re.fullmatch(r"[0-9a-f]{64}", key):
        raise ValueError("expected canonical 256-bit lowercase hex")
    return int(key, 16)


@dataclass(frozen=True)
class ObservedView:
    key: str
    observed: str

    def __post_init__(self):
        _key_int(self.key)
        _key_int(self.observed)


@dataclass(frozen=True)
class CandidateLink:
    standard: str
    variant: str
    distance_num: int
    distance_den: int

    def __post_init__(self):
        _key_int(self.standard)
        if not isinstance(self.variant, str) or not self.variant:
            raise ValueError("invalid variant identifier")
        if (type(self.distance_num) is not int or type(self.distance_den) is not int
                or not 0 <= self.distance_num <= self.distance_den
                or self.distance_den < 1):
            raise ValueError("invalid distance")

    @property
    def distance(self):
        return Fraction(self.distance_num, self.distance_den)


def _canonical_inventory(standard_keys):
    keys = tuple(standard_keys)
    if len(set(keys)) != len(keys):
        raise ValueError("duplicate canonical key")
    return tuple(sorted((key, _key_int(key)) for key in keys))


def candidate_links(standard_keys, variant, views, *, shortlist=5, method="sum"):
    """Return nearest groups including all equal-distance boundary ties.

    Exactly one to three explicitly observed views are supported. Missing bits
    are masked, not guessed. Repeated observations are not independent evidence;
    sum denominator counts all observed positions with multiplicity.
    Majority discards tied bits. No evidence produces no links.
    Caller remains responsible for retaining original unassigned observations.
    """
    if type(shortlist) is not int or shortlist < 1:
        raise ValueError("invalid shortlist")
    if not isinstance(variant, str) or not variant:
        raise ValueError("invalid variant identifier")
    inventory = _canonical_inventory(standard_keys)
    views = tuple(views)
    if not 1 <= len(views) <= 3 or any(not isinstance(view, ObservedView) for view in views):
        raise ValueError("expected one to three observed views")
    pairs = tuple((_key_int(view.key), _key_int(view.observed)) for view in views)
    if method == "majority":
        ones = zeros = 0
        for bit in range(KEY_BITS):
            b = 1 << bit
            count_one = sum(bool(value & b) and bool(mask & b) for value, mask in pairs)
            count_zero = sum(not bool(value & b) and bool(mask & b) for value, mask in pairs)
            if count_one > count_zero:
                ones |= b
            elif count_zero > count_one:
                zeros |= b
        pairs = ((ones, ones | zeros),)
    elif method != "sum":
        raise ValueError("unknown score method")
    denominator = sum(mask.bit_count() for _, mask in pairs)
    if not denominator or not inventory:
        return ()
    # Every candidate in this query shares the same positive denominator.
    # Integer mismatch ordering and the boundary are therefore exactly the
    # rational ordering, including ties. Only materialize returned links.
    ranked = sorted((sum(((ref ^ value) & mask).bit_count()
                         for value, mask in pairs), key)
                    for key, ref in inventory)
    cutoff = ranked[min(shortlist, len(ranked)) - 1][0]
    return tuple(CandidateLink(key, variant, mismatch, denominator)
                 for mismatch, key in ranked if mismatch <= cutoff)


@dataclass(frozen=True)
class GroupedRow:
    standard: str
    link: CandidateLink | None


def grouped_rows(standard_keys, links):
    """Canonical order first; each standard precedes its candidate links.

    A variant may link to several groups. Exact rational score then stable
    variant identifier orders links within a group. The stable key comparator
    and canonical inventory are not changed by candidate insertion.
    """
    inventory = _canonical_inventory(standard_keys)
    grouped = {key: [] for key, _ in inventory}
    seen = set()
    for link in links:
        if not isinstance(link, CandidateLink) or link.standard not in grouped:
            raise ValueError("unknown candidate group")
        pair = (link.standard, link.variant)
        if pair in seen:
            raise ValueError("duplicate candidate link")
        seen.add(pair)
        grouped[link.standard].append(link)
    rows = []
    for key, _ in inventory:
        rows.append(GroupedRow(key, None))
        rows.extend(GroupedRow(key, link) for link in
                    sorted(grouped[key], key=lambda link: (link.distance, link.variant)))
    return tuple(rows)
