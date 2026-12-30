"""Offline checks: no audio or DB required."""
import hashlib
import json
from pathlib import Path
import struct
import unittest
D=Path(__file__).resolve().parent

class ReceiptTest(unittest.TestCase):
    def setUp(self):
        self.sources=json.loads((D/'sources.json').read_text())
        self.rows=json.loads((D/'human-observations.json').read_text())
        self.summary=json.loads((D/'human-summary.json').read_text())
    def test_provenance_and_counts(self):
        self.assertEqual(len(self.sources),25)
        self.assertEqual(len({r['sha256'] for r in self.sources}),25)
        self.assertEqual(len({r['label'] for r in self.sources}),24)
        refs={r['pageid']:r for r in self.sources}
        self.assertEqual(len(self.rows),75)
        self.assertEqual(sum(len(r['codes']) for r in self.rows),2149)
        for r in self.rows:
            self.assertEqual(r['sha256'],refs[r['pageid']]['sha256'])
            self.assertEqual(r['label'],refs[r['pageid']]['label'])
            self.assertEqual(r['license'],'CC0')
            self.assertEqual(r['non_t0_resonance'],'UNKNOWN')
            self.assertEqual(r['verified_hits'],0)
            self.assertIsNone(r['canonical_id'])
            self.assertFalse(r['autoaccept'] or r['training'] or r['standard'])
            for code in r['codes']:
                self.assertTrue(0<=code<32768)
                self.assertEqual(len({(code>>s)&7 for s in (0,3,6,9,12)}),5)
    def test_full_denominator(self):
        for rate,arms in self.summary['rate_results'].items():
            for name,value in arms.items():
                a=[r[name] for r in self.rows if r['rate']==rate]
                self.assertEqual(value['n'],len(a))
                self.assertEqual(value['top1'],sum(r['top1'] for r in a))
                self.assertEqual(value['top5'],sum(r['top5'] for r in a))
                self.assertEqual(value['overflow'],sum(r['status']=='SHORTLIST_OVERFLOW' for r in a))
                self.assertEqual(value['top1'],0)
        self.assertEqual(sum(a['B2_40']['overflow'] for a in self.summary['rate_results'].values()),11)
        self.assertEqual(sum(a['B2_96']['overflow'] for a in self.summary['rate_results'].values()),0)

if __name__=='__main__':unittest.main()
