import hashlib,json,pathlib,re,unittest
from build_manifest import is_syllable,PRIOR_REPORT_SHA
P=pathlib.Path(__file__).resolve().parent
class Manifest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):cls.m=json.loads((P/'manifest.json').read_text(encoding='utf-8'))
    def test_no_acoustic_claim(self):
        m=self.m;self.assertEqual(m['status'],'METADATA_ONLY_NO_AUDIO_NO_ACOUSTIC_MEASUREMENT');self.assertEqual(m['eligible_for_training_or_measured_holdout_count'],0);self.assertFalse(m['independent_human_train_holdout_possible'])
        for r in m['rows']:
            self.assertIsNone(r['waveform_sha256']);self.assertFalse(r['pronunciation_verified']);self.assertEqual(r['status'],'METADATA_QUALIFIED_AUDIO_UNCHECKED')
    def test_exact_prior_exclusions(self):
        p=P.parent/'system-80-audit'/'report.json';self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),PRIOR_REPORT_SHA)
        old=json.loads(p.read_text())['rows'];a=self.m['prior_exclusions'];self.assertEqual({r['previous_audio_sha256'] for r in a},{r['source_sha256'] for r in old});self.assertEqual({r['source_page'] for r in a},{r['source_page'] for r in old})
        self.assertFalse({r['current_commons_sha1'] for r in a}&{r['commons_sha1'] for r in self.m['rows']});self.assertFalse({r['label'] for r in a}&{r['label'] for r in self.m['rows']})
    def test_strict_metadata(self):
        m=self.m;r=m['rows'];self.assertEqual(len(r),39);self.assertEqual(len({z['label'] for z in r}),39);self.assertEqual(len({z['commons_sha1'] for z in r}),39)
        for z in r:
            self.assertTrue(is_syllable(z['label']));self.assertEqual(z['license'],'CC0');self.assertEqual(z['language_id'],'Q9176');self.assertEqual(z['mime'],'audio/wav');self.assertRegex(z['commons_sha1'],'^[0-9a-f]{40}$');self.assertTrue(z['direct_audio_url'].startswith('https://upload.wikimedia.org/wikipedia/commons/') and z['direct_audio_url'].endswith('.wav'));self.assertNotIn('?',z['direct_audio_url']);self.assertGreater(z['revision_id'],0)
        self.assertEqual(len(m['excluded']),4);self.assertTrue(all(z['license']=='CC BY-SA 4.0' for z in m['excluded']))
    def test_split_impossibility(self):
        self.assertEqual(sorted(self.m['declared_group_counts'].values()),[1,38]);self.assertEqual(self.m['same_label_multiple_declared_groups'],0)
if __name__=='__main__':unittest.main()
