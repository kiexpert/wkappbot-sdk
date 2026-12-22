import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
import json,unittest
from pathlib import Path
from asr_stream import tokens,chars,ed,prefix,PIN
BASE=Path(__file__).parent
class Test(unittest.TestCase):
 def test_score(self):
  self.assertEqual(tokens('한글 Hello!'),['한','글','hello']);self.assertEqual(ed('abc','axc'),1);self.assertEqual(prefix('abcd','abxx'),2)
 def test_exact_model(self):
  for p in ('asr_results.json','asr_results_rc6.json','asr_timed4_rc6.json'):
   a=json.loads((BASE/p).read_text());self.assertEqual(a['model_pin'],PIN);self.assertEqual(a['model_size'],742090464)
 def test_actual_partials(self):
  for p in ('asr_results.json','asr_results_rc6.json','asr_timed4_rc6.json'):
   for r in json.loads((BASE/p).read_text())['cases']:
    self.assertGreaterEqual(r['final_count'],1)
    self.assertGreaterEqual(r['changed_partials'],r['nonempty_partials'])
    if r['name']=='silence':self.assertEqual(r['nonempty_partials'],0)
    self.assertFalse({'events','final_text','english_ref','english_hyp'}&r.keys())
    self.assertNotIn('reference',r['metadata'])
 def test_same_input_baseline(self):
  n=json.loads((BASE/'asr_results.json').read_text())['cases'];t=json.loads((BASE/'tiny_results.json').read_text())['cases']
  self.assertEqual([v['metadata']['sha256'] for v in n[:4]],[v['metadata']['sha256'] for v in t[:4]])
  self.assertEqual(sum(r['mixed_edit_tokens'] for r in n[:4]),32)
  self.assertEqual(sum(r['mixed_edit_tokens'] for r in t[:4]),43)
 def test_timed_output(self):
  for r in json.loads((BASE/'asr_timed4_rc6.json').read_text())['cases']:
   self.assertGreaterEqual(r['virtual_final_display_s'],r['seconds'])
   if r['first_partial_audio_s'] is not None:self.assertGreaterEqual(r['first_virtual_display_s'],r['first_partial_audio_s'])
   self.assertEqual(r['retracted_chars'],0)
 def test_input_pin_before_decode(self):
  from asr_stream import checked_input,public_metadata
  from unittest.mock import patch
  with patch('asr_stream.digest',return_value='wrong'),patch('asr_stream.subprocess.check_output') as decode:
   with self.assertRaises(ValueError):checked_input('ko81')
   decode.assert_not_called()
  self.assertEqual(set(public_metadata('ko81')),{'dataset','row','sha256'})
  self.assertEqual(public_metadata('ko81')['row'],81)
if __name__=='__main__':unittest.main()
