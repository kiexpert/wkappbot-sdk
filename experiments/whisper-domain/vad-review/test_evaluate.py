import unittest,json,copy
from pathlib import Path
from evaluate import error_counts,summary,VAD_SETTINGS,validate_row
class Tests(unittest.TestCase):
    def test_edit(self):
        self.assertEqual(error_counts(['a','b','c'],['a','x','c','d']),{'substitutions':1,'deletions':0,'insertions':1,'word_edits':2,'recognized_words':4})
        self.assertEqual(error_counts(['a','b'],[])['deletions'],2)
        self.assertEqual(error_counts([],['x','y'])['insertions'],2)
    def test_fixed_vad(self):self.assertEqual(VAD_SETTINGS['threshold'],.5)
    def test_summary(self):
        rows=[{'source':'fixture','kind':'whisper','reference_words':2,'vad_window_count':0,'vad_retained_seconds':0,'audio_seconds':1,'raw':dict(error_counts(['a','b'],['a','b']),segment_count=1,decode_s=.1),'vad':dict(error_counts(['a','b'],[]),segment_count=0,decode_s=.1)}]
        q=summary(rows)['fixture/whisper']
        self.assertEqual(q['raw']['wer'],0);self.assertEqual(q['vad']['wer'],1);self.assertEqual(q['vad_empty_clips'],1)
    def test_checkpoint_schema_rejects_injected_fields_and_bad_counts(self):
        r=json.loads(Path(__file__).with_name('report.json').read_text())['rows'][0]
        validate_row(r)
        for mutate in (lambda x:x.update({'transcript':'unexpected'}),
                       lambda x:x['raw'].update({'word_edits':-1}),
                       lambda x:x['vad'].update({'recognized_words':99999}),
                       lambda x:x.update({'vad_retained_seconds':float('nan')}),
                       lambda x:x['raw']['emitted_segment_scores'][0].update({'extra':'no'})):
            bad=copy.deepcopy(r);mutate(bad)
            with self.assertRaises(ValueError):validate_row(bad)
    def test_report(self):
        p=Path(__file__).with_name('report.json')
        self.assertTrue(p.is_file(), 'actual aggregate required')
        d=json.loads(p.read_text())
        self.assertEqual(len(d['rows']),24);self.assertEqual(d['accepted'],0)
        self.assertEqual(d['summary'],summary(d['rows']))
        self.assertEqual(d['vad_settings'],VAD_SETTINGS)
        self.assertEqual(len({(r['source'],r['ordinal']) for r in d['rows']}),24)
        for r in d['rows']:
            validate_row(r)
            self.assertEqual(set(r),{'source','ordinal','kind','audio_sha256','reference_words','audio_seconds','vad_window_count','vad_retained_seconds','vad_probe_s','raw','vad'})
            self.assertLessEqual(r['vad_retained_seconds'],r['audio_seconds'])
            for mode in ('raw','vad'):
                q=r[mode]
                self.assertEqual(set(q),{'substitutions','deletions','insertions','word_edits','recognized_words','segment_count','emitted_segment_scores','decode_s'})
                self.assertEqual(q['recognized_words'],r['reference_words']-q['deletions']+q['insertions'])
                self.assertEqual(q['word_edits'],q['substitutions']+q['deletions']+q['insertions'])
                self.assertEqual(len(q['emitted_segment_scores']),q['segment_count'])
                for s in q['emitted_segment_scores']:self.assertEqual(set(s),{'avg_logprob','no_speech_prob'})
if __name__=='__main__':unittest.main()
