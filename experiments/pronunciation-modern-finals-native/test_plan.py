import json,subprocess,tempfile,unittest
from pathlib import Path
import plan
class PlanTests(unittest.TestCase):
 def setUp(self):
  self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup);self.repo=Path(self.temp.name);self.git('init','-q');self.git('config','user.name','Test');self.git('config','user.email','test@example.invalid');self.base=self.commit('README.md','initial')
 def git(self,*args):return subprocess.check_output(['git','-C',str(self.repo),*args],text=True).strip()
 def commit(self,name,text):
  p=self.repo/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(text);self.git('add',name);self.git('commit','-qm',text);return self.git('rev-parse','HEAD')
 def choose(self,a,b,expected=None):return plan.select(self.repo,'push','refs/heads/main',a,b,expected or b,'')
 def test_route_only_smoke(self):
  after=self.commit('.github/workflows/scripts/research-selftest-routing.ps1','route');self.assertEqual(self.choose(self.base,after),'smoke');self.assertEqual(len(json.loads(plan.output('smoke')['matrix'])['include']),2)
 def test_actual_generator_and_multi_commit_full(self):
  mid=self.commit(plan.FULL_PATHS[0],'final code');after=self.commit('README.md','docs');self.assertEqual(self.choose(self.base,after),'all');self.assertEqual(self.choose(mid,after),'smoke');self.assertEqual(len(json.loads(plan.output('all')['matrix'])['include']),54)
 def test_basic_or_workflow_full(self):
  for path in plan.FULL_PATHS[1:]:
   before=self.git('rev-parse','HEAD');after=self.commit(path,path);self.assertEqual(self.choose(before,after),'all')
 def test_missing_ambiguous_or_head_mismatch_fails(self):
  after=self.commit('README.md','updated')
  for a,b,e in (('0'*40,after,after),('not_sha',after,after),(after,after,after),(self.base,after,self.base),(self.base,self.base,self.base)):
   with self.assertRaises(ValueError):self.choose(a,b,e)
  with self.assertRaises(subprocess.CalledProcessError):self.choose('1'*40,after)
 def test_pr_smoke_and_manual_explicit(self):
  self.assertEqual(plan.select(self.repo,'pull_request','',None,None,None,'all'),'smoke');self.assertEqual(plan.select(self.repo,'workflow_dispatch','',None,None,None,'10-18'),'10-18');self.assertEqual(plan.select(self.repo,'workflow_dispatch','',None,None,None,'all'),'all');self.assertRaises(ValueError,plan.select,self.repo,'workflow_dispatch','',None,None,None,'unknown')
if __name__=='__main__':unittest.main()
