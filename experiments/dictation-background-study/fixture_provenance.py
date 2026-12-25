"""Bind the async fixture paths to the approved synthetic reference data."""
from contextlib import closing
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import tempfile

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def approved_tempo_hashes(v3, db):
    # The v3 approval checks the complete database bytes, including source/fast hashes.
    with tempfile.TemporaryDirectory() as td:
        path = Path(td) / 'pinned.sqlite'
        path.write_bytes(v3.verified_db_bytes(db))
        with closing(sqlite3.connect(path.as_uri() + '?mode=ro', uri=True)) as conn:
            rows = conn.execute("SELECT cp, text, source_hash, fast_hash, provenance, human_verified FROM stable_candidate ORDER BY cp").fetchall()
    result = {}
    for cp, label, normal, fast, source, human in rows:
        if (type(cp) is not int or not 0xAC00 <= cp <= 0xD7A3 or label != chr(cp)
                or cp in result or source != 'SAME_SOURCE_SYNTHETIC_TEMPO' or human != 0
                or any(not isinstance(h,str) or not re.fullmatch('[0-9a-f]{64}',h) for h in (normal,fast))):
            raise ValueError('invalid approved tempo inventory')
        result[cp] = (normal,fast)
    if len(result) != 399:
        raise ValueError('unexpected approved tempo inventory count')
    return result

def read_manifest(root, name, hashes, *, kind, manifest_hash=None):
    """Validate each row against approved hashes, canonical path and source relationship."""
    root = Path(root).resolve()
    manifest = root / name
    if manifest.is_symlink():
        raise ValueError('symlink manifest')
    data = manifest.read_bytes()
    if manifest_hash is not None and hashlib.sha256(data).hexdigest() != manifest_hash:
        raise ValueError('unapproved fixture manifest')
    out = {}
    for line in data.decode('utf-8').splitlines():
        r = json.loads(line)
        cp = r.get('cp')
        if type(cp) is not int or cp not in hashes or r.get('text') != chr(cp) or cp in out:
            raise ValueError('invalid fixture label')
        rel = f'audio/{cp}.wav'
        if r.get('wav') != rel:
            raise ValueError('noncanonical fixture path')
        path = root / rel
        if path.is_symlink() or path.resolve() != root / rel or not path.is_file():
            raise ValueError('fixture escaped source directory')
        h = r.get('wav_sha256')
        if not isinstance(h,str) or not re.fullmatch('[0-9a-f]{64}',h) or digest(path) != h:
            raise ValueError('fixture waveform digest mismatch')
        normal, fast = hashes[cp]
        if kind == 'normal':
            if r.get('mode') != 'normal' or r.get('provenance') != 'SYNTHETIC_ONLY' or h != normal:
                raise ValueError('unapproved normal synthetic waveform')
        elif kind == 'fast':
            if (r.get('mode') != 'fast1.5_pitch_preserved' or r.get('provenance') != 'SYNTHETIC_ONLY'
                    or r.get('parent_wav_sha256') != normal or h != fast or r.get('tempo') != 1.5):
                raise ValueError('unapproved fast synthetic derivative')
        elif kind == 'whisper':
            if (manifest_hash is None or r.get('synthetic') is not True
                    or r.get('evidence_kind') != 'SYNTHETIC_WHISPER_VARIANT'):
                raise ValueError('unapproved whisper variant')
        else:
            raise ValueError('unknown fixture kind')
        out[cp] = path
    if out.keys() != hashes.keys():
        raise ValueError('incomplete fixture inventory')
    return out

def load_review_fixtures(v3, db, normal, fast, whisper):
    hashes = approved_tempo_hashes(v3, db)
    pins = v3.approved_pins()['optional_bank_assets_sha256']
    n = read_manifest(normal,'normal.jsonl',hashes,kind='normal',manifest_hash=pins['normal_manifest'])
    f = read_manifest(fast,'fast.jsonl',hashes,kind='fast')
    w = read_manifest(whisper,'whisper.jsonl',hashes,kind='whisper',manifest_hash=pins['whisper_manifest'])
    fixtures = []
    order = list(n)
    for i in range(0,len(order),33):
        cp = order[i]
        fixtures.extend([(n[cp],'ordinary','synthetic_tts_fixture'),
                         (f[cp],'ordinary','synthetic_tts_fixture'),
                         (w[cp],'whisper','synthetic_tts_fixture')])
    if len(fixtures)!=39:
        raise ValueError('unexpected benchmark fixture count')
    return fixtures
