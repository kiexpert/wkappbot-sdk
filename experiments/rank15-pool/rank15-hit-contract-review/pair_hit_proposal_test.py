"""Test-only proposed same-table confirmed-pair semantics; no actual DB entrypoint."""
from contextlib import closing
import hashlib,json,math,pathlib,re,sqlite3,struct,tempfile,unittest,unicodedata
from concurrent.futures import ThreadPoolExecutor

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
# This sentinel exists ONLY in the test model, not a production confirmation mechanism.
FIXTURE_VERIFIER_PROOF=object()
DDL=pathlib.Path(__file__).with_name('v1_tokens.sql').read_text()
PROPOSED_DDL="""
ALTER TABLE tokens ADD COLUMN row_kind TEXT NOT NULL DEFAULT 'legacy-observation'
  CHECK(row_kind IN ('legacy-observation','confirmed-pair','confirmed-receipt','confirmed-evidence'));
ALTER TABLE tokens ADD COLUMN pair_sha256 TEXT;
ALTER TABLE tokens ADD COLUMN observation_sha256 TEXT;
ALTER TABLE tokens ADD COLUMN verified_hits INTEGER NOT NULL DEFAULT 0 CHECK(
  typeof(verified_hits)='integer' AND
  ((row_kind='legacy-observation' AND pair_sha256 IS NULL AND observation_sha256 IS NULL AND verified_hits=0)
   OR (row_kind='confirmed-pair' AND pair_sha256 IS NOT NULL AND length(pair_sha256)=64
       AND pair_sha256 NOT GLOB '*[^0-9a-f]*' AND observation_sha256 IS NULL AND verified_hits>0)
   OR (row_kind IN ('confirmed-receipt','confirmed-evidence') AND pair_sha256 IS NOT NULL AND length(pair_sha256)=64
       AND pair_sha256 NOT GLOB '*[^0-9a-f]*' AND observation_sha256 IS NOT NULL
       AND length(observation_sha256)=64 AND observation_sha256 NOT GLOB '*[^0-9a-f]*'
       AND verified_hits=0)));
ALTER TABLE tokens ADD COLUMN receipt_sha256 TEXT REFERENCES tokens(sha256)
 CHECK((row_kind='confirmed-evidence' AND receipt_sha256 IS NOT NULL AND length(receipt_sha256)=64
        AND receipt_sha256 NOT GLOB '*[^0-9a-f]*') OR
       (row_kind!='confirmed-evidence' AND receipt_sha256 IS NULL));
CREATE UNIQUE INDEX pair_once ON tokens(pair_sha256) WHERE row_kind='confirmed-pair';
CREATE UNIQUE INDEX confirmed_observation_once ON tokens(observation_sha256)
  WHERE row_kind='confirmed-evidence';
CREATE INDEX evidence_by_pair ON tokens(pair_sha256) WHERE row_kind='confirmed-evidence';
CREATE INDEX confirmed_exact_search ON tokens(lang,mode,frames_sha256,verified_hits DESC,pair_sha256)
  WHERE row_kind='confirmed-pair';
CREATE TRIGGER pair_insert_count BEFORE INSERT ON tokens
WHEN NEW.row_kind='confirmed-pair' AND NEW.verified_hits !=
  (SELECT count(*) FROM tokens WHERE row_kind='confirmed-evidence' AND pair_sha256=NEW.pair_sha256)
BEGIN SELECT RAISE(ABORT,'pair count must match evidence'); END;
CREATE TRIGGER confirmed_update_guard BEFORE UPDATE ON tokens
WHEN OLD.row_kind IN ('confirmed-receipt','confirmed-evidence') OR (OLD.row_kind='legacy-observation' AND NEW.row_kind!='legacy-observation')
 OR (OLD.row_kind='confirmed-pair' AND (
   NEW.id IS NOT OLD.id OR NEW.sha256 IS NOT OLD.sha256 OR NEW.lang IS NOT OLD.lang
   OR NEW.label IS NOT OLD.label OR NEW.codepoint IS NOT OLD.codepoint OR NEW.mode IS NOT OLD.mode
   OR NEW.noise IS NOT OLD.noise OR NEW.speed IS NOT OLD.speed OR NEW.stretch_kind IS NOT OLD.stretch_kind
   OR NEW.source IS NOT OLD.source OR NEW.synth_ver IS NOT OLD.synth_ver OR NEW.round IS NOT OLD.round
   OR NEW.tags IS NOT OLD.tags OR NEW.frames_blob IS NOT OLD.frames_blob OR NEW.created_at IS NOT OLD.created_at
   OR NEW.origin IS NOT OLD.origin OR NEW.origin_row IS NOT OLD.origin_row OR NEW.code_count IS NOT OLD.code_count
   OR NEW.frames_sha256 IS NOT OLD.frames_sha256 OR NEW.pcm_sha256 IS NOT OLD.pcm_sha256 OR NEW.rate_requested IS NOT OLD.rate_requested
   OR NEW.rate_observed IS NOT OLD.rate_observed OR NEW.canonical_id IS NOT OLD.canonical_id OR NEW.extra IS NOT OLD.extra
   OR NEW.row_kind IS NOT OLD.row_kind OR NEW.pair_sha256 IS NOT OLD.pair_sha256 OR NEW.observation_sha256 IS NOT OLD.observation_sha256
   OR NEW.receipt_sha256 IS NOT OLD.receipt_sha256
   OR NEW.verified_hits !=
    (SELECT count(*) FROM tokens WHERE row_kind='confirmed-evidence' AND pair_sha256=OLD.pair_sha256)))
BEGIN SELECT RAISE(ABORT,'confirmed identity immutable; count must match evidence'); END;
CREATE TRIGGER confirmed_replace_insert_guard BEFORE INSERT ON tokens
WHEN EXISTS(SELECT 1 FROM tokens p WHERE
     (p.row_kind!='legacy-observation' OR NEW.row_kind!='legacy-observation')
     AND (p.id=NEW.id OR p.sha256=NEW.sha256
      OR (p.row_kind='confirmed-pair' AND NEW.row_kind='confirmed-pair' AND p.pair_sha256=NEW.pair_sha256)
      OR (p.row_kind='confirmed-evidence' AND NEW.row_kind='confirmed-evidence' AND p.observation_sha256=NEW.observation_sha256)))
BEGIN SELECT RAISE(ABORT,'confirmed replacement forbidden'); END;
CREATE TRIGGER confirmed_replace_update_guard BEFORE UPDATE ON tokens
WHEN EXISTS(SELECT 1 FROM tokens p WHERE p.id!=OLD.id AND
     (p.row_kind!='legacy-observation' OR NEW.row_kind!='legacy-observation')
     AND (p.id=NEW.id OR p.sha256=NEW.sha256
      OR (p.row_kind='confirmed-pair' AND NEW.row_kind='confirmed-pair' AND p.pair_sha256=NEW.pair_sha256)
      OR (p.row_kind='confirmed-evidence' AND NEW.row_kind='confirmed-evidence' AND p.observation_sha256=NEW.observation_sha256)))
BEGIN SELECT RAISE(ABORT,'confirmed replacement forbidden'); END;
CREATE TRIGGER confirmed_delete_guard BEFORE DELETE ON tokens
WHEN OLD.row_kind!='legacy-observation'
BEGIN SELECT RAISE(ABORT,'confirmed receipt or pair immutable'); END;
CREATE TRIGGER verified_receipt_guard BEFORE INSERT ON tokens
WHEN NEW.row_kind='confirmed-receipt' AND fixture_receipt_admitted(
 NEW.sha256,NEW.pair_sha256,NEW.observation_sha256,NEW.lang,NEW.mode,
 NEW.frames_blob,NEW.frames_sha256,NEW.extra) IS NOT 1
BEGIN SELECT RAISE(ABORT,'receipt requires trusted fixture admission'); END;
CREATE TRIGGER evidence_receipt_guard BEFORE INSERT ON tokens
WHEN NEW.row_kind='confirmed-evidence' AND NOT EXISTS(SELECT 1 FROM tokens r
 WHERE r.sha256=NEW.receipt_sha256 AND r.row_kind='confirmed-receipt'
 AND r.pair_sha256=NEW.pair_sha256 AND r.observation_sha256=NEW.observation_sha256
 AND r.lang=NEW.lang AND r.mode=NEW.mode AND r.frames_blob=NEW.frames_blob
 AND r.frames_sha256=NEW.frames_sha256 AND r.extra=NEW.extra)
BEGIN SELECT RAISE(ABORT,'evidence requires matching stored receipt'); END;
CREATE TRIGGER evidence_identity_guard BEFORE INSERT ON tokens
WHEN NEW.row_kind='confirmed-evidence' AND (
   NEW.lang NOT IN ('ko','en-us') OR NEW.mode NOT IN ('normal','whisper') OR NEW.noise!='unknown'
   OR NEW.origin IS NOT 'PROPOSAL_ONLY'
   OR CASE WHEN json_valid(NEW.extra) THEN json_type(NEW.extra,'$.answer') IS NOT 'text'
      OR length(trim(json_extract(NEW.extra,'$.answer')))=0 ELSE 1 END
   OR EXISTS(SELECT 1 FROM tokens p WHERE p.row_kind='confirmed-pair' AND p.pair_sha256=NEW.pair_sha256
    AND (p.lang IS NOT NEW.lang OR p.mode IS NOT NEW.mode OR p.frames_blob IS NOT NEW.frames_blob
      OR p.frames_sha256 IS NOT NEW.frames_sha256
      OR json_extract(p.extra,'$.answer') IS NOT json_extract(NEW.extra,'$.answer'))))
BEGIN SELECT RAISE(ABORT,'evidence identity disagrees with pair'); END;
CREATE TRIGGER evidence_pair_count AFTER INSERT ON tokens
WHEN NEW.row_kind='confirmed-evidence'
BEGIN
 UPDATE tokens SET verified_hits=(SELECT count(*) FROM tokens WHERE row_kind='confirmed-evidence' AND pair_sha256=NEW.pair_sha256)
   WHERE row_kind='confirmed-pair' AND pair_sha256=NEW.pair_sha256;
 INSERT INTO tokens (sha256,lang,label,mode,noise,frames_blob,created_at,origin,frames_sha256,extra,row_kind,pair_sha256,verified_hits)
 SELECT NEW.pair_sha256,NEW.lang,'hit-pair:'||NEW.pair_sha256,NEW.mode,'unknown',NEW.frames_blob,
   'fixture','PROPOSAL_ONLY',NEW.frames_sha256,json_object('answer',json_extract(NEW.extra,'$.answer'),'codec','rank15-v1'),
   'confirmed-pair',NEW.pair_sha256,(SELECT count(*) FROM tokens WHERE row_kind='confirmed-evidence' AND pair_sha256=NEW.pair_sha256)
 WHERE NOT EXISTS(SELECT 1 FROM tokens WHERE row_kind='confirmed-pair' AND pair_sha256=NEW.pair_sha256);
END;
"""


