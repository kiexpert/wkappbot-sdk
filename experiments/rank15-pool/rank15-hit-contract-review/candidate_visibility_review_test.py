"""Fixture-only same-table review overlay; never an accepted answer or a writer."""
from contextlib import closing
import sqlite3
import json
import re
import struct
import unittest
import unicodedata

from pair_hit_proposal_test import (
    H, J, FIXTURE_VERIFIER_PROOF, event, fixture_confirm, fixture_db,
    rank_candidates,
)


def valid_token(blob):
    if not isinstance(blob, bytes) or not 0 < len(blob) <= 256 or len(blob) % 2:
        return False
    return all(v < 32768 and len({(v >> k) & 7 for k in range(0, 13, 3)}) == 5
               for v in struct.unpack('<' + 'H' * (len(blob) // 2), blob))


LEGACY_REVIEW_INDEX = """create index legacy_exact_review_search
  on tokens(lang,mode,frames_sha256) where row_kind='legacy-observation'"""
HINT_ORIGINS = {
    'HUMAN_PUBLIC_TECH_HINT_V1','HUMAN_PUBLIC_TECH_RATE3_HINT_V1',
    'HUMAN_PUBLIC_KO_WORD_HINT_V1','HUMAN_PUBLIC_KO_ISOLATED_HINT_V1',
    'HUMAN_PUBLIC_WHISPER_HINT_V1',
}


def lexical_label(lang, label):
    if not isinstance(label,str) or len(label)>256:
        return None
    label=unicodedata.normalize('NFC',label)
    pat=r'[가-힣]+(?: [가-힣]+)*' if lang=='ko' else r"[a-zA-Z]+(?:[' -][a-zA-Z]+)*"
    if not re.fullmatch(pat,label.strip()):
        return None
    return label


def legacy_advisory_label(row,hint_validator):
    # Historic labelled clean/noisy rows may be shown as advisory only.
    # Opaque human IDs are never answer text. A source hint is considered only
    # through the existing per-origin candidate contract passed by the fixture.
    label=row['label']
    if row['noise'] in ('clean','noisy') and not str(row['origin'] or '').startswith('HUMAN_PUBLIC_'):
        return lexical_label(row['lang'],label)
    if (row['noise']!='unknown' or not isinstance(label,str)
        or not re.fullmatch(r'human:[0-9a-f]{64}',label)
        or row['origin'] not in HINT_ORIGINS or hint_validator is None):
        return None
    try:
        if hint_validator(row) is not None: # exact contract returns None or raises
            return None
        extra=json.loads(row['extra'])
        if not all(extra.get(k) is False for k in ('confirmed','auto_accept','lexical_join_eligible')):
            return None
        if type(extra.get('verified_hit_increment')) is not int or extra['verified_hit_increment']!=0:
            return None
        return lexical_label(row['lang'],extra.get('label_hint_word'))
    except (ValueError,TypeError,KeyError):
        return None


def review_fixture_db():
    c=fixture_db()
    c.execute(LEGACY_REVIEW_INDEX)
    return c


def candidate_review(c, lang, mode, *, token=None, distances=None,
                     hint_validator=None, allow_unindexed_audit=False):
    """Read-only union of labelled v1 observations and fixture verified pairs.

    Same exact bytes/language/mode/NFC answer => one candidate. Existing v1
    labels are advisory evidence only, not correctness. No unknown local audio
    records are turned into labels. No source trust, ASR or signed top-M change.
    Caller supplies independent acoustic distances in approximate mode.
    """
    if lang not in ('ko', 'en-us') or mode not in ('normal', 'whisper'):
        raise ValueError('invalid ranking namespace')
    if (token is None) == (distances is None):
        raise ValueError('choose exact token or acoustic distances')
    if token is not None and not valid_token(token):
        raise ValueError('invalid exact token')
    if distances is not None and (
        not isinstance(distances, dict) or any(
            not isinstance(k, str) or not re.fullmatch('[0-9a-f]{64}', k)
            or type(v) is not int or v < 0 for k, v in distances.items()
        )
    ):
        raise ValueError('invalid acoustic distances')
    # A multi-batch lookup sees one read snapshot. Never commit/rollback a
    # transaction borrowed from the caller.
    own_snapshot = not c.in_transaction
    if own_snapshot:
        c.execute("BEGIN")
    try:
        if not allow_unindexed_audit and not c.execute(
            "select 1 from sqlite_master where type='index' and name='legacy_exact_review_search'").fetchone():
            raise ValueError('review index missing; explicit historical audit only')
        return _candidate_review_snapshot(c,lang,mode,token,distances,hint_validator)
    finally:
        if own_snapshot:
            c.rollback()


def _candidate_review_snapshot(c,lang,mode,token,distances,hint_validator):
    # Bounded SQL parameter lists; no new tables or schema changes.
    # The fixture retains the legacy scan cost; no product performance claim.
    hashes = [H(token)] if token is not None else list(distances)
    candidates = {}
    for off in range(0, len(hashes), 500):
        batch = hashes[off:off+500]
        tail=(" and lang=? and mode=? and frames_sha256 in ("
              + ','.join('?' for _ in batch) + ')')
        # Separate partial-index predicates let both lanes use keyed lookups.
        cur=c.execute("select * from tokens where row_kind='legacy-observation'"+tail+
                      " union all select * from tokens where row_kind='confirmed-pair'"+tail,
                      (lang,mode,*batch,lang,mode,*batch))
        columns=[d[0] for d in cur.description]
        for values in cur:
            record=dict(zip(columns,values))
            kind,fh,blob,label,extra,hits,pair=(record[k] for k in (
                'row_kind','frames_sha256','frames_blob','label','extra','verified_hits','pair_sha256'))
            if not valid_token(blob) or H(blob)!=fh or (token is not None and blob!=token):
                # Same digest with different bytes or malformed packed Rank15
                # cannot be presented as a matching candidate.
                raise ValueError('invalid/colliding token identity')
            if kind == 'confirmed-pair':
                answer = json.loads(extra)['answer']
                if not isinstance(answer, str) or type(hits) is not int or hits <= 0:
                    raise ValueError('invalid verified pair')
            else:
                if hits!=0:
                    raise ValueError('invalid legacy observation')
                answer=legacy_advisory_label(record,hint_validator)
                if answer is None:
                    continue
            answer = unicodedata.normalize('NFC', answer)
            if not answer.strip():
                continue
            digest = H(J(['rank15-v1', fh, lang, mode, answer]).encode())
            if kind == 'confirmed-pair' and digest != pair:
                raise ValueError('verified pair identity mismatch')
            key = (blob, answer)
            row = candidates.setdefault(key, dict(
                pair_sha=digest, answer=answer, distance=0 if token is not None else distances[fh],
                verified_hits=0, legacy_observations=0, source_tags=set(),
                status='legacy-advisory', product_qualified=False))
            if kind == 'confirmed-pair':
                if row['verified_hits']:
                    raise ValueError('duplicate verified pair')
                row['verified_hits'] = hits
                row['status'] = 'fixture-confirmed'
                row['source_tags'].add('fixture-confirmed')
            else:
                row['legacy_observations'] += 1
                row['source_tags'].add('legacy-advisory')
    rows = list(candidates.values())
    for row in rows:
        row['source_tags'] = sorted(row['source_tags'])
    return sorted(rows, key=lambda r: (r['distance'], -r['verified_hits'], r['pair_sha']))


def legacy(c, key, answer, token, mode='whisper', origin='FIXTURE'):
    c.execute("""insert into tokens
      (sha256,lang,label,mode,frames_blob,frames_sha256,created_at,origin)
      values(?,?,?,?,?,?,?,?)""",
      (H(key), 'ko', answer, mode, token, H(token), 'fixture-only', origin))


class TestVisibility(unittest.TestCase):
    def test_all_advisory_competing_answers_preserved(self):
        with closing(review_fixture_db()) as c:
            token = event()['token']
            for i, answer in enumerate(('가', '나', '다', '라')):
                legacy(c, str(i).encode(), answer, token)
            legacy(c, b'duplicate', '가', token, origin='FIXTURE_ALT')
            c.commit()
            self.assertEqual(rank_candidates(c, 'ko', 'whisper', token=token), [])
            rows = candidate_review(c, 'ko', 'whisper', token=token)
            self.assertEqual({r['answer'] for r in rows}, {'가','나','다','라'})
            self.assertTrue(all(r['verified_hits']==0 and not r['product_qualified']
                                and r['status']=='legacy-advisory' for r in rows))
            ga=next(r for r in rows if r['answer']=='가')
            self.assertEqual(ga['legacy_observations'],2)
            self.assertEqual(ga['source_tags'],['legacy-advisory'])
            before=list(c.execute("select * from tokens where row_kind='legacy-observation' order by id"))
            fixture_confirm(c, event(answer='가'), FIXTURE_VERIFIER_PROOF)
            rows=candidate_review(c,'ko','whisper',token=token)
            self.assertEqual([r['answer'] for r in rows][0],'가')
            self.assertEqual(len(rows),4)
            self.assertEqual(rows[0]['verified_hits'],1)
            self.assertEqual(rows[0]['legacy_observations'],2)
            self.assertEqual(rows[0]['status'],'fixture-confirmed')
            self.assertTrue(all(r['verified_hits']==0 for r in rows[1:]))
            self.assertEqual(before,list(c.execute("select * from tokens where row_kind='legacy-observation' order by id")))
            self.assertEqual(len(rank_candidates(c,'ko','whisper',token=token)),1)
            plan=[r[3] for r in c.execute(
                "explain query plan select * from tokens where row_kind='legacy-observation' and lang=? and mode=? and frames_sha256=?",
                ('ko','whisper',H(token)))]
            self.assertTrue(any('legacy_exact_review_search' in q for q in plan),plan)
            self.assertFalse(c.in_transaction)
            c.execute('BEGIN')
            self.assertEqual(candidate_review(c,'ko','whisper',token=token),rows)
            self.assertTrue(c.in_transaction)
            c.rollback()
    def test_approx_distance_first_then_hits_and_unverified_ties(self):
        with closing(review_fixture_db()) as c:
            token=event()['token']; other=struct.pack('<H',794)
            legacy(c,b'one','가',token);legacy(c,b'two','나',token)
            legacy(c,b'three','다',other);legacy(c,b'other-mode','라',token,mode='normal')
            c.commit()
            fixture_confirm(c,event(answer='가'),FIXTURE_VERIFIER_PROOF)
            rows=candidate_review(c,'ko','whisper',distances={H(token):5,H(other):4})
            self.assertEqual([(r['answer'],r['distance'],r['verified_hits']) for r in rows],
                             [('다',4,0),('가',5,1),('나',5,0)])
            rows=candidate_review(c,'ko','whisper',distances={H(token):5,H(other):5})
            self.assertEqual(rows[0]['answer'],'가')
            self.assertEqual({r['answer'] for r in rows[1:]},{'나','다'})
            self.assertEqual([r['verified_hits'] for r in rows[1:]],[0,0])
            self.assertTrue(all(not r['product_qualified'] for r in rows))

    def test_opaque_unknown_and_corrupt_tokens_fail_closed(self):
        with closing(review_fixture_db()) as c:
            token=event()['token']
            legacy(c,b'valid','가',token)
            legacy(c,b'opaque-clean','human:'+'a'*64,token)
            legacy(c,b'invalid','fleurs:1|beat|0',token)
            legacy(c,b'blank',' ',token)
            legacy(c,b'forged-human','다',token,origin='HUMAN_PUBLIC_CANDIDATE_V1')
            c.execute("""insert into tokens
               (sha256,lang,label,mode,noise,frames_blob,frames_sha256,created_at,origin,extra)
               values(?,?,?,?,?,?,?,?,?,?)""",
               ('hint','ko','human:'+'b'*64,'whisper','unknown',token,H(token),'fixture-only',
                'HUMAN_PUBLIC_KO_ISOLATED_HINT_V1',J(dict(label_hint_word='나',confirmed=False,
                   auto_accept=False,lexical_join_eligible=False,verified_hit_increment=0))))
            c.commit()
            self.assertEqual([r['answer'] for r in candidate_review(c,'ko','whisper',token=token)],['가'])
            # This stand-in is only a fixture contract, never a trusted verifier.
            def validate_fixture(row):
                if row['sha256']!='hint':raise ValueError('unvalidated hint')
            self.assertEqual([r['answer'] for r in candidate_review(c,'ko','whisper',token=token,
                             hint_validator=lambda row: False)],['가'])
            rows=candidate_review(c,'ko','whisper',token=token,hint_validator=validate_fixture)
            self.assertEqual({r['answer'] for r in rows},{'가','나'})
            self.assertTrue(all(r['verified_hits']==0 and not r['product_qualified'] for r in rows))
            c.execute("update tokens set extra=? where sha256='hint'",
                      (J(dict(label_hint_word='나',confirmed=True,auto_accept=False,
                       lexical_join_eligible=False,verified_hit_increment=0)),))
            self.assertEqual([r['answer'] for r in candidate_review(c,'ko','whisper',token=token,
                             hint_validator=validate_fixture)],['가'])
            c.rollback()
            c.execute("update tokens set frames_blob=? where sha256=?",(struct.pack('<H',794),H(b'valid')))
            with self.assertRaises(ValueError):candidate_review(c,'ko','whisper',token=token)
            c.rollback()
            c.execute('drop index legacy_exact_review_search')
            with self.assertRaises(ValueError):candidate_review(c,'ko','whisper',token=token)
            self.assertEqual([r['answer'] for r in candidate_review(c,'ko','whisper',token=token,
                              allow_unindexed_audit=True)],['가'])


if __name__=='__main__':
    unittest.main(verbosity=2)
