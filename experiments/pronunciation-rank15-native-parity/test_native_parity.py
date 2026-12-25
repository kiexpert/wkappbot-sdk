import io,pathlib,tempfile,unittest
from unittest.mock import Mock
import native_parity as n
class ParityContractTest(unittest.TestCase):
    def test_exact_read(self):
        self.assertEqual(n.exact(io.BytesIO(b'abc'),3),b'abc')
        self.assertEqual(n.exact(io.BytesIO(b''),0),b'')
        with self.assertRaises(EOFError):n.exact(io.BytesIO(b'a'),3)
    def test_corrupted_source_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            p=pathlib.Path(d)/'source.kt';p.write_text('not original')
            with self.assertRaises(ValueError):n.verify_source(p)
    def test_no_success_on_mismatch(self):
        mock=Mock();raw=bytes(1024);mock.sketch.return_value=b'\x00\x00'
        with self.assertRaises(ValueError):n.checked(mock,raw,'silent')
        mock.sketch.return_value=b''
        self.assertEqual(n.checked(mock,raw,'silent'),b'')
    def test_fixture_denominator(self):
        self.assertEqual(len(list(n.fixtures())),5)
if __name__=='__main__':unittest.main()
