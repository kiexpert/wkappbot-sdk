"""Offline exact-artifact and fail-closed encoding checks; no audio/network."""
import hashlib
import json
from pathlib import Path
import struct
import unittest

D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
def doc(path):return json.loads((D/path).read_bytes())
def packed(words):return struct.pack('<'+'H'*len(words),*words)

class Evidence(unittest.TestCase):
    def test_original_whisper_and_native_replays(self):
        m=doc('whisper/measurement.json');n=doc('whisper/native-measurement.json')
        self.assertEqual(n['frame_measurement_sha'],H((D/'whisper/measurement.json').read_bytes()))
        self.assertEqual((m['selected_context_frames'],m['highbit_set'],m['unknown_highbit_zero']),(497,0,497))
        self.assertEqual((m['source_count'],m['valid_variants'],n['valid_replays']),(2,8,8))
        self.assertEqual(n['confirmed_hits'],0)
        self.assertFalse(m['autoaccept'])
        self.assertTrue(all(x['low15_sha256']==x['versioned_words_sha256'] for x in m['observations']))
        self.assertTrue(all(x['alignment'].startswith('UNKNOWN') for x in n['observations']))
    def test_actual_room_channels_are_unknown(self):
        m=doc('ami/results.json')
        self.assertEqual(len(m['pairs']),3)
        self.assertEqual(sum(x['metrics']['frames20ms'] for x in m['pairs']),636)
        for x in m['pairs']:
            self.assertEqual(x['near']['samples'],x['far']['samples'])
            self.assertEqual(x['metrics']['non_t0_class'],'UNKNOWN')
            self.assertLessEqual(0,x['metrics']['scalar_residual_fraction'])
            self.assertLessEqual(x['metrics']['scalar_residual_fraction'],1)
    def test_actual_korean_native_frame_windows(self):
        m=doc('korean/actual-receipt.json');a=doc('korean/aggregate.json')
        self.assertEqual(H((D/'korean/actual-receipt.json').read_bytes()),a['receipt_sha'])
        self.assertEqual((m['actual_sources'],m['actual_observations'],m['rank_codes']),(1,4,351))
        self.assertFalse(m['bit15_assigned'])
        self.assertEqual(m['confirmed_hits'],0)
        self.assertEqual(sum(len(x['native_candidates']) for x in m['observations']),213)
        self.assertEqual(sum(len(x['event_alignment']) for x in m['observations']),31)
        for x in m['observations']:
            f=x['frame_sidecar'];words=f['codes']
            self.assertEqual(H(packed(words)),f['packed_rank_sha256'])
            self.assertTrue(all(0<=v<=32767 for v in words))
            self.assertFalse(f['bit15_assigned'])
            self.assertEqual(x['confirmed_hits'],0)
            self.assertFalse(x['autoaccept'])
            self.assertTrue(f['exact_low15_parity'])
    def test_controlled_human_measured_rir_raw_vs_canonical(self):
        m=doc('measured-rir/measurement.json');r=doc('measured-rir/ir-receipt.json')
        self.assertFalse(m['product_qualified'])
        self.assertEqual(m['verified_hits'],0)
        self.assertEqual(m['semantic_version'],'controlled-rir-tail-review-v1')
        self.assertIn('not a field-recorded',m['simulation'])
        pins={f['sha256'] for f in r['files']}
        self.assertEqual(sum(x['selected_frames'] for x in m['observations']),84)
        self.assertEqual(sum(x['known_constructed_tail'] for x in m['observations']),6)
        for x in m['observations']:
            self.assertIn(x['room_IR_sha256'],pins)
            self.assertEqual(len(x['raw_flagged_words']),len(x['canonical_low15_words']))
            self.assertEqual(H(packed(x['raw_flagged_words'])),x['raw_flagged_sha256'])
            self.assertEqual(H(packed(x['canonical_low15_words'])),x['canonical_low15_sha256'])
            self.assertNotEqual(x['raw_flagged_sha256'],x['canonical_low15_sha256'])
            self.assertEqual([w&0x7fff for w in x['raw_flagged_words']],x['canonical_low15_words'])
            self.assertEqual([w>>15 for w in x['raw_flagged_words']],x['known_flag_mask'])
            self.assertEqual(sum(x['known_flag_mask']),x['known_constructed_tail'])
            for f,k in zip(x['frame_evidence'],x['known_flag_mask'],strict=True):
                if k:
                    self.assertGreaterEqual(f['start_sample'],m['source']['source_samples']+x['source_early_window_samples']-1)
                    self.assertLess(f['early_power'],1e-12)
                    self.assertGreaterEqual(f['late_power'],512e-6)
                    self.assertEqual(f['classification'],'CONTROLLED_POST_SUPPORT_TAIL')
                else:self.assertEqual(f['classification'],'UNKNOWN')
            self.assertFalse(x['product_qualified'])
            self.assertEqual(x['confirmed_hits'],0)
if __name__=='__main__':unittest.main(verbosity=2)
