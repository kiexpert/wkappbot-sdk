import base64,hashlib,json,pathlib,random,subprocess,sys,tempfile,unittest
try:
    import numpy as np
    from representative_optimizer import load_core,load_rows,cohort,optimize_group,full_group,exact_greedy_cached
    from threshold_selection import exact_reference,exact_incremental
    from benchmark import get_partition
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
from source_map import resolve_source,peak_rss_kib
from unittest.mock import patch
CORE=pathlib.Path(sys.argv[1] if len(sys.argv)>1 else pathlib.Path(__file__).resolve().parent.parent/'rank15-expansion'/'rank15_core.py').resolve()
sys.argv=sys.argv[:1]
CORE_OBJ=load_core(CORE)
HERE=pathlib.Path(__file__).resolve().parent
def source(i,verified=False):
 rng=random.Random(i)
 codes=[sum(b<<(12-j*3) for j,b in enumerate(rng.sample(range(8),5))) for _ in range(5+i%10)]
 blob=CORE_OBJ.pack_codes(codes)
 return {'candidate_sha256':f'fixture{i:04d}','source_pcm_wav_sha256':'src'+str(i%2),'source_url':'fixture','lang_hint':'en-us','mode_hint':'normal','rate_schedule':1,'noise_augmentation':'none','label':'test-answer','label_verified':verified,'frames_base64':base64.b64encode(blob).decode(),'frames_sha256':hashlib.sha256(blob).hexdigest()}
