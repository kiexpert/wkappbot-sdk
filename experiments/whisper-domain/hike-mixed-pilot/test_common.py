import unittest
from common import *
class Test(unittest.TestCase):
 def test_mer(self):self.assertEqual(mer_units('API를 서버에'),['api','를','서','버','에'])
 def test_loan(self):
  self.assertTrue(contains('API를','api'))
  self.assertFalse(contains('metadata','data'))
  self.assertEqual(anchor_score('server','서버',[('서버','server')]),{'n':1,'equiv_recalled':1,'strict_recalled':0})
 def test_dist(self):self.assertEqual(ed(['a','나'],['나']),1)
if __name__=='__main__':unittest.main()
