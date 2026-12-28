import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('-h','--help') else 2)
    del sys.argv[1]
import json,pathlib,unittest,numpy as np
from benchmark import *
class Tests(unittest.TestCase):
 def test_delay_no_wrap(self):
  x=np.arange(6);np.testing.assert_array_equal(delay(x,2),[0,0,0,1,2,3]);np.testing.assert_array_equal(delay(x,-2),[2,3,4,5,0,0]);np.testing.assert_array_equal(delay(x,0),x)
 def test_scoring(self):
  self.assertEqual(metrics('한글 API test','한글 api TEST!'),dict(cer_errors=0,cer_ref=9,mer_errors=0,mer_ref=4))
 def test_repeat_music(self):
  x=music(192000);z=np.array([x,.85*x]);y,d=periodic_residual(z);self.assertTrue(d['accepted']);self.assertEqual(d['period'],19200);self.assertAlmostEqual(rms(y[0])/rms(x),.1,places=2)
 def test_zero_guard_no_phantom_direction(self):
  x=np.zeros((2,32000));y,d=periodic_residual(x);self.assertFalse(d['accepted']);np.testing.assert_array_equal(x,y);peak,_=blind_lags(x);self.assertEqual(peak,[]);self.assertEqual(separate(x,peak).shape,(0,32000));self.assertEqual(assignment([],np.zeros((2,32000)))[0],{})
 def test_actual_clean_and_nonmusic_mix_abstain(self):
  meta=json.loads((ROOT/'meta.json').read_text());sources={}
  for m in meta:
   p=ROOT/f"{m['row']}.f32";self.assertEqual(sha(p),m['pcm_sha256']);sources[m['row']]=np.fromfile(p,dtype='<f4')
  for spec in CASE_SPEC.values():
   _,s,_,refs,_=build(spec,sources);y,d=periodic_residual(s);self.assertFalse(d['accepted']);np.testing.assert_array_equal(y,s)
   for q,lag in zip(refs,spec['lag']):
    z=np.array([q,delay(q,lag)]);y,d=periodic_residual(z);self.assertFalse(d['accepted']);np.testing.assert_array_equal(y,z)
 def test_reference_assignment_not_inference(self):
  rng=np.random.default_rng(10);a,b=rng.normal(size=(2,8000));mapping,_=assignment([b,a],[a,b]);self.assertEqual(mapping,{0:1,1:0});mapping,_=assignment([a],[a,b]);self.assertEqual(mapping,{0:0})
 def test_result_missing_is_deletion_not_fabricated(self):
  r=json.loads(pathlib.Path('results.json').read_text());assert r['model_sha256']==MODEL_SHA
  for c in r['cases']:
   for e in c['rows']:
    if e['assigned_blind_lag'] is None:
     self.assertEqual(e['blind']['mer_errors'],e['blind']['mer_ref']);self.assertIsNone(e['si_sdr']['blind']);self.assertEqual(e['activity']['blind']['f1'],0.)
  h=json.loads(pathlib.Path('heldout_results.json').read_text());self.assertEqual(sorted(h['blind_lags']),[-3,5]);self.assertEqual(h['period']['period'],21600)
if __name__=='__main__':unittest.main()
