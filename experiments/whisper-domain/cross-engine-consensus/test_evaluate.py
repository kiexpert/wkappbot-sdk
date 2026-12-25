import json,unittest
from pathlib import Path
from evaluate import features,priority,summarize,validate,sha,BASE_SHA,VOSK_REPORT_SHA
class Tests(unittest.TestCase):
    def test_rule(self):
        self.assertEqual(priority(features([],[])),'UNRESOLVED_NO_TEXT')
        self.assertEqual(priority(features(['a'],[])),'PRIORITY_REVIEW')
        self.assertEqual(priority(features(['a','b','c'],['a','b','c'])),'ROUTINE_REVIEW')
        self.assertEqual(priority(features(['a','b','c'],['x','b','y'])),'PRIORITY_REVIEW')
        self.assertEqual(priority(features(['a']*6,['a']*6)),'PRIORITY_REVIEW')
    def test_metrics(self):
        f=features(['a','b'],['a'])
        self.assertEqual(f['normalized_disagreement'],.5)
        self.assertEqual(f['short_long_ratio'],.5)
        self.assertEqual(f['transcript_edit_distance'],1)
    def test_report(self):
        p=Path(__file__).with_name('report.json')
        self.assertTrue(p.is_file(),'actual report required')
        r=json.loads(p.read_text())
        self.assertEqual(len(r['rows']),24)
        self.assertFalse(r['automatic_acceptance'])
        self.assertEqual(r['summary'],summarize(r['rows']))
        self.assertEqual(r['contract']['base_report_sha256'],BASE_SHA)
        self.assertEqual(r['contract']['vosk_report_sha256'],VOSK_REPORT_SHA)
        self.assertEqual(len({(x['source'],x['ordinal']) for x in r['rows']}),24)
        for row,contract in zip(r['rows'],r['contract']['fixtures']):
            expected=dict(zip(('source','ordinal','kind','audio_sha256','reference_words'),contract))
            validate(row,expected)
            self.assertLessEqual(row['base']['substitutions']+row['base']['deletions'],row['reference_words'])
            self.assertLessEqual(row['vosk']['substitutions']+row['vosk']['deletions'],row['reference_words'])
        from collections import Counter
        self.assertEqual(Counter(x['review_priority'] for x in r['rows']),{'PRIORITY_REVIEW':19,'ROUTINE_REVIEW':4,'UNRESOLVED_NO_TEXT':1})
        self.assertEqual(sum(x['matches_prior_error_counts']['base'] for x in r['rows']),24)
        self.assertEqual(sum(x['matches_prior_error_counts']['vosk'] for x in r['rows']),20)
        self.assertEqual(r['summary']['hey-lemon/nonspeech']['by_review']['PRIORITY_REVIEW']['base']['insertions'],103)
        self.assertEqual(r['summary']['hey-lemon/nonspeech']['by_review']['PRIORITY_REVIEW']['vosk']['insertions'],4)
if __name__=='__main__':unittest.main()
