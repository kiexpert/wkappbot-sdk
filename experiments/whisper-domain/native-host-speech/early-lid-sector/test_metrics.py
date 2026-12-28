import hashlib,json,subprocess,sys,unittest
from pathlib import Path
class Test(unittest.TestCase):
    def test_recorded_bounded_lid(self):
        root=Path(__file__).parent
        self.assertEqual(hashlib.sha256((root/'report.json').read_bytes()).hexdigest(),'9201d57962ca56aa9d66726a7162960053698780ee71eb5cc303ce4e09822431')
        report=json.loads((root/'report.json').read_text())
        self.assertEqual(report['status'],'complete')
        rows=report['rows']
        self.assertEqual(len(rows),17)
        self.assertEqual(sum('lid_ms' in x['lid']['192'] for x in rows),13)
        for row in rows:
            for context in ('192','1500'):
                lid=row['lid'][context]
                if 'lid_ms' in lid:
                    self.assertGreater(lid['lid_ms'],0)
                    expected=lid['top_language'] if lid['top_language'] in ('ko','en') and lid['probability']>=.8 and lid['probability']-lid['runnerup_probability']>=.4 else 'abstain'
                    self.assertEqual(lid['decision'],expected)
                else:
                    self.assertEqual(lid['decision'],'abstain')
            if row.get('decode'):
                d=row['decode']
                self.assertEqual(set(d),{'ko','en','auto'})
                self.assertEqual(len({(v['input_samples'],v['endpoints'],v['decoded_samples']) for v in d.values()}),1)
                self.assertTrue(all(v['empty_spans']==0 for v in d.values()))
        output=subprocess.check_output([sys.executable,str(root/'summarize.py')])
        self.assertEqual(output,(root/'summary.json').read_bytes())
        s=json.loads(output)
        self.assertEqual(s['decode_completed'],18)
        self.assertEqual(s['decode_endpoints'],18)
        self.assertEqual(s['decode']['en']['modeled_policy']['errors'],33)
        self.assertEqual(s['decode']['ko']['modeled_policy']['errors'],0)
if __name__=='__main__':unittest.main()
