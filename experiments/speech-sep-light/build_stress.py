#!/usr/bin/env python3
"""Build the sentence stress set for the lightweight speech-separation benchmark.

Own-created Korean sentences (no copyrighted audio/lyrics), synthesized with
eSpeak-NG WASM 1.52-dev (`ko` normal, `ko+whisper` breathy) at 160 wpm /
pitch 50; fast conditions = FFmpeg atempo 2x / 3x (same as Rank15 rounds).

Speech conditions: ko 1x, ko 2x, ko 3x, whisper 1x, whisper 2x
Interferences   : percussive_135bpm, tap_irregular, wind_gust
SNR             : 0, 5, 10 dB (active-speech RMS SNR)

Writes work/stress.sqlite with clips / mixes (zlib PCM int16le).
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-expansion/node_modules/espeak-ng']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import os
import json
import math
import pathlib
import sqlite3
import subprocess
import sys
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
import interference as IF  # noqa: E402

NODE = os.environ.get('NODE', 'node')
HELPER = str(EXP / 'rank15-expansion' / 'espeak_wasm.mjs')
FFMPEG = '/usr/local/bin/ffmpeg'
SR = 16000
SEED = 20261228

SENTENCES = {
    'A': '오늘 날씨가 참 좋습니다',
    'B': '지금 바로 회의를 시작하겠습니다',
    'C': '빠르게 말해도 끝까지 알아들어야 합니다',
}
# (cond_id, voice, mode, speed, stretch_kind, atempo)
CONDS = [
    ('ko_1x', 'ko', 'normal', '1', 'none', None),
    ('ko_2x', 'ko', 'normal', '2', 'atempo', 'atempo=2'),
    ('ko_3x', 'ko', 'normal', '3', 'atempo', 'atempo=2,atempo=1.5'),
    ('whisper_1x', 'ko+whisper', 'whisper', '1', 'none', None),
    ('whisper_2x', 'ko+whisper', 'whisper', '2', 'atempo', 'atempo=2'),
]


def _run(args, inp=None, timeout=120):
    p = subprocess.run(args, input=inp, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if p.returncode != 0:
        raise RuntimeError('%s failed rc=%s: %s' % (args[0], p.returncode,
                                                     p.stderr.decode('utf-8', 'replace')[:400]))
    return p.stdout


def synth_pcm(voice, text, atempo=None, speed='160', pitch='50'):
    wav = _run([NODE, HELPER, voice, text, speed, pitch])
    pcm = _run([FFMPEG, '-nostdin', '-v', 'error', '-i', 'pipe:0', '-ac', '1', '-ar', str(SR),
                '-c:a', 'pcm_s16le', '-f', 's16le', 'pipe:1'], inp=wav)
    if atempo:
        pcm = _run([FFMPEG, '-nostdin', '-v', 'error', '-f', 's16le', '-ar', str(SR), '-ac', '1',
                    '-i', 'pipe:0', '-af', atempo, '-ar', str(SR), '-ac', '1',
                    '-c:a', 'pcm_s16le', '-f', 's16le', 'pipe:1'], inp=pcm)
    return np.frombuffer(pcm, dtype='<i2').astype(np.int16)


def syll_count(text):
    return sum(1 for ch in text if 0xAC00 <= ord(ch) <= 0xD7A3)


def main():
    WORK.mkdir(parents=True, exist_ok=True)
    db = WORK / 'stress.sqlite'
    if db.exists():
        db.unlink()
    conn = sqlite3.connect(str(db))
    conn.executescript('''
    CREATE TABLE clips(clip_id INTEGER PRIMARY KEY, sentence TEXT, text TEXT, voice TEXT,
                       mode TEXT, speed TEXT, stretch_kind TEXT, syllables INTEGER,
                       samples INTEGER, pcm_z BLOB);
    CREATE TABLE mixes(mix_id INTEGER PRIMARY KEY, clip_id INTEGER, interference TEXT,
                       snr REAL, samples INTEGER, mix_z BLOB, noise_z BLOB, scale REAL);
    CREATE TABLE outputs(mix_id INTEGER, method TEXT, samples INTEGER, pcm_z BLOB,
                         PRIMARY KEY(mix_id, method));
    ''')
    clip_meta = {}
    cid = 0
    for sent in SENTENCES:
        text = SENTENCES[sent]
        for cond, voice, mode, speed, skind, atempo in CONDS:
            pcm = synth_pcm(voice, text, atempo)
            conn.execute('INSERT INTO clips VALUES (?,?,?,?,?,?,?,?,?,?)',
                         (cid, sent, text, voice, mode, speed, skind, syll_count(text),
                          len(pcm), zlib.compress(pcm.astype('<i2').tobytes(), 6)))
            clip_meta[cid] = {'sentence': sent, 'cond': cond, 'mode': mode, 'speed': speed,
                              'samples': int(len(pcm))}
            print(f'clip {cid}: {sent} {cond} {len(pcm)} samples ({len(pcm)/SR:.2f}s)', flush=True)
            cid += 1
    mix_id = 0
    for c in range(cid):
        row = conn.execute('SELECT samples, pcm_z, mode FROM clips WHERE clip_id=?', (c,)).fetchone()
        n = row[0]
        pcm = np.frombuffer(zlib.decompress(row[1]), dtype='<i2')
        for ki, kind in enumerate(IF.INTERFERENCES):
            for si, snr in enumerate(IF.SNRS):
                seed = SEED + c * 1000 + ki * 100 + si * 10
                noise = IF.make_interference(kind, n, seed)
                mix, noise_s, scale = IF.mix_snr(pcm, noise, snr)
                conn.execute('INSERT INTO mixes VALUES (?,?,?,?,?,?,?,?)',
                             (mix_id, c, kind, snr, n,
                              zlib.compress(IF.to_pcm(mix).astype('<i2').tobytes(), 6),
                              zlib.compress(IF.to_pcm(noise_s * 0.5 / max(1e-9, np.abs(noise_s).max() * 0.5)).astype('<i2').tobytes() if False else IF.to_pcm(noise_s).astype('<i2').tobytes(), 6),
                              scale))
                mix_id += 1
    conn.commit()
    print('clips', cid, 'mixes', mix_id)
    (WORK / 'stress_meta.json').write_text(json.dumps(
        {'sentences': SENTENCES, 'conds': [c[0] for c in CONDS], 'clip_meta': clip_meta,
         'n_mixes': mix_id}, ensure_ascii=False, indent=1))
    conn.close()


if __name__ == '__main__':
    main()
