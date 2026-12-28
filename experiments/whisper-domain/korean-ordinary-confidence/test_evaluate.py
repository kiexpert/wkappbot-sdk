import unittest, json, hashlib
from pathlib import Path
from evaluate import norm,ed,choose,DATA_REV,ARCHIVE_HASH,EXPECTED_MODEL
class Test(unittest.TestCase):
 def test_norm_and_distance(self):
  self.assertEqual(norm('  안녕, A! １'),'안녕a１')
  self.assertEqual(ed('가나다','가다'),1)
 def test_selection(self):
  rows=[[str(i//2),str(i)+'.wav'] for i in range(40)]
  self.assertEqual(choose(rows),choose(list(reversed(rows))))
  self.assertEqual(len({r[0] for r in choose(rows)}),8)
 def test_recorded_report_contract(self):
  p=Path(__file__).with_name('report.json')
  self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29')
  r=json.loads(p.read_text());rows=r['rows'];self.assertEqual((r['dataset_revision'],r['dataset_audio_archive_sha256'],r['model_sha256']),(DATA_REV,ARCHIVE_HASH,EXPECTED_MODEL))
  self.assertEqual(r['status'],'complete');self.assertEqual(len(rows),8)
  self.assertEqual(len({x['public_clip_id'] for x in rows}),8);self.assertEqual(len({x['public_sentence_id'] for x in rows}),8)
  self.assertEqual((sum(x['ref_chars'] for x in rows),sum(x['greedy']['errors'] for x in rows),sum(x['beam5']['errors'] for x in rows)),(401,53,50))
  for x in rows:
   self.assertEqual(set(x),{'ordinal','public_clip_id','public_sentence_id','pcm_sha256','duration_s','ref_chars','greedy','beam5','disagreement_edits','disagreement_denom','route'})
   for k in ('greedy','beam5'):
    self.assertEqual(set(x[k]),{'latency_s','segments','words','mean_word_probability','mean_segment_avg_logprob','max_segment_no_speech_probability','hyp_chars','errors'})
   g=x['greedy'];b=x['beam5'];expected='review' if not g['hyp_chars'] or not b['hyp_chars'] or x['disagreement_edits']/x['disagreement_denom']>.1 or g['mean_word_probability'] is None or g['mean_word_probability']<.6 else 'routine_candidate'
   self.assertEqual(x['route'],expected)
  routine=[x for x in rows if x['route']=='routine_candidate'];self.assertEqual((len(routine),sum(x['ref_chars'] for x in routine),sum(x['greedy']['errors'] for x in routine),sum(x['beam5']['errors'] for x in routine)),(6,318,40,41))
if __name__=='__main__':unittest.main()
