"""Asset-free report regression; the native host benchmark itself requires pinned assets."""
import hashlib,json,unittest
from pathlib import Path
class Test(unittest.TestCase):
 def test_recorded_native_host(self):
  p=Path(__file__).with_name('metrics.json')
  self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'0db85a0e423d2372f4734b64d09aaa56a298f85fc0cc4981f285b49c2e1a8764')
  data=json.loads(p.read_text());self.assertEqual(data['status'],'complete');rows=data['rows'];self.assertEqual(len(rows),9)
  for rate,ko,english,spans in [(1,5,16,2),(1.5,9,28,2),(2,14,28,1)]:
   group=[r for r in rows if r['rate']==rate];self.assertEqual(len(group),3)
   k=[r for r in group if r['metric']=='CER'];self.assertEqual(len(k),2);self.assertEqual(sum(r['errors'] for r in k),ko);self.assertEqual(sum(r['ref'] for r in k),78)
   self.assertEqual(sum(r['endpoints'] for r in k),2);self.assertEqual(sum(r['spans'] for r in k),2)
   en=next(r for r in group if r['metric']=='caption_word_edit_ratio');self.assertEqual((en['ref'],en['errors'],en['endpoints'],en['spans']),(28,english,spans,spans))
   self.assertGreater(en['rtf'],3.)
   for r in group:
    self.assertEqual(set(r),{'ref','hyp','errors','endpoints','spans','decoded_samples','input_samples','native_ms','max_decode_ms','host_ms','setup_ms','name','rate','metric','input_sha256','rtf'})
    self.assertGreater(r['input_samples'],0);self.assertGreaterEqual(r['host_ms'],r['native_ms'])
    self.assertAlmostEqual(r['rtf'],r['host_ms']/1000/(r['input_samples']/16000))
if __name__=='__main__':unittest.main()
