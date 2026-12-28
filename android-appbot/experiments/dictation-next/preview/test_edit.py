import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python test_edit.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
import unittest
from edit_review import changes,apply
class Test(unittest.TestCase):
    def test_interior(self):
        a='오늘 오후 맑음';b='내일 오후 흐림'
        p=changes(a,b);self.assertEqual(apply(a,p),b);self.assertEqual(len(p),2)
        self.assertLess(sum(q['stop']-q['start'] for q in p),len(a))
    def test_empty(self):
        self.assertEqual(apply('',changes('','새 문장')),'새 문장')
        self.assertEqual(apply('가나',changes('가나','')),'')
    def test_unicode(self):
        a='👩‍👧 한글, a';b='👩‍👦 한글, b'
        self.assertEqual(apply(a,changes(a,b)),b)
    def test_repeated(self):
        a='가 가 가';b='가 가가 가'
        self.assertEqual(apply(a,changes(a,b)),b)
if __name__=='__main__':unittest.main(argv=[__file__])
