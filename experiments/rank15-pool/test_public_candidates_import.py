import hashlib
import pathlib
import sqlite3
import tempfile
import unittest

from import_public_candidates import run, hint_class
import pool_ingest as p

class TestImport(unittest.TestCase):
    def test_invalid_inputs_never_create_or_overwrite(self):
        with tempfile.TemporaryDirectory() as d:
            d=pathlib.Path(d)
            base=d/'base.sqlite'
            with sqlite3.connect(base) as c:
                c.executescript(p.SCHEMA_SQL)
                c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
            raw=base.read_bytes()
            sha=hashlib.sha256(raw).hexdigest()
            output=d/'new.sqlite'
            m=d/'manifest.json'
            m.write_text('{}')
            for bsha, paths in [('0'*64,[]),(sha,[(m,'0'*64)])]:
                with self.assertRaises(ValueError):
                    run(base,output,bsha,paths)
                self.assertFalse(output.exists())
                self.assertEqual(raw,base.read_bytes())
            with self.assertRaises(ValueError):
                run(base,base,sha,[])
            output.write_bytes(b'KEEP')
            with self.assertRaises(ValueError):
                run(base,output,sha,[])
            self.assertEqual(output.read_bytes(),b'KEEP')

    def test_no_gold_from_hint(self):
        self.assertEqual(hint_class({'label_hint_cp':None}), 'UNALIGNED')
        self.assertEqual(hint_class({'label_hint_cp':44032,'label_hint_provenance':'caption'}), 'OTHER_UNVERIFIED_HINT')

if __name__=='__main__':
    unittest.main(verbosity=2)
