import hashlib,json,unittest
from pathlib import Path
class Test(unittest.TestCase):
    def test_nonoverlap(self):
        p=Path(__file__).with_name('report.json')
        self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'997418bf7da2402817380a575881796d8675f1f58bd56348d2dda451f6220ca3')
        s=json.loads(p.read_text());self.assertEqual(s['status'],'complete')
        rows=s['rows'];self.assertEqual(len(rows),19)
        attempts=[r for r in rows if r['second'] is not None]
        self.assertEqual(len(attempts),4)
        for r in attempts:
            a,b=r['first'],r['second']
            self.assertEqual(a['decision'],'abstain')
            self.assertGreaterEqual(b['first'],a['end'])
            self.assertLessEqual(r['total_compute_ms'],2700)
            if r['final']!='abstain':
                self.assertEqual(a['top'],b['decision'])
                self.assertEqual(r['final'],b['decision'])
        fresh=[r for r in rows if r['split']=='fresh' and r['group'] in ('ko','en')]
        self.assertEqual(len(fresh),4)
        self.assertEqual(sum(r['first']['decision']==r['group'] for r in fresh),3)
        self.assertEqual(sum(r['final']==r['group'] for r in fresh),4)
        self.assertEqual(sum(r['final']!='abstain' and r['final']!=r['group'] for r in fresh),0)
        # High confidence on mixed voices did not prove the existence/identity of a single source.
        overlap=[r for r in rows if r['name']=='synthetic-overlap-ko-en']
        self.assertEqual(len(overlap),1)
        self.assertEqual(overlap[0]['final'],'en')
        self.assertIsNone(overlap[0]['second'])
if __name__=='__main__':unittest.main()
