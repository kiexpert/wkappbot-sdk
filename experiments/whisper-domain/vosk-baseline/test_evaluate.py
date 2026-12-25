import json,unittest
from pathlib import Path
from evaluate import summarize,valid,sha,BASE_SHA,MODEL_SHA
class Tests(unittest.TestCase):
    def row(self):
        base={'substitutions':1,'deletions':0,'insertions':0,'word_edits':1,'recognized_words':2,'decode_s':.5}
        return {'source':'fixture','ordinal':1,'kind':'whisper','audio_sha256':'fixture','reference_words':2,'audio_seconds':1.,'base_raw':base,'vosk':dict(base,final_segments=1)}
    def test_summary(self):
        r=self.row();s=summarize([r])['fixture/whisper']
        self.assertEqual(s['vosk_to_base_word_error_ratio'],1.0);self.assertEqual(s['vosk']['wer'],.5)
        r['kind']='nonspeech';r['reference_words']=0
        self.assertIsNone(summarize([r])['fixture/nonspeech']['vosk_to_base_word_error_ratio'])
    def test_validation(self):
        r=self.row();valid(r,{k:v for k,v in r.items() if k!='vosk'})
        r['vosk']['word_edits']=3
        with self.assertRaises(ValueError):valid(r,{})
        r=self.row();r['vosk']['text']='not allowed'
        with self.assertRaises(ValueError):valid(r,{})
    def test_report(self):
        here=Path(__file__).resolve().parent
        self.assertTrue((here/'report.json').is_file(),'actual report required')
        r=json.loads((here/'report.json').read_text());b=json.loads((here.parent/'vad-review/report.json').read_text())
        self.assertEqual(sha(here.parent/'vad-review/report.json'),BASE_SHA)
        self.assertEqual(r['contract']['base_report_sha256'],BASE_SHA);self.assertEqual(r['contract']['archive_sha256'],MODEL_SHA)
        self.assertEqual(len(r['rows']),24);self.assertFalse(r['automatic_acceptance'])
        self.assertEqual(r['summary'],summarize(r['rows']))
        self.assertEqual(len({(x['source'],x['ordinal']) for x in r['rows']}),24)
        for x,y in zip(r['rows'],b['rows']):
            expected={k:y[k] for k in ('source','ordinal','kind','audio_sha256','reference_words','audio_seconds')}
            expected['base_raw']={k:y['raw'][k] for k in ('substitutions','deletions','insertions','word_edits','recognized_words','decode_s')}
            valid(x,expected)
            for k in ("base_raw","vosk"):
                self.assertLessEqual(x[k]["substitutions"]+x[k]["deletions"],x["reference_words"])
        s=r["summary"]
        self.assertEqual(s["hey-lemon/whisper"]["vosk"]["word_edits"],608)
        self.assertEqual(s["hey-lemon/nonspeech"]["vosk"]["word_edits"],4)
        self.assertEqual(s["daniel/whisper"]["vosk"]["word_edits"],86)
        self.assertEqual(s["hey-lemon/nonspeech"]["vosk_to_base_word_error_ratio"],None)
if __name__=='__main__':unittest.main()
