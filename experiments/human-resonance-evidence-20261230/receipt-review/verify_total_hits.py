#!/usr/bin/env python3
"""Synthetic in-memory receipt union model; not production DB or authentication."""
import hashlib
import json
import struct
import unicodedata
import unittest

def H(b):
    return hashlib.sha256(b).hexdigest()

def J(a):
    return json.dumps(a, ensure_ascii=False, separators=(',', ':')).encode()

def pair(raw, lang, mode, answer):
    if not 0<len(raw)<=256 or len(raw)%2:raise ValueError("invalid length")
    code=[v&32767 for (v,) in struct.iter_unpack('<H',raw)]
    if not all(len({(v>>s)&7 for s in range(0,13,3)})==5 for v in code):
        raise ValueError("invalid rank15")
    if lang not in ('ko','en-us') or mode not in ('normal','whisper'):
        raise ValueError("invalid lang/mode")
    norm=unicodedata.normalize('NFC',answer)
    if not norm.strip():raise ValueError("empty answer")
    b=struct.pack('<'+'H'*len(code),*code)
    return H(J(['rank15-v1',H(b),lang,mode,norm])),b

def union(official,local):
    """Receipt ID must already be authenticated in shared source/span namespace.
    Each map contains pair identity and exact canonical bytes; no claim made for old rows."""
    merged=dict(official)
    for receipt,data in local.items():
        if receipt in merged and merged[receipt]!=data:
            raise ValueError("same receipt conflicting pair: review")
        merged[receipt]=data
    keys=set(official.values())|set(local.values())
    return {k:(sum(v==k for v in official.values()),sum(v==k for v in local.values()),
               sum(v==k for v in merged.values())) for k in keys}

class Fixture(unittest.TestCase):
    def setUp(self):
        self.raw=struct.pack('<HH',787,1889)
        self.a=pair(self.raw,'ko','normal','가')
        self.b=pair(self.raw,'ko','normal','나')
    def test_mask_before_hash(self):
        marked=struct.pack('<HH',787|32768,1889)
        self.assertNotEqual(H(self.raw),H(marked))
        self.assertEqual(self.a,pair(marked,'ko','normal','가'))
    def test_identity(self):
        self.assertNotEqual(self.a,self.b)
        self.assertNotEqual(self.a,pair(self.raw,'ko','whisper','가'))
        self.assertNotEqual(self.a,pair(self.raw,'en-us','normal','가'))
    def test_disjoint_sum(self):
        self.assertEqual(union({'r1':self.a},{'r2':self.a})[self.a],(1,1,2))
    def test_replay_union(self):
        self.assertEqual(union({'r1':self.a},{'r1':self.a})[self.a],(1,1,1))
    def test_conflicting_receipt(self):
        with self.assertRaises(ValueError):union({'r1':self.a},{'r1':self.b})
    def test_competing_answers(self):
        result=union({'r1':self.a},{'r2':self.b})
        self.assertEqual(len(result),2)
        self.assertEqual(result[self.a],(1,0,1))
        self.assertEqual(result[self.b],(0,1,1))
    def test_accuracy_first(self):
        candidates=[(.2,100,'a'),(.1,1,'b'),(.1,0,'c'),(.1,2,'d')]
        self.assertEqual([x[2] for x in sorted(candidates,key=lambda c:(c[0],-c[1],c[2]))],
                         ['d','b','c','a'])

if __name__=='__main__':
    unittest.main()
