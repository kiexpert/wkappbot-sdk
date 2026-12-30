"""Offline proof checks; hypothetical flag exercise never becomes measured evidence."""
import hashlib,json,struct,unittest
from pathlib import Path
D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
PACK=lambda words:struct.pack('<'+'H'*len(words),*words)
class TestReview(unittest.TestCase):
    def test_exact_projection(self):
        p=json.loads((D/'prior.json').read_text())
        m=json.loads((D/'measurement.json').read_text())
        expected={(r['source_id'],r['rate']):r for r in p['candidates']}
        self.assertEqual(m['valid_variants'],8);self.assertEqual(m['selected_context_frames'],497)
        self.assertEqual(m['errors'],[])
        for o in m['observations']:
            q=expected[(o['source_id'],o['dependent_rate'])]
            self.assertEqual(o['pcm_sha'],q['pcm_sha'])
            w=[x['versioned_word'] for x in o['frame_contexts']]
            self.assertEqual([v&0x7fff for v in w],q['codes'])
            self.assertEqual(H(PACK(w)),o['versioned_words_sha256'])
            self.assertEqual(H(PACK(q['codes'])),o['low15_sha256'])
            for f in o['frame_contexts']:
                self.assertEqual(f['state'],'UNKNOWN_NO_PER_WORD_CLASSIFIER')
                self.assertEqual(f['highbit'],0)
                self.assertEqual(f['versioned_word'],f['legacy_low15'])
                self.assertLessEqual(f['end_sample_exclusive'],o['sample_count'])
    def test_hypothetical_highbit_projection_not_observation(self):
        m=json.loads((D/'measurement.json').read_text())
        original=[f['legacy_low15'] for f in m['observations'][0]['frame_contexts']]
        fake=original.copy();fake[0]|=0x8000
        self.assertNotEqual(H(PACK(fake)),H(PACK(original)))
        self.assertEqual([x&0x7fff for x in fake],original)
        self.assertEqual(m['highbit_set'],0)
    @unittest.skipUnless((D/'native-measurement.json').exists(),'native replay unavailable')
    def test_native_span_only(self):
        n=json.loads((D/'native-measurement.json').read_text())
        m=json.loads((D/'measurement.json').read_text())
        self.assertEqual(n['frame_measurement_sha'],H((D/'measurement.json').read_bytes()))
        refs={(r['source_id'],r['dependent_rate']):r for r in m['observations']}
        for o in n['observations']:
            self.assertEqual(o['pcm_sha'],refs[(o['source_id'],o['dependent_rate'])]['pcm_sha'])
            self.assertEqual(o['alignment'],'UNKNOWN_NO_PER_WORD_NATIVE_CLASSIFIER')
            self.assertEqual(o['span_events'][-1]['status'],'ended')
            self.assertFalse(any('speaker_hint' in r or 'bc1' in r for r in o['span_events']))
if __name__=='__main__':unittest.main()
