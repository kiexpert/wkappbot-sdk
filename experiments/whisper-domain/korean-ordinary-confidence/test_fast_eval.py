import unittest, json, hashlib
from pathlib import Path
from fast_eval import aggregate,BASE_HASH
class Test(unittest.TestCase):
 def test_aggregate(self):
  rows=[{'rate':1.5,'ref_chars':4,'greedy':{'errors':1,'empty':False,'latency_s':2,'decode_rtf':0.5,'total_rtf':0.6}},
        {'rate':2.0,'ref_chars':8,'greedy':{'errors':8,'empty':True,'latency_s':2,'decode_rtf':0.5,'total_rtf':0.6}}]
  a=aggregate(rows,1.5,'greedy');self.assertEqual((a['n'],a['cer'],a['empty']),(1,.25,0))
 def test_recorded_report(self):
  parent=Path(__file__).parent; p=parent/'fast-report.json'; self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'1d3f0ef0b1977562067934ad879482629ed087d404ecef54fbb6a16baddf9b8f')
  base=parent/'report.json';self.assertEqual(hashlib.sha256(base.read_bytes()).hexdigest(),BASE_HASH)
  r=json.loads(p.read_text());b=json.loads(base.read_text());self.assertEqual(r['status'],'complete');self.assertEqual(r['baseline_sha256'],BASE_HASH);self.assertEqual(len(r['rows']),16)
  for speed,counts in [(1.5,(81,65)),(2.,(120,107))]:
   rows=[x for x in r['rows'] if x['rate']==speed];self.assertEqual(len(rows),8);self.assertEqual([x['public_clip_id'] for x in rows],[x['public_clip_id'] for x in b['rows']]);self.assertEqual([x['source_wav_sha256'] for x in rows],[x['pcm_sha256'] for x in b['rows']]);self.assertEqual(sum(x['ref_chars'] for x in rows),401)
   for key,count in zip(('greedy','beam5'),counts): self.assertEqual(aggregate(rows,speed,key)['errors'],count); self.assertEqual(aggregate(rows,speed,key)['empty'],0)
   for x in rows:
    self.assertEqual(set(x), {'ordinal','public_clip_id','source_wav_sha256','rate','original_duration_s','fast_duration_s','fast_wav_sha256','transform_s','ref_chars','greedy','beam5','disagreement_edits'}|({'slow_back_beam5','slow_back_duration_s','slow_back_wav_sha256','slow_back_transform_s'} if speed==2. else set()))
    for key in (('greedy','beam5','slow_back_beam5') if speed==2. else ('greedy','beam5')):
     self.assertEqual(set(x[key]),{'latency_s','segments','words','mean_word_probability','mean_segment_avg_logprob','max_segment_no_speech_probability','hyp_chars','errors','empty','decode_rtf','total_rtf'})
  rows=[x for x in r['rows'] if x['rate']==2.];self.assertEqual(aggregate(rows,2.,'slow_back_beam5')['errors'],110);self.assertEqual(aggregate(rows,2.,'slow_back_beam5')['empty'],0)
  self.assertEqual(sum(x['slow_back_beam5']['errors']<x['beam5']['errors'] for x in rows),4);self.assertEqual(sum(x['slow_back_beam5']['errors']>x['beam5']['errors'] for x in rows),4)
if __name__=='__main__':unittest.main()
