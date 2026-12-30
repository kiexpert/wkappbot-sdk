"""Research-only Rank15 span metadata adapter (actual ABI4 event semantics).

Noargs: help; --test: deterministic interface fixtures, not audio or classifier.
No writes, no DB migration, no model or runtime capture, no verified labels.
"""
import argparse
from dataclasses import dataclass
import hashlib
import struct
import unittest

CODEC = "rank15-u16le-v1"
EVIDENCE_NAMES = ((1, "rise"), (2, "flux"), (4, "shape"),
                  (8, "strict-shape"), (16, "theta-rhythm"))
EVIDENCE_VERSION = "wkhush-abi4-resonance-span-review-v1"

@dataclass(frozen=True)
class Candidate:
    # exact fields passed by wk_resonance_jni.cpp Native_candidates.
    id: int
    born_ms: int
    last_support_ms: int
    evidence: int
    cross_support: int

def checked_int(value, minimum, maximum):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError("invalid integer metadata")
    return value

def from_native_record(record):
    if len(record) != 5:
        raise ValueError("expected five JNI longs")
    p = Candidate(*record)
    checked_int(p.id, 0, 2**63-1)
    checked_int(p.born_ms, 0, (2**63-1-2240)//16)
    checked_int(p.last_support_ms, p.born_ms, (2**63-1)//16)
    checked_int(p.evidence, 1, 31)
    checked_int(p.cross_support, 0, 2**32-1)
    return p

def span_review(record, pcm_count, words):
    """Match existing Android extraction window and preserve provisional tags.

    Caller must supply exact same route, exact retained span, no gap or stale
    candidate. No sample timestamps survive current RetrySoundCode.sketch,
    so this adapter cannot establish per-word alignment or set bit15.
    It accepts only original v1 words: a preflagged/unknown codec is rejected.
    """
    p = from_native_record(record)
    start = max(0, p.born_ms*16-640)
    end = p.born_ms*16+2240
    if checked_int(pcm_count, 2240, 2880) != end-start:
        raise ValueError("span length does not match actual source contract")
    if not 1 <= len(words) <= 128:
        raise ValueError("invalid code count")
    for w in words:
        checked_int(w, 0, 32767)
        if len({(w >> s) & 7 for s in (0,3,6,9,12)}) != 5:
            raise ValueError("invalid five-band Rank15 word")
    blob = struct.pack("<"+"H"*len(words), *words)
    raw_sha = hashlib.sha256(blob).hexdigest()
    # v1 admission already requires every high bit clear. An eventual
    # flagged codec must use the exact wk_token_spec.hpp functions; no
    # second implementation or silent masking of unknown inputs here.
    canonical_sha = raw_sha
    return {
        "codec": CODEC, "evidence_version": EVIDENCE_VERSION,
        "raw_sha256": raw_sha, "canonical_low15_sha256": canonical_sha,
        "span_samples": pcm_count, "code_count": len(words),
        "provisional_evidence": [name for bit,name in EVIDENCE_NAMES if p.evidence&bit],
        "cross_support": p.cross_support,
        # No event-level observation proves physical T0 or a tail classification.
        "frame_alignment": "unavailable",
        "t0_classification": "unknown",
        "non_t0_flagged_words": 0,
        "unknown_words": len(words),
        "verified_hits_increment": 0,
        "product_qualified": False,
    }

class AdapterTests(unittest.TestCase):
    def test_rise_rhythm_and_cross_support_remain_unknown(self):
        words = [668, 5350]
        r = span_review([1, 100, 105, 17, 3], 2880, words)
        self.assertEqual(r["provisional_evidence"], ["rise","theta-rhythm"])
        self.assertEqual(r["cross_support"], 3)
        self.assertEqual(r["raw_sha256"], r["canonical_low15_sha256"])
        self.assertEqual(r["unknown_words"], 2)
        self.assertEqual(r["non_t0_flagged_words"], 0)
        self.assertEqual(r["verified_hits_increment"], 0)
        self.assertFalse(r["product_qualified"])

    def test_startup_clipping(self):
        self.assertEqual(span_review([0, 10, 10, 4, 0], 2400, [668])["span_samples"], 2400)

    def test_reject_bad_metadata_and_words(self):
        for rec,n,w in [
            ([1,100,100,32,0],2880,[668]),
            ([1,100,90,1,0],2880,[668]),
            ([1,100,100,1,0],2879,[668]),
            ([1,100,100,1,0],2880,[668|0x8000]),
            ([1,100,100,1,0],2880,[0]),
            ([1,100,100,1,0],2880,[]),
            ([1,True,100,1,0],2880,[668]),
            ([1,100,100,1,-1],2880,[668]),
        ]:
            with self.subTest(rec=rec, n=n, w=w), self.assertRaises(ValueError):
                span_review(rec,n,w)

if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test",action="store_true")
    args=parser.parse_args()
    if args.test:
        unittest.main(argv=["review_adapter.py"], verbosity=2)
    else:
        parser.print_help()
