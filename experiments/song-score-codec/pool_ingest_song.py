#!/usr/bin/env python3
"""Ingest the self-synthesized song's syllables into the shared Rank15 main pool
(experiments/rank15-pool/main_pool.sqlite, WAL) — tag rule respected:
  * clean solo vocal syllable  -> noise='clean'  + tags ['무노이즈', ...]
  * same syllable cut from the full mix (drums+bass+chords accompaniment)
                              -> noise='noisy'  + tags ['잡음포함', 'noise:accompaniment', 'snr:<x>dB', ...]

For each of the 214 song vocal notes (work/song_truth.json):
  clean : work/stem_vocal.wav slice [start, start+dur]
  noisy : work/song.wav       slice [start, start+dur]
Rank15 codes = rank15_core.sketch(pcm int16le bytes)  (512/160 Hann, POWER_FLOOR).
Idempotent via pool_ingest.sha_key (INSERT OR IGNORE).  round='song-codec',
origin='SONG_CODEC_R1'.

Writes results/pool-ingest-song.json.
"""
from __future__ import annotations

# Writes to the shared pool database only with an explicit --ingest.
if __name__ == '__main__':
    import sys as _wk_sys
    if '--ingest' not in _wk_sys.argv[1:]:
        print('usage: python3 pool_ingest_song.py --ingest  (nothing is written without --ingest)')
        print('would write: 2 rows per vocal note (clean solo syllable, noisy full-mix cut) to the '
              'tokens table of experiments/rank15-pool/main_pool.sqlite (origin SONG_CODEC_R1), '
              'one pool_meta timestamp, and results/pool-ingest-song.json')
        import json as _wk_json
        import pathlib as _wk_path
        _wk_truth = _wk_path.Path(__file__).resolve().parent / 'work' / 'song_truth.json'
        if _wk_truth.is_file():
            _wk_n = len(_wk_json.loads(_wk_truth.read_text(encoding='utf-8'))['vocal'])
            print(f'vocal notes: {_wk_n} -> up to {2 * _wk_n} rows')
        else:
            print('row count unknown: work/song_truth.json is local, not published')
        raise SystemExit(0)

import hashlib
import json
import pathlib
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'rank15-pool'))
import song_lib as S                 # noqa: E402
import pool_ingest as PI            # noqa: E402
import rank15_core as core          # noqa: E402

WORK = S.WORK
RESULTS = S.RESULTS
SR = S.SR
ROUND = 'song-codec'
ORIGIN = 'SONG_CODEC_R1'
SYNTH_VER = 'espeak-ng-wasm-1.52-dev + rubberband-formant + vibrato-resample'


