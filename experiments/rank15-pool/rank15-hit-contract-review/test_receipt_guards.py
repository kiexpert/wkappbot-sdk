"""Extra fixture-only regression for reviewer #1678 issuecomment-8221503783."""
from contextlib import closing
import sqlite3
import tempfile
import unittest
from pathlib import Path
from pair_hit_proposal_test import (
    DDL, PROPOSED_DDL, FIXTURE_VERIFIER_PROOF, fixture_db, fixture_confirm,
    setup_connection, event, pairs,
)

def copy_row(c,kind):
    cols=[r[1] for r in c.execute('pragma table_info(tokens)') if r[1]!='id']
    return dict(zip(cols,c.execute('select '+','.join(cols)+' from tokens where row_kind=?',(kind,)).fetchone()))

def insert(c,row):
    cols=list(row)
    c.execute('insert into tokens('+','.join(cols)+') values('+','.join('?' for _ in cols)+')',tuple(row[k] for k in cols))

def counts(c):
    return dict(c.execute('select row_kind,count(*) from tokens group by row_kind'))

def isolated(ddl=PROPOSED_DDL):
    c=sqlite3.connect(':memory:')
    setup_connection(c)
    c.executescript(DDL+ddl)
    return c

class ReceiptTests(unittest.TestCase):
    def test_direct_sql_without_admission(self):
        with closing(fixture_db()) as c:
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            before=list(c.execute('select * from tokens order by id'))
            evidence=copy_row(c,'confirmed-evidence')
            evidence.update(sha256='f'*64,observation_sha256='e'*64)
            for foreign_keys in ('ON','OFF'):
                c.execute('pragma foreign_keys='+foreign_keys)
                for receipt in (None,'a'*64,evidence['receipt_sha256']):
                    with self.assertRaises(sqlite3.IntegrityError):
                        insert(c,dict(evidence,receipt_sha256=receipt))
                    c.rollback()
                forged=copy_row(c,'confirmed-receipt')
                forged.update(sha256='f'*64,observation_sha256='e'*64)
                with self.assertRaises(sqlite3.IntegrityError):
                    insert(c,forged)
                c.rollback()
            self.assertEqual(list(c.execute('select * from tokens order by id')),before)
            self.assertEqual(pairs(c),[('가',1)])
    def test_receipt_binding_and_atomicity(self):
        with closing(fixture_db()) as c:
            with self.assertRaises(RuntimeError):
                fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF,True)
            self.assertEqual(counts(c),{})
            self.assertEqual(fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF),'INSERT_PAIR')
            self.assertEqual(fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF),'REPLAY')
            self.assertEqual(fixture_confirm(c,event(b'b'),FIXTURE_VERIFIER_PROOF),'INCREMENT_PAIR')
            self.assertEqual(counts(c),{'confirmed-evidence':2,'confirmed-pair':1,'confirmed-receipt':2})
            self.assertEqual(pairs(c),[('가',2)])
            self.assertEqual(c.execute('pragma foreign_key_check').fetchall(),[])
            self.assertTrue(any(r[3]=='receipt_sha256' and r[2]=='tokens' and r[4]=='sha256'
                                for r in c.execute('pragma foreign_key_list(tokens)')))
            for sql in ("delete from tokens where row_kind='confirmed-receipt'",
                        "update tokens set extra='{}' where row_kind='confirmed-receipt'",
                        "update tokens set receipt_sha256=NULL where row_kind='confirmed-evidence'"):
                with self.assertRaises(sqlite3.IntegrityError):c.execute(sql)
                c.rollback()
    def test_connection_with_deny_fixture_capability(self):
        with tempfile.TemporaryDirectory() as t:
            db=Path(t)/'x.sqlite'
            with closing(sqlite3.connect(db)) as c:
                setup_connection(c);c.executescript(DDL+PROPOSED_DDL)
                fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
                row=copy_row(c,'confirmed-receipt')
                row.update(sha256='f'*64,observation_sha256='e'*64)
            with closing(sqlite3.connect(db)) as c:
                # Registered deny callback reaches the guard, rather than failing
                # on missing SQL function resolution. Ordinary legacy writes still work.
                setup_connection(c)
                c.execute("insert into tokens(sha256,lang,label,mode,frames_blob,created_at) values('legacy','ko','가','normal',x'0000','fixture')")
                c.commit()
                with self.assertRaisesRegex(sqlite3.IntegrityError,'^receipt requires trusted fixture admission$'):
                    insert(c,row)
                c.rollback()
                self.assertEqual(counts(c),{'legacy-observation':1,'confirmed-receipt':1,'confirmed-evidence':1,'confirmed-pair':1})
                self.assertEqual(pairs(c),[('가',1)])
    def test_key_constraints_without_replacement_trigger(self):
        # Prove unique indexes themselves, independent of the redundant guard.
        for kind,key in [('confirmed-pair','pair_once'),('confirmed-evidence','confirmed_observation_once')]:
            with self.subTest(key=key),closing(isolated()) as c:
                fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
                c.execute('DROP TRIGGER confirmed_replace_insert_guard')
                row=copy_row(c,kind);row['sha256']='f'*64
                with self.assertRaisesRegex(sqlite3.IntegrityError,'UNIQUE constraint failed'):
                    insert(c,row)
                c.rollback()
                self.assertEqual(pairs(c),[('가',1)])
    def test_mutation_of_each_unique_key_is_detected(self):
        for kind,key in [('confirmed-pair','pair_once'),('confirmed-evidence','confirmed_observation_once')]:
            mutated=PROPOSED_DDL.replace('CREATE UNIQUE INDEX '+key,'CREATE INDEX '+key)
            self.assertNotEqual(mutated,PROPOSED_DDL)
            with self.subTest(key=key),closing(isolated(mutated)) as c:
                fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
                c.execute('DROP TRIGGER confirmed_replace_insert_guard')
                row=copy_row(c,kind);row['sha256']='f'*64
                insert(c,row)
                self.assertEqual(c.execute('select count(*) from tokens where row_kind=?',(kind,)).fetchone(),(2,))
                c.rollback()

if __name__=='__main__':unittest.main(verbosity=2)
