import unittest, json, hashlib
from pathlib import Path
from evaluate import words,align,has_anchor,reference,EXPECTED,MODEL_HASHES,ANCHORS
class Test(unittest.TestCase):
 def test_align(self):
  self.assertEqual(align(['one','two'],['one','three','four'])['matching_reference_words'],1)
  self.assertEqual(align(['a','b'],['a'])['deletions'],1)
 def test_normalization(self):
  self.assertTrue(has_anchor(words('High-performance computing!'),'high performance computing'))
 def test_vtt(self):
  self.assertEqual(reference('WEBVTT\n\n00:17.720 --> 01:01.200\nExample.')[0],['example'])
 def test_recorded_caption_report(self):
  p=Path(__file__).with_name('report.json');self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'49659d28394d0c413f405c645040db023cef56ae842bb11bf9bd68152decb358');r=json.loads(p.read_text());self.assertEqual(r['status'],'complete');self.assertEqual(r['asset_sha256'],EXPECTED);self.assertEqual(r['model_sha256'],MODEL_HASHES);self.assertEqual((r['reference_words'],r['caption_cues'],r['source_range']),(137,10,'bytes 0-4194303/157188312 HTTP206'));self.assertEqual(len(r['rows']),2)
  for row,beam,m,e in zip(r['rows'],(1,5),(129,126),(11,12)):
   self.assertEqual((row['beam'],row['matching_reference_words'],row['edits']),(beam,m,e)); self.assertEqual(row['caption_exact_match_coverage'],m/137);self.assertEqual(row['caption_edit_ratio'],e/137);self.assertEqual(row['technical_anchor_presence'],dict.fromkeys(ANCHORS,True))
   self.assertEqual(set(row),{'edits','matching_reference_words','substitutions','deletions','insertions','beam','hypothesis_words','caption_edit_ratio','caption_exact_match_coverage','technical_anchor_presence','decode_s','decode_rtf','segments','mean_word_probability','speech_source'})
if __name__=='__main__':unittest.main()
