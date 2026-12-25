import unittest
from metrics import *
class Test(unittest.TestCase):
 def test_alignment(self):self.assertEqual(align(['one','two'],['one','three'])['matching_reference_words'],1)
 def test_cue(self):self.assertEqual(reference('WEBVTT\n\n00:30.000 --> 00:34.000\nRust.',30,34),(['rust'],1))
 def test_term(self):self.assertTrue(has_anchor(words('Event-driven architecture'),'event driven architecture'))
if __name__=='__main__':unittest.main()
