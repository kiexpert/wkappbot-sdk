import json
from pathlib import Path
import unittest
import evaluate
class TestKitchen(unittest.TestCase):
    def test_cer(self):
        self.assertEqual('가나3',evaluate.norm('가 나, 3'))
        self.assertEqual(1,evaluate.edits('가나','가다'))
    def test_snr_and_length(self):
        import numpy as np
        t=np.arange(4000)/16000
        speech=np.sin(440*2*np.pi*t).astype('float32')
        noise=np.cos(1024*2*np.pi*t).astype('float32')
        for snr in (10,0):
            z,n,p,s=evaluate.mix(speech,noise,noise[:1000],snr)
            self.assertEqual(len(z),len(speech));self.assertAlmostEqual(s,snr,places=6)
            y=evaluate.wiener(z,p);self.assertEqual(len(y),len(z));self.assertTrue(np.isfinite(y).all())
    def test_actual_report_counts_and_safe_schema(self):
        r=json.loads(Path(__file__).with_name('report.json').read_text())
        self.assertEqual(evaluate.MODEL_SHA,r['model_sha256'])
        self.assertEqual(evaluate.NOISE_SHA,r['noise_source_sha256'])
        self.assertEqual(0,r['prior_sentence_id_overlap'])
        self.assertEqual(4,len(r['rows']))
        self.assertEqual(132,sum(x['reference_chars'] for x in r['rows']))
        self.assertEqual(evaluate.aggregate(r['rows']),r['aggregate'])
        expected={'clean':10,'digital_quiet':11,'10/raw':19,'10/wiener':22,'0/raw':48,'0/wiener':54,
                  '10/absent_raw':124,'10/absent_wiener':303,'0/absent_raw':281,'0/absent_wiener':408}
        for k,v in expected.items():
            self.assertEqual(v,r['aggregate'][k]['char_edits'])
            if 'absent' in k:
                self.assertIsNone(r['aggregate'][k]['cer'])
                self.assertEqual(v,r['aggregate'][k]['hyp_chars'])
        for row in r['rows']:
            self.assertEqual({'ordinal','duration_s','reference_chars','conditions'},set(row))
            for k in ('10','0'):
                c=row['conditions'][k];self.assertAlmostEqual(float(k),c['actual_snr_db'],places=5)
                self.assertEqual({'actual_snr_db','raw','wiener','absent_raw','absent_wiener'},set(c))
                for key in ('raw','wiener','absent_raw','absent_wiener'):
                    self.assertEqual({'ref_chars','char_edits','hyp_chars','empty','filter_s','decode_s','total_s'},set(c[key]))
    def test_zero_profile_neutral(self):
        import numpy as np
        data=np.random.default_rng(17).normal(0,.1,1753).astype('float32')
        got=evaluate.wiener(data,np.zeros(2000,dtype='float32'))
        self.assertTrue(np.allclose(got,data,atol=1e-6))
if __name__=='__main__':unittest.main()