def main():
    sc = json.load(open(WORK / 'song_truth.json'))
    vocal_i16, _ = S.read_wav(WORK / 'stem_vocal.wav')
    mix_i16, _ = S.read_wav(WORK / 'song.wav')
    drums_i16, _ = S.read_wav(WORK / 'stem_drums.wav')
    # accompaniment = mix - vocal (energy reference for snr tag)
    acc = mix_i16.astype(np.float64) - vocal_i16.astype(np.float64)

    conn = PI.connect()
    before = conn.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    rows = []
    row_idx = 0
    skips = 0

    def sketch_blob(pcm_i16):
        raw = np.asarray(pcm_i16, dtype='<i2').tobytes()
        if len(raw) < 1024:
            raw = raw + b'\x00' * (1024 - len(raw))
        codes = core.sketch(raw)
        return core.pack_codes(codes), len(codes)

    for v in sc['vocal']:
        a = int(round(v['start_s'] * SR))
        b = min(len(vocal_i16), int(round((v['start_s'] + v['dur_s']) * SR)))
        clean_pcm = vocal_i16[a:b]
        mix_pcm = mix_i16[a:b]
        acc_pcm = acc[a:b]
        rv = float(np.sqrt((clean_pcm.astype(np.float64) ** 2).mean()))
        ra = float(np.sqrt((acc_pcm ** 2).mean()))
        snr = round(20.0 * np.log10(max(rv, 1e-9) / max(ra, 1e-9)), 1)
        fl = []
        if v['long']:
            fl.append('long')
        if v['vibrato']:
            fl.append('vibrato')
        base_extra = {'midi': v['midi'], 'dur_s': v['dur_s'], 'section': v['section'],
                      'text': v['text'], 'vib_hz': v.get('vib_hz'), 'flags': fl}
        for kind in ('clean', 'noisy'):
            if kind == 'clean':
                pcm = clean_pcm
                noise = 'clean'
                extra_tags = ['song-codec', 'synthetic', 'vocal-solo', f"pitch:{v['midi']}",
                              f"section:{v['section']}"] + fl
                stretch = 'song:melody'
                pcm_sha = hashlib.sha256(np.asarray(pcm, dtype='<i2').tobytes()).hexdigest()
            else:
                pcm = mix_pcm
                noise = 'noisy'
                extra_tags = ['song-codec', 'synthetic', 'vocal-in-mix', f"pitch:{v['midi']}",
                              f"section:{v['section']}", f'snr:{snr}dB',
                              'accompaniment:drums+bass+chords'] + fl
                stretch = 'song:melody+mix'
                pcm_sha = hashlib.sha256(np.asarray(pcm, dtype='<i2').tobytes()).hexdigest()
            blob, ncode = sketch_blob(pcm)
            fsha = hashlib.sha256(blob).hexdigest()
            if ncode == 0:
                skips += 1
                continue
            if noise == 'clean':
                tags = PI.tags_for('clean', extra_tags)
            else:
                tags = PI.tags_for('noisy', extra_tags, noise_kind='accompaniment')
            sha = PI.sha_key('ko', v['text'], 'normal', noise, '1', stretch, fsha, ORIGIN, row_idx)
            extra = dict(base_extra)
            extra.update({'snr_vocal_to_accomp_db': snr, 'mix_kind': kind,
                          'event_t_ms': int(round(v['start_s'] * 1000))})
            rows.append({
                'sha256': sha, 'lang': 'ko', 'label': v['text'], 'codepoint': int(v['codepoint']),
                'mode': 'normal', 'noise': noise, 'speed': '1', 'stretch_kind': stretch,
                'source': PI.SOURCE_WASM, 'synth_ver': SYNTH_VER, 'round': ROUND,
                'tags': json.dumps(tags, ensure_ascii=False),
                'frames_blob': blob, 'created_at': PI.now_utc(), 'origin': ORIGIN,
                'origin_row': row_idx, 'code_count': int(ncode), 'frames_sha256': fsha,
                'pcm_sha256': pcm_sha, 'rate_requested': 1.0, 'rate_observed': None,
                'canonical_id': None, 'extra': json.dumps(extra, ensure_ascii=False),
            })
            row_idx += 1

    ins, skipped = PI.insert_rows(conn, rows)
    after = conn.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    # compliance checks
    bad_clean = conn.execute("SELECT COUNT(*) FROM tokens WHERE noise='clean' AND tags NOT LIKE '%무노이즈%'").fetchone()[0]
    bad_noisy = conn.execute("SELECT COUNT(*) FROM tokens WHERE noise='noisy' AND tags NOT LIKE '%잡음포함%'").fetchone()[0]
    orig_counts = conn.execute("SELECT noise, COUNT(*) FROM tokens WHERE origin=? GROUP BY 1", (ORIGIN,)).fetchall()
    conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                 ('last_ingest_song_codec_utc', PI.now_utc()))
    conn.commit()
    conn.close()

    res = {'db': str(PI.DB_PATH), 'rows_prepared': len(rows), 'inserted': ins,
           'skipped_existing_or_empty': skipped, 'db_rows_before': before, 'db_rows_after': after,
           'origin_rows': {k: v for k, v in orig_counts},
           'tag_compliance': {'clean_without_무노이즈': bad_clean, 'noisy_without_잡음포함': bad_noisy},
           'schema_note': 'round=song-codec origin=SONG_CODEC_R1; clean=solo vocal syllable, '
                          'noisy=same syllable from full mix (drums+bass+chords, noise:accompaniment)'}
    (RESULTS / 'pool-ingest-song.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(res, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