def setup_connection(c):
    # Test-only connection capability, not protection against a privileged DB writer.
    c.create_function('fixture_receipt_admitted',8,lambda *a:0)
    c.execute('pragma foreign_keys=ON')
    c.execute('pragma recursive_triggers=ON')


def fixture_db():
    c=sqlite3.connect(':memory:')
    setup_connection(c)
    c.executescript(DDL+PROPOSED_DDL)
    return c


def fixture_confirm(c, event, proof, fail_after_evidence=False):
    """Model only. Only fixture verifier may submit independently adjudicated evidence.

    A production verifier must authenticate correction, source and span outside this function.
    Replays share the original source digest/span identity; changing source bytes
    yields a different digest here. A production verifier must resolve derivatives
    to their original source/span; conflicts require adjudication, not auto-relabel.
    """
    if proof is not FIXTURE_VERIFIER_PROOF or event.get('role')!='independent-confirmed':
        return 'UNCONFIRMED'
    required=('token','answer','lang','mode','source_bytes','source_sha','start','end','rate','proof_sha')
    if any(k not in event for k in required):raise ValueError('missing fixture field')
    b=event['token']
    if not isinstance(event['answer'],str):raise ValueError('answer must be text')
    answer=unicodedata.normalize('NFC',event['answer'])
    if not (isinstance(b,bytes) and 0<len(b)<=256 and len(b)%2==0 and answer.strip()):
        raise ValueError('invalid token or answer')
    codes=struct.unpack('<'+'H'*(len(b)//2),b)
    if not all(v<32768 and len({(v>>k)&7 for k in range(0,13,3)})==5 for v in codes):
        raise ValueError('invalid packed Rank15')
    if event['lang'] not in ('ko','en-us') or event['mode'] not in ('normal','whisper'):
        raise ValueError('invalid language/mode')
    if not isinstance(event['source_bytes'],bytes) or event['source_sha']!=H(event['source_bytes']):
        raise ValueError('fixture source digest mismatch')
    if not (type(event['start']) is int and type(event['end']) is int and 0<=event['start']<event['end']):
        raise ValueError('invalid original span')
    if type(event['rate']) not in (int,float) or not math.isfinite(event['rate']) or event['rate']<=0:
        raise ValueError('invalid rate')
    if not isinstance(event['proof_sha'],str) or not re.fullmatch('[0-9a-f]{64}',event['proof_sha']):
        raise ValueError('invalid fixture proof digest')
    # Codec namespace + exact token + language/mode/answer; noise/rate remain evidence metadata.
    pair=H(J(['rank15-v1',H(b),event['lang'],event['mode'],answer]).encode())
    observation=H(J(['rank15-v1',event['source_sha'],event['start'],event['end']]).encode())
    source_extra=J(dict(answer=answer,source_sha=event['source_sha'],start=event['start'],end=event['end'],
                        rate=event['rate'],proof_sha=event['proof_sha']))
    # One writer transaction: admitted receipt, evidence, aggregate. All rollback together.
    receipt=H(('receipt:'+observation).encode())
    bound=(receipt,pair,observation,event['lang'],event['mode'],b,H(b),source_extra)
    setup_connection(c)
    c.execute('BEGIN IMMEDIATE')
    try:
        old=c.execute("select pair_sha256 from tokens where row_kind='confirmed-evidence' and observation_sha256=?",
                      (observation,)).fetchone()
        part=c.execute("select frames_blob,extra,verified_hits from tokens where row_kind='confirmed-pair' and pair_sha256=?",(pair,)).fetchone()
        evidence_count=c.execute("select count(*) from tokens where row_kind='confirmed-evidence' and pair_sha256=?",(pair,)).fetchone()[0]
        if (part is None and evidence_count!=0) or (part is not None and (part[0]!=b or json.loads(part[1])['answer']!=answer
                or type(part[2]) is not int or part[2]!=evidence_count)):
            raise ValueError('pair identity or count mismatch')
        if old:
            if old[0]!=pair:raise ValueError('same evidence, conflicting answer/token: review required')
            c.commit();return 'REPLAY'
        if evidence_count>=2**63-1:raise ValueError('verified hit overflow')
        # Only this exact validated tuple may create its immutable receipt.
        c.create_function('fixture_receipt_admitted',8,lambda *a:int(a==bound))
        try:
            c.execute("""insert into tokens
                (sha256,lang,label,mode,noise,frames_blob,created_at,origin,frames_sha256,
                 extra,row_kind,pair_sha256,observation_sha256,verified_hits)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,0)""",
                (receipt,event['lang'],'hit-receipt:'+observation,event['mode'],'unknown',b,
                 'fixture','PROPOSAL_ONLY',H(b),source_extra,'confirmed-receipt',pair,observation))
        finally:
            c.create_function('fixture_receipt_admitted',8,lambda *a:0)
        # Trigger materializes/updates pair from actual evidence count in this same statement.
        c.execute("""insert into tokens
             (sha256,lang,label,mode,noise,frames_blob,created_at,origin,frames_sha256,extra,row_kind,pair_sha256,observation_sha256,verified_hits,receipt_sha256)
             values(?,?,?,?,?,?,?,?,?,?,?,?,?,0,?)""",
             (H(('evidence:'+observation).encode()),event['lang'],'hit-evidence:'+observation,event['mode'],'unknown',
              b,'fixture','PROPOSAL_ONLY',H(b),source_extra,'confirmed-evidence',pair,observation,receipt))
        if fail_after_evidence:raise RuntimeError('fixture interrupted after evidence and trigger')
        got=c.execute("select verified_hits from tokens where row_kind='confirmed-pair' and pair_sha256=?",(pair,)).fetchone()
        if got!=(evidence_count+1,):raise ValueError('pair materialization failed')
        c.commit();return 'INSERT_PAIR' if part is None else 'INCREMENT_PAIR'
    except BaseException:
        c.rollback();raise


def event(source=b'a',answer='가',**kw):
    d=dict(source_bytes=source,source_sha=H(source),token=struct.pack('<H',787),
           start=0,end=10,lang='ko',mode='whisper',answer=answer,rate=1,
           role='independent-confirmed',proof_sha=H(b'fixture-proof'))
    return dict(d,**kw)


def pairs(c):
    return [(json.loads(x)['answer'],n) for x,n in c.execute(
        "select extra,verified_hits from tokens where row_kind='confirmed-pair' order by verified_hits desc,pair_sha256")]


EXACT_SEARCH="""select pair_sha256,frames_sha256,frames_blob,extra,verified_hits
  from tokens where row_kind='confirmed-pair' and lang=? and mode=? and frames_sha256=? and frames_blob=?
  order by verified_hits desc,pair_sha256"""


def exact_query_plan(c,lang,mode,token):
    return [r[3] for r in c.execute('explain query plan '+EXACT_SEARCH,(lang,mode,H(token),token))]


def rank_candidates(c,lang,mode,token=None,distances=None):
    """Fixture-only ranking: exact bytes first or supplied acoustic distances.
    Distances must come from a separate acoustic scorer; no invented tolerance.
    Equal-distance ties use verified hits, then stable pair identity, never prune.
    """
    if lang not in ('ko','en-us') or mode not in ('normal','whisper'):
        raise ValueError('invalid ranking namespace')
    if (token is None)==(distances is None):raise ValueError('choose exact token or acoustic distances')
    if token is not None and not isinstance(token,bytes):raise ValueError('invalid exact token')
    if distances is not None and (not isinstance(distances,dict) or any(
       not isinstance(k,str) or not re.fullmatch('[0-9a-f]{64}',k) or type(v) is not int or v<0
       for k,v in distances.items())):raise ValueError('invalid acoustic distances')
    if token is not None:
        q=c.execute(EXACT_SEARCH,(lang,mode,H(token),token))
        return [dict(pair_sha=pair,answer=json.loads(extra)['answer'],verified_hits=hits,distance=0)
                for pair,fh,blob,extra,hits in q]
    q=c.execute("""select pair_sha256,frames_sha256,frames_blob,extra,verified_hits
        from tokens where row_kind='confirmed-pair' and lang=? and mode=?""",(lang,mode))
    found=[dict(pair_sha=pair,answer=json.loads(extra)['answer'],verified_hits=hits,distance=distances[fh])
           for pair,fh,blob,extra,hits in q if fh in distances]
    return sorted(found,key=lambda r:(r['distance'],-r['verified_hits'],r['pair_sha']))


class TestProposal(unittest.TestCase):
    def test_unique_key_schema(self):
        with closing(fixture_db()) as c:
            indexes={r[1]:(r[2],r[4]) for r in c.execute('pragma index_list(tokens)')}
            for name,col in (('pair_once','pair_sha256'),('confirmed_observation_once','observation_sha256')):
                self.assertEqual(indexes[name],(1,1))
                self.assertEqual([r[2] for r in c.execute('pragma index_info('+name+')')],[col])
    def test_same_pair_distinct_observation_and_replay(self):
        with closing(fixture_db()) as c:
            self.assertEqual(fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF),'INSERT_PAIR')
            self.assertEqual(fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF),'REPLAY')
            self.assertEqual(fixture_confirm(c,event(rate=2),FIXTURE_VERIFIER_PROOF),'REPLAY')
            self.assertEqual(fixture_confirm(c,event(b'b'),FIXTURE_VERIFIER_PROOF),'INCREMENT_PAIR')
            self.assertEqual(pairs(c),[('가',2)])
            self.assertEqual(c.execute("select count(*) from tokens where row_kind='confirmed-evidence'").fetchone(),(2,))
    def test_competing_answer_and_priority(self):
        with closing(fixture_db()) as c:
            for v in (event(),event(b'b'),event(b'c','나')):
                fixture_confirm(c,v,FIXTURE_VERIFIER_PROOF)
            self.assertEqual(pairs(c),[('가',2),('나',1)])
            self.assertEqual(c.execute("select count(distinct frames_sha256) from tokens where row_kind='confirmed-pair'").fetchone(),(1,))
    def test_rank_exact_and_acoustic_ties(self):
        with closing(fixture_db()) as c:
            for e in (event(),event(b'b'),event(b'c','나')):
                fixture_confirm(c,e,FIXTURE_VERIFIER_PROOF)
            token=event()['token']
            def exact():return rank_candidates(c,'ko','whisper',token=token)
            self.assertEqual([(r['answer'],r['verified_hits']) for r in exact()],[('가',2),('나',1)])
            fixture_confirm(c,event(b'd','나'),FIXTURE_VERIFIER_PROOF)
            tied=exact();self.assertEqual({r['answer'] for r in tied},{'가','나'})
            self.assertEqual([r['verified_hits'] for r in tied],[2,2]);self.assertEqual(tied,exact())
            fixture_confirm(c,event(b'e','나'),FIXTURE_VERIFIER_PROOF)
            self.assertEqual([(r['answer'],r['verified_hits']) for r in exact()],[('나',3),('가',2)])
            other=struct.pack('<H',794)
            fixture_confirm(c,event(b'f','다',token=other),FIXTURE_VERIFIER_PROOF)
            r=rank_candidates(c,'ko','whisper',distances={H(token):5,H(other):4})
            self.assertEqual([(x['answer'],x['distance'],x['verified_hits']) for x in r],
                             [('다',4,1),('나',5,3),('가',5,2)])
            r=rank_candidates(c,'ko','whisper',distances={H(token):5,H(other):5})
            self.assertEqual([x['answer'] for x in r],['나','가','다'])
            self.assertEqual(exact()[0]['answer'],'나')
            plan=exact_query_plan(c,'ko','whisper',token)
            self.assertTrue(any('confirmed_exact_search' in p for p in plan),plan)
            self.assertFalse(any('TEMP B-TREE' in p.upper() for p in plan),plan)
            brute=[dict(pair_sha=p,answer=json.loads(e)['answer'],verified_hits=h,distance=0)
              for p,b,e,h in c.execute("select pair_sha256,frames_blob,extra,verified_hits from tokens where row_kind='confirmed-pair' and lang='ko' and mode='whisper'") if b==token]
            self.assertEqual(exact(),sorted(brute,key=lambda r:(-r['verified_hits'],r['pair_sha'])))
    def test_mode_namespace(self):
        with closing(fixture_db()) as c:
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            fixture_confirm(c,event(b'b',mode='normal'),FIXTURE_VERIFIER_PROOF)
            self.assertEqual(c.execute("select count(*) from tokens where row_kind='confirmed-pair'").fetchone(),(2,))
            self.assertEqual(c.execute("select mode,verified_hits from tokens where row_kind='confirmed-pair' order by mode").fetchall(),[('normal',1),('whisper',1)])
            with self.assertRaises(ValueError):fixture_confirm(c,event(mode='normal'),FIXTURE_VERIFIER_PROOF)
    def test_unconfirmed_and_conflict(self):
        with closing(fixture_db()) as c:
            for v,proof in [(event(),None),(event(role='candidate-only'),FIXTURE_VERIFIER_PROOF)]:
                self.assertEqual(fixture_confirm(c,v,proof),'UNCONFIRMED')
            self.assertEqual(c.execute('select count(*) from tokens').fetchone(),(0,))
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            with self.assertRaises(ValueError):fixture_confirm(c,event(answer='나'),FIXTURE_VERIFIER_PROOF)
            self.assertEqual(pairs(c),[('가',1)])
    def test_hard_validation_and_sql_invariants(self):
        with closing(fixture_db()) as c:
            for bad in (event(token=b'x'),event(answer=''),event(start=True),event(mode='bad'),
                        event(source_sha='a'*64),event(proof_sha='bad'),event(rate=float('nan'))):
                with self.assertRaises(ValueError):fixture_confirm(c,bad,FIXTURE_VERIFIER_PROOF)
            self.assertEqual(c.execute('select count(*) from tokens').fetchone(),(0,))
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            for sql in (
                 "update tokens set pair_sha256=NULL where row_kind='confirmed-pair'",
                 "update tokens set observation_sha256=NULL where row_kind='confirmed-evidence'",
                 "update tokens set verified_hits=2 where row_kind='confirmed-pair'",
                 "update tokens set verified_hits=9223372036854775807+1 where row_kind='confirmed-pair'",
                 "delete from tokens where row_kind='confirmed-evidence'",
                 "update tokens set row_kind='legacy-observation' where row_kind='confirmed-evidence'"):
                with self.assertRaises(sqlite3.IntegrityError):c.execute(sql)
                c.rollback()
            self.assertEqual(pairs(c),[('가',1)])
            cols=[r[1] for r in c.execute('pragma table_info(tokens)') if r[1]!='id']
            receipt=dict(zip(cols,c.execute('select '+','.join(cols)+" from tokens where row_kind='confirmed-evidence'").fetchone()))
            for changes in (dict(observation_sha256=None),dict(pair_sha256=None),dict(extra='bad-json'),
                            dict(extra=J(dict(answer='나'))),dict(mode='normal'),dict(frames_blob=b'other')):
                row=dict(receipt,sha256='f'*64,observation_sha256='e'*64,**{})
                row.update(changes)
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute('insert into tokens('+','.join(cols)+') values('+','.join('?' for _ in cols)+')',
                              tuple(row[k] for k in cols))
                c.rollback()
            self.assertEqual(pairs(c),[('가',1)])
    def test_replace_guard_recursive_triggers_off(self):
        with closing(fixture_db()) as c:
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            c.execute('pragma recursive_triggers=OFF')
            self.assertEqual(c.execute('pragma recursive_triggers').fetchone(),(0,))
            before=list(c.execute('select * from tokens order by id'))
            for ident,digest in c.execute("select id,sha256 from tokens where row_kind!='legacy-observation'").fetchall():
                for sql,args in (
                    ("insert or replace into tokens(sha256,lang,label,mode,frames_blob,created_at) values(?,?,?,?,?,?)",
                     (digest,'ko','legacy','normal',b'x','fixture')),
                    ("insert or replace into tokens(id,sha256,lang,label,mode,frames_blob,created_at) values(?,?,?,?,?,?,?)",
                     (ident,'unused','ko','legacy','normal',b'x','fixture'))):
                    with self.assertRaises(sqlite3.IntegrityError):c.execute(sql,args)
                    c.rollback()
            self.assertEqual(list(c.execute('select * from tokens order by id')),before)
            cols=[r[1] for r in c.execute('pragma table_info(tokens)') if r[1]!='id']
            for kind,key in [('confirmed-pair','pair_sha256'),('confirmed-evidence','observation_sha256')]:
                row=dict(zip(cols,c.execute('select '+','.join(cols)+' from tokens where row_kind=?',(kind,)).fetchone()))
                row['sha256']='f'*64
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute('insert or replace into tokens('+','.join(cols)+') values('+','.join('?' for _ in cols)+')',tuple(row[k] for k in cols))
                c.rollback()
            c.execute("insert into tokens(sha256,lang,label,mode,frames_blob,created_at) values('legacy','ko','가','normal',x'0000','fixture')")
            c.commit()
            target=c.execute("select sha256 from tokens where row_kind='confirmed-evidence'").fetchone()[0]
            with self.assertRaises(sqlite3.IntegrityError):c.execute("update or replace tokens set sha256=? where sha256='legacy'",(target,))
            c.rollback()
            with self.assertRaises(sqlite3.IntegrityError):c.execute("update tokens set noise='clean' where row_kind='confirmed-pair'")
            c.rollback()
            self.assertEqual(pairs(c),[('가',1)])
            self.assertEqual(c.execute("select count(*) from tokens where row_kind='confirmed-evidence'").fetchone(),(1,))
    def test_concurrent_receipts(self):
        with tempfile.TemporaryDirectory() as t:
            db=pathlib.Path(t)/'fixture.sqlite'
            with closing(sqlite3.connect(db)) as c:c.executescript(DDL+PROPOSED_DDL)
            def worker(e):
                with closing(sqlite3.connect(db,timeout=20)) as c:
                    try:return fixture_confirm(c,e,FIXTURE_VERIFIER_PROOF)
                    except ValueError:return 'CONFLICT'
            fresh=[event(str(i).encode()) for i in range(17)]
            with ThreadPoolExecutor(max_workers=6) as pool:
                got=list(pool.map(worker,fresh+fresh[:16]))
            self.assertEqual(got.count('INSERT_PAIR')+got.count('INCREMENT_PAIR'),17)
            self.assertEqual(got.count('REPLAY'),16)
            self.assertEqual(worker(event(b'0','나')),'CONFLICT')
            with closing(sqlite3.connect(db)) as c:
                self.assertEqual(pairs(c),[('가',17)])
                self.assertEqual(c.execute("select count(*) from tokens where row_kind='confirmed-evidence'").fetchone(),(17,))
    def test_atomic_failure_and_legacy_preservation(self):
        with closing(fixture_db()) as c:
            c.execute("insert into tokens(sha256,lang,label,mode,frames_blob,created_at) values('legacy','ko','가','normal',x'0000','fixture')")
            c.commit();old=c.execute("select * from tokens where sha256='legacy'").fetchone()
            with self.assertRaises(RuntimeError):
                fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF,True)
            self.assertEqual(c.execute('select count(*) from tokens').fetchone(),(1,))
            fixture_confirm(c,event(),FIXTURE_VERIFIER_PROOF)
            self.assertEqual(c.execute("select * from tokens where sha256='legacy'").fetchone(),old)
            self.assertEqual(pairs(c),[('가',1)])
            self.assertEqual(c.execute("select count(*) from sqlite_master where type='table' and name not like 'sqlite_%'").fetchone(),(1,))
            self.assertEqual(c.execute('pragma integrity_check').fetchone(),('ok',))

if __name__=='__main__':unittest.main(verbosity=2)
