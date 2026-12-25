"""Asset-free hash, provenance and path validation; no audio generation."""
import hashlib
import json
import pathlib
import tempfile
import unittest
from fixture_provenance import read_manifest

def h(data):return hashlib.sha256(data).hexdigest()

class TestFixture(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.root=pathlib.Path(self.temp.name)
        (self.root/'audio').mkdir()
        self.normal=b'approved normal fixture bytes, not audio'
        self.fast=b'approved fast fixture bytes, not audio'
        self.cp=44032
        self.hashes={self.cp:(h(self.normal),h(self.fast))}
        self.row={'cp':self.cp,'text':chr(self.cp),'mode':'fast1.5_pitch_preserved',
                  'provenance':'SYNTHETIC_ONLY','wav':f'audio/{self.cp}.wav',
                  'wav_sha256':h(self.fast),'parent_wav_sha256':h(self.normal),'tempo':1.5}
        self.wav=self.root/self.row['wav']
        self.wav.write_bytes(self.fast)
        self.manifest=self.root/'fast.jsonl'
    def tearDown(self):self.temp.cleanup()
    def write(self,*rows):
        data=''.join(json.dumps(r)+'\n' for r in rows).encode()
        self.manifest.write_bytes(data)
        return h(data)
    def read(self,kind='fast',pin=None):
        return read_manifest(self.root,'fast.jsonl',self.hashes,kind=kind,manifest_hash=pin)
    def test_valid(self):
        self.write(self.row);self.assertEqual(list(self.read()),[self.cp])
    def test_parent_and_mode(self):
        for row in (dict(self.row,parent_wav_sha256='0'*64),dict(self.row,mode='normal'),dict(self.row,tempo=2.)):
            self.write(row)
            with self.assertRaises(ValueError):self.read()
    def test_forged_content(self):
        self.wav.write_bytes(b'not approved')
        self.write(dict(self.row,wav_sha256=h(b'not approved')))
        with self.assertRaises(ValueError):self.read()
    def test_duplicate_missing(self):
        for rows in ((self.row,self.row),()):
            self.write(*rows)
            with self.assertRaises(ValueError):self.read()
    def test_path_escape(self):
        for path in ('../other.wav','/tmp/other.wav','audio/../other.wav'):
            self.write(dict(self.row,wav=path))
            with self.assertRaises(ValueError):self.read()
    def test_symlink(self):
        target=self.root/'different.wav';target.write_bytes(self.fast)
        self.wav.unlink();self.wav.symlink_to(target)
        self.write(self.row)
        with self.assertRaises(ValueError):self.read()
    def test_whisper_manifest_pin(self):
        row=dict(self.row,mode='whisper',synthetic=True,evidence_kind='SYNTHETIC_WHISPER_VARIANT')
        pin=self.write(row)
        self.assertEqual(list(self.read('whisper',pin)),[self.cp])
        self.write(dict(row,synthetic=False))
        with self.assertRaises(ValueError):self.read('whisper',pin)

if __name__=='__main__':unittest.main()
