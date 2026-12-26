import unittest
from evaluate import *
class Tests(unittest.TestCase):
 def test_specs(self):
  rows=specs();self.assertEqual(len(rows),14);self.assertEqual(len(set(x['reference'] for x in rows)),13)
 def test_wrong_first_is_not_correct_and_trailing_is_incomplete(self):
  e=[dict(audio_s=.2,virtual_emit_s=.3,text='틀린 음성'),dict(audio_s=.5,virtual_emit_s=.6,text='서울'),dict(audio_s=.9,virtual_emit_s=1.0,text='서울 지역')]
  x=summarize('서울 지역 뉴스',e,'서울 지역 뉴스',3,20,3,3.3)
  self.assertEqual(x['first_nonempty']['audio_s'],.2);self.assertEqual(x['first_correct_completed_prefix']['audio_s'],.9);self.assertEqual(x['char_edits'],0)
 def test_silence_partial_even_if_final_blank(self):
  e=[dict(audio_s=.2,virtual_emit_s=.3,text='잡음')]
  self.assertTrue(summarize('',e,'',3,20,3,3.3)['false_silence'])
  self.assertTrue(summarize('',[dict(audio_s=3,virtual_emit_s=3.1,text='잡음')],'',3,20,3,3.3)['false_silence'])
 def test_no_prefix_or_final_only_not_early(self):
  x=summarize('서울 지역',[],'서울 지역',3,30,30,3.1)
  self.assertFalse(x['before_endpoint_correct']);self.assertIsNone(x['first_nonempty'])
 def test_framing_and_wav(self):
  pcm=b'\0'*32000;self.assertEqual(readwav(wavebytes(pcm)),pcm)
  with self.assertRaises(ValueError):readexact(io.BytesIO(b'123'),4)
 def test_summary_counts_decode_failures(self):
  rows=[{**s,**summarize(s['reference'],[],s['reference'],3,30,30,3.1),'pcm_sha256':sha(s['id'].encode())} for s in specs()]
  b=[dict(x) for x in rows];b[0]['decode_failures']=[{'rc':1,'invalid_utf8':False},{'rc':0,'invalid_utf8':True}]
  def arm(name,r):return dict(arm=name,manifest_sha256='a',rows=r,load_ms=1,rss_kib=1)
  z=aggregate(arm('zip',rows),arm('whisper',b))
  self.assertEqual(z['whisper']['normal']['native_error_frames'],1);self.assertEqual(z['whisper']['normal']['invalid_utf8_frames'],1);self.assertEqual(z['whisper']['normal']['utterances_with_decode_failure'],1);self.assertEqual(z['zip']['normal']['native_error_frames'],0)
 def test_manifest_pair_mismatch(self):
  with self.assertRaises(AssertionError):aggregate({'arm':'zip','manifest_sha256':'a'},{'arm':'whisper','manifest_sha256':'b'})
if __name__=='__main__':unittest.main()
