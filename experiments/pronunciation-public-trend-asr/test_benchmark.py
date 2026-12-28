import tempfile,unittest
from pathlib import Path
import benchmark as b
import numpy as np
class PublicFixtureProof(unittest.TestCase):
 def test_word_list(self):
  labels=b.public_labels();self.assertEqual(len(labels),16);self.assertEqual(len({i for i,*_ in labels}),16);self.assertEqual(len({t for *_,t in labels}),16)
 def test_scoring(self):
  self.assertEqual(b.norm(' GIT-Lab! '),'git lab');self.assertEqual(b.ed('abc','ac'),1);self.assertEqual(b.ed([],['a','b']),2)
  r={'text':'서버','mode':'normal','rate':'1','language':'ko'};x=b.summary([(r,'',0),(r,'서버',0)])['all'];self.assertEqual((x['n'],x['abstain'],x['exact'],x['CER']), (2,1,1,.5))
 def test_retrieval_uses_native_dtw_and_cityblock(self):
  # Exercise the actual ranking and summary path with both modes, all 16 ids,
  # and all three rate variants. Synthetic numeric features, not human audio.
  features=[]
  for i,(language,text) in enumerate((l,t) for l,terms in b.LABELS.items() for t in terms):
   for mode in b.MODES:
    for rate in b.RATES:
     r={'id':i,'text':text,'language':language,'mode':mode,'rate':rate}
     rank=np.full(24,i,dtype='u2');rise=np.full(192,i,dtype='u1')
     features.append((r,rank,rise))
  with tempfile.TemporaryDirectory() as d:
   lib=Path(d)/'dtw.so'
   b.run(['g++','-std=c++17','-O3','-Wall','-Wextra','-Werror','-shared','-fPIC',str(Path(__file__).with_name('dtw.cpp')),'-o',str(lib)])
   scores=b.retrieval_metrics(features,lib)
   self.assertEqual(set(scores),{'old_rank_dtw','rise','hybrid'})
   for metric in scores.values():
    row=metric['all'];self.assertEqual((row['n'],row['exact'],row['abstain'],row['CER'],row['WER']),(96,96,0,0,0))
if __name__=='__main__':unittest.main()
