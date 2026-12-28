import unittest,json
from pathlib import Path
import numpy as np
from evaluate import align, metrics, evaluate_groups, fit
class Test(unittest.TestCase):
    def test_alignment_counts(self):
        y,c=align(['a','b','c','d'],['a','x','c','z','d'])
        self.assertEqual(y.tolist(),[1,0,1,0,1])
        self.assertEqual(c,{'match':3,'sub':1,'del':0,'ins':1})
        y,c=align(['a','b'],['a'])
        self.assertEqual(c['del'],1);self.assertEqual(y.tolist(),[1])
    def test_metrics(self):
        m=metrics([0,1],[0,1]);self.assertEqual(m['brier'],0);self.assertEqual(m['ece10'],0)
        m=metrics([.9,.9],[0,1]);self.assertEqual(m['thresholds']['0.9']['wrong'],1)
    def test_group_holdout(self):
        a=[(.9,.3,1,'normal'),(.8,.2,0,'normal'),(.3,.5,1,'normal')]
        b=[(.9,.3,0,'whisper'),(.7,.3,1,'whisper'),(.1,.1,0,'whisper')]
        out=evaluate_groups({'script1':a,'script2':b})
        self.assertEqual(out['folds'][0]['training_groups'],['script2'])
        self.assertEqual(out['folds'][1]['training_groups'],['script1'])
        self.assertEqual(out['pooled_out_of_group']['raw']['n'],6)
        self.assertGreaterEqual(fit(a)[1],0)
    def test_no_positive_class(self):
        with self.assertRaises(ValueError):fit([(.9,.3,1,'normal')]*3)
    def test_committed_aggregate(self):
        r=json.loads(Path(__file__).with_name('report.json').read_text())
        self.assertEqual(set(r),{'scope','source_revision','reference_repo_revision','source_license','model_revision','model_sha256','reference_sha256','fixture_sha256','engine','ctranslate2','init_s','clips','calibration'})
        self.assertEqual(len(r['clips']),5)
        self.assertEqual(len(r['fixture_sha256']),5)
        for c in r['clips']:
            self.assertEqual(set(c),{'ordinal','group','style','audio_seconds','reference_words','hypothesis_words','excluded_probability_words','decode_s','edit_counts'})
            self.assertEqual(c['hypothesis_words'],c['edit_counts']['match']+c['edit_counts']['sub']+c['edit_counts']['ins'])
        self.assertEqual(sum(c['edit_counts']['del'] for c in r['clips']),2)
        self.assertEqual(sum(c['hypothesis_words'] for c in r['clips']),717)
        folds=r['calibration']['folds'];self.assertEqual(len(folds),2)
        self.assertEqual({f['held_group'] for f in folds},{'technology','nature'})
        for f in folds:
            self.assertNotIn(f['held_group'],f['training_groups'])
            self.assertEqual(f['train_words']+f['test_words'],717)
        pooled=r['calibration']['pooled_out_of_group']
        for method in pooled.values():
            self.assertEqual(method['n'],717);self.assertEqual(method['errors'],40)
            self.assertEqual(sum(b['n'] for b in method['bins']),717)
            self.assertEqual(method['thresholds']['0.9']['wrong'],6)
            for t in method['thresholds'].values():
                self.assertLessEqual(t['wrong'],t['count'])
        self.assertEqual([pooled[k]['thresholds']['0.7']['wrong'] for k in ('raw','logistic','logistic_duration')],[14,15,15])
if __name__=='__main__':unittest.main()
