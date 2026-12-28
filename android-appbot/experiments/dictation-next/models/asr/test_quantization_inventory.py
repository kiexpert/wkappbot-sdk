import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
import json, unittest
from pathlib import Path
class Inventory(unittest.TestCase):
    def test_layout_matches_original(self):
        x=json.loads(Path('quantization_inventory.json').read_text())
        b=x['estimated_file_bytes']
        self.assertEqual(b['Q8_observed_layout'],x['source_size'])
        self.assertEqual(sum(x['tensor_counts'].values()),x['total_tensors'])
        self.assertEqual(sum(x['candidate_counts'].values()),x['tensor_counts']['8'])
        self.assertEqual(x['q8_eligible_elements']+x['q8_fallback_elements'],x['elements_by_type']['8'])
        self.assertLess(b['Q4_estimated_layout'],b['Q5_estimated_layout'])
        self.assertLess(b['Q5_estimated_layout'],b['Q8_observed_layout'])
        self.assertIn('does not emit a model',x['note'])
if __name__=='__main__': unittest.main()
