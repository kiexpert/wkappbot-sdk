import json
from pathlib import Path
import unittest
import evaluate
class TestNewsRead(unittest.TestCase):
    def test_norm_and_edits(self):
        self.assertEqual('가나다123',evaluate.norm('가 나 다, 123!'))
        self.assertEqual(1,evaluate.edits('가나다','가라다'))
        self.assertEqual(2,evaluate.edits('가나다','나'))
        self.assertEqual(3,evaluate.edits('가나다',''))
    def test_archived_aggregate_consistency(self):
        p=json.loads(Path(__file__).with_name('report.json').read_text())
        self.assertEqual(evaluate.DATA_SHA,p['dataset_sha256'])
        self.assertEqual(evaluate.MODEL_SHA,p['model_sha256'])
        self.assertEqual(0,p['selection_summary']['prior_row_overlap'])
        self.assertEqual(241,p['selection_summary']['unique_excluded_rows'])
        self.assertEqual(8,p['selection_summary']['selected_corpus_groups'])
        rows=p['rows'];self.assertEqual(8,len(rows))
        self.assertEqual(274,sum(r['reference_chars'] for r in rows))
        for rate,beam,expected in [('1.0','1',36),('1.0','5',31),('1.5','1',58),('1.5','5',54)]:
            a=p['aggregate'][rate][beam]
            self.assertEqual(expected,sum(r['conditions'][rate][beam]['errors'] for r in rows))
            self.assertEqual(expected,a['errors']);self.assertAlmostEqual(expected/274,a['cer'])
            self.assertEqual(0,a['empty'])
        for row in rows:
            self.assertEqual({'ordinal','reference_chars','conditions'},set(row))
            self.assertLess(row['conditions']['1.5']['samples'],row['conditions']['1.0']['samples'])
            for cond in row['conditions'].values():
                self.assertEqual({'samples','duration_s','1','5'},set(cond))
                for b in ('1','5'):
                    self.assertEqual({'errors','hyp_chars','empty','decode_s','mean_word_score'},set(cond[b]))
    def test_pins(self):
        self.assertEqual(64,len(evaluate.DATA_SHA));self.assertEqual(4,len(evaluate.MODEL_SHA))
        self.assertEqual(8,evaluate.N)
if __name__=='__main__':unittest.main()