def put(p,rs):p.write_text(''.join(json.dumps(r)+'\n' for r in rs))
class TestOptimizer(unittest.TestCase):
 def test_threshold_incremental_exact(self):
  rng=np.random.default_rng(71)
  for n in [1,2,9,32,64]:
   for trial in range(5):
    A=rng.integers(0,121,(n,n),dtype=np.int32);D=(A+A.T)//2;np.fill_diagonal(D,0)
    for threshold in [0,32,60,120]:
     for k in set([1,min(8,n),n]):
      a,x=exact_reference(D,k,threshold,121);b,y=exact_incremental(D,k,threshold,121)
      np.testing.assert_array_equal(a,b);np.testing.assert_array_equal(x,y)
 def test_partition_overlap_rejected(self):
  with self.assertRaises(ValueError):get_partition([],{'train':['a'],'dev':['a'],'test':['b']})
 def test_source_map_resolution(self):
  target={'source':'s','domain':'d'}
  with tempfile.TemporaryDirectory() as d:
   p=pathlib.Path(d)/'x.jsonl';a=source(0);a.pop('source_url');a['origin']='fallback-origin';put(p,[a]);rows,_=load_rows([p],CORE_OBJ);r=rows[0]
   self.assertEqual(resolve_source(r,{'src0':target}),target);self.assertEqual(resolve_source(r,{'fallback-origin':target}),target)
   for m in ({'src':target},{'src0':target,'fallback-origin':target},{'src0':{'source':'s'}},{}):
    with self.assertRaises(ValueError):resolve_source(r,m)
   a.pop('source_pcm_wav_sha256');a['source_url']='https://example.invalid/x';put(p,[a]);r=load_rows([p],CORE_OBJ)[0][0]
   self.assertEqual(resolve_source(r,{'example.invalid':target}),target)
   with self.assertRaises(ValueError):resolve_source(r,{'example.invalid':target,'fallback-origin':target})
   a.pop('source_url');put(p,[a]);self.assertEqual(resolve_source(load_rows([p],CORE_OBJ)[0][0],{'fallback-origin':target}),target)
 def test_optional_rss(self):
  import types
  fake=types.SimpleNamespace(RUSAGE_SELF=0,getrusage=lambda _:types.SimpleNamespace(ru_maxrss=4096))
  with patch('sys.platform','win32'):self.assertIsNone(peak_rss_kib())
  with patch('sys.platform','darwin'),patch.dict(sys.modules,{'resource':fake}):self.assertEqual(peak_rss_kib(),4)
  with patch('sys.platform','linux'),patch.dict(sys.modules,{'resource':fake}):self.assertEqual(peak_rss_kib(),4096)
  with patch('sys.platform','linux'),patch.dict(sys.modules,{'resource':None}):self.assertIsNone(peak_rss_kib())
 def test_loader_and_selector(self):
  with tempfile.TemporaryDirectory() as d:
   p=pathlib.Path(d)/'x.jsonl';rs=[source(i) for i in range(40)]+[source(99,True),source(98,True),source(0),{'candidate_sha256':'null','frames_base64':None}]
   put(p,rs);rows,meta=load_rows([p],CORE_OBJ);self.assertEqual(meta['duplicate_id_records'],1);self.assertEqual(meta['null_frame_candidates'],1)
   groups=cohort(rows,32,7);self.assertEqual(len(groups),3);self.assertEqual(sum(1 for g in groups if g[0][0]=='verified-label'),1)
   for key,pairs,_,_ in groups:
    rr=[r for r,w in pairs];w=np.asarray([w for r,w in pairs]);b=min(4,len(rr));reps,m=full_group(rr,w,CORE_OBJ,b)
    self.assertEqual(len(reps),b)
    a=np.stack([r['codes'] for r in rr]);D=np.stack([CORE_OBJ.dtw24_batch(q,a) for q in a])
    nearest=np.full(len(w),np.inf);chosen=[]
    for _ in range(b):
     scores=np.asarray([np.minimum(nearest,row)@w for row in D]);scores[chosen]=np.inf;q=int(np.argmin(scores));chosen.append(q);nearest=np.minimum(nearest,D[q])
    np.testing.assert_array_equal(chosen,exact_greedy_cached(D,w,b)[0])
    r1,s1=optimize_group(rr,w,CORE_OBJ,b,8,2,0);r2,s2=optimize_group(rr,w,CORE_OBJ,b,8,2,0)
    self.assertEqual(r1,r2);self.assertEqual(len(r1),b);self.assertLessEqual(s1['exact_pairs'],s1['full_pairs'])
 def test_cli_and_optimized_validation(self):
  with tempfile.TemporaryDirectory() as d:
   dr=pathlib.Path(d);p=dr/'in.jsonl';o=dr/'out.json';put(p,[source(i,True) for i in range(20)])
   cmd=[sys.executable,'-O',str(HERE/'optimizer_cli.py'),'--core',str(CORE),'--input',str(p),'--output',str(o),'--target-per-label','8']
   r=subprocess.run(cmd,capture_output=True);self.assertEqual(r.returncode,0,r.stderr.decode());j=json.loads(o.read_text());self.assertEqual(len(j['representative_groups']),1);self.assertEqual(len(j['representative_groups'][0]['representatives']),8);self.assertEqual(j['canonical_updates'],0)
   self.assertNotEqual(subprocess.run(cmd,capture_output=True).returncode,0)
   self.assertEqual(subprocess.run(cmd+['--replace-output','--mode','threshold-experiment'],capture_output=True).returncode,0)
   overwrite=cmd.copy();overwrite[overwrite.index('--output')+1]=str(p)
   self.assertNotEqual(subprocess.run(overwrite+['--replace-output'],capture_output=True).returncode,0)
   overwrite[overwrite.index('--output')+1]=str(CORE)
   self.assertNotEqual(subprocess.run(overwrite+['--replace-output'],capture_output=True).returncode,0)
   bad=source(50);bad['frames_sha256']='0'*64;put(p,[bad]);self.assertNotEqual(subprocess.run(cmd+['--replace-output'],capture_output=True).returncode,0)
   wrong=dr/'wrong.py';wrong.write_text('x=1\n')
   cmd2=cmd.copy();cmd2[cmd2.index('--core')+1]=str(wrong);self.assertNotEqual(subprocess.run(cmd2+['--replace-output'],capture_output=True).returncode,0)
if __name__=='__main__':unittest.main(verbosity=2)
