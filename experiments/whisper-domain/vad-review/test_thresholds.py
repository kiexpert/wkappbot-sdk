"""Asset-free checks for actual threshold sensitivity and decode aggregates."""
import unittest,json,math
from pathlib import Path
from threshold_probe import THRESHOLDS,summarize as retention_summary
from threshold_decode import CANDIDATES,summarize as decode_summary
from evaluate import sha

HERE=Path(__file__).parent
class Tests(unittest.TestCase):
    def setUp(self):
        self.probe=json.loads((HERE/'threshold-report.json').read_text())
        self.decode=json.loads((HERE/'threshold-decode-report.json').read_text())
        self.base=json.loads((HERE/'report.json').read_text())
    def test_pins(self):
        self.assertEqual(self.decode['base_report_sha256'],sha(HERE/'report.json'))
        self.assertEqual(self.decode['threshold_report_sha256'],sha(HERE/'threshold-report.json'))
        self.assertEqual(self.probe['thresholds'],list(THRESHOLDS))
        self.assertEqual(self.decode['candidate_thresholds'],list(CANDIDATES))
        for r in (self.probe,self.decode):self.assertFalse(r['automatic_gate'])
    def test_actual_row_inventory_and_source(self):
        self.assertEqual(len(self.probe['rows']),24);self.assertEqual(len(self.decode['rows']),24)
        self.assertEqual(len({(r['source'],r['ordinal']) for r in self.base['rows']}),24)
        for b,p,d in zip(self.base['rows'],self.probe['rows'],self.decode['rows']):
            for k in ('source','ordinal','kind','audio_sha256'):self.assertEqual(b[k],p[k]);self.assertEqual(b[k],d[k])
            self.assertEqual(b['reference_words'],d['reference_words'])
            self.assertEqual(set(p),{'source','ordinal','kind','audio_sha256','samples','thresholds'})
            self.assertEqual(set(d),{'source','ordinal','kind','audio_sha256','reference_words','conditions'})
            self.assertEqual(set(p['thresholds']),{str(t) for t in THRESHOLDS})
            self.assertEqual(set(d['conditions']),{'raw','stock',*[str(t) for t in CANDIDATES]})
            self.assertAlmostEqual(p['thresholds']['0.5']['kept_samples']/16000,b['vad_retained_seconds'],places=3)
            self.assertEqual(p['thresholds']['0.5']['windows'],b['vad_window_count'])
            for v in p['thresholds'].values():
                self.assertEqual(set(v),{'kept_samples','windows','host_s'})
                self.assertGreaterEqual(v['kept_samples'],0);self.assertLessEqual(v['kept_samples'],p['samples'])
                self.assertTrue(math.isfinite(v['host_s']));self.assertGreaterEqual(v['host_s'],0)
            for key,v in d['conditions'].items():
                counts={'substitutions','deletions','insertions','word_edits','recognized_words'}
                self.assertEqual(set(v),counts if key in ('raw','stock') else counts|{'host_s'})
                self.assertEqual(v['recognized_words'],d['reference_words']-v['deletions']+v['insertions'])
                self.assertEqual(v['word_edits'],v['substitutions']+v['deletions']+v['insertions'])
                if key in ('raw','stock'):
                    prior=b['raw' if key=='raw' else 'vad']
                    self.assertEqual(v,{k:prior[k] for k in counts})
    def test_aggregate_and_tradeoffs(self):
        self.assertEqual(retention_summary(self.probe['rows']),self.probe['summary'])
        self.assertEqual(decode_summary(self.decode['rows']),self.decode['summary'])
        w=self.decode['summary']['hey-lemon/whisper']['conditions']
        n=self.decode['summary']['hey-lemon/nonspeech']['conditions']
        self.assertEqual([w[k]['word_edits'] for k in ('raw','stock','0.05','0.1')],[263,878,571,630])
        self.assertEqual([n[k]['word_edits'] for k in ('raw','stock','0.05','0.1')],[103,1,49,1])
        row=next(r for r in self.decode['rows'] if r['source']=='hey-lemon' and r['ordinal']==15)
        self.assertEqual(row['conditions']['raw']['word_edits'],0)
        self.assertEqual(row['conditions']['0.05']['word_edits'],47)
if __name__=='__main__':unittest.main()
