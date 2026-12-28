#!/usr/bin/env python3
"""Bonus — 20 s round-trip taste MP3 re-synthesized ONLY from the WSSC1 tokens.

Decodes work/song_events.bin (the analyzer token stream from axis 1: 1,193
events -> 7,870 B) and rebuilds audio with simple additive synthesis:
  * vocal  : source 0, midi + flags(long, vibrato) -> harmonic voice (formant-ish
             weighting), vibrato = ±40 cent FM at 5.5 Hz when FLAG_VIB
  * drums  : source 1, id 0/1/2 -> the same kick/snare/hi-hat templates
  * bass   : source 2, midi -> additive bass
  * chords : source 3, id quality + midi root -> major/minor triad pad
No original audio/stems/lyrics files are read — only the binary token file.

Writes work/song-score-roundtrip-preview.mp3 (or $PREVIEW_MP3; <= 500 KB) and
work/preview_roundtrip.wav, results/preview.json.
"""
from __future__ import annotations

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['real-human-stream-remix/remix_lib.py']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import json
import math
import os
import pathlib
import subprocess
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import song_lib as S                 # noqa: E402
import codec_lib as C               # noqa: E402

WORK = S.WORK
RESULTS = S.RESULTS
SR = S.SR
WIN_START = 3.5
WIN_DUR = 20.0
OUT_MP3 = os.environ.get('PREVIEW_MP3', str(WORK / 'song-score-roundtrip-preview.mp3'))


def synth_vocal_token(midi, dur, vib):
    n = max(1, int(round(dur * SR)))
    t = np.arange(n) / SR
    f = S.midi_to_hz(midi)
    if vib:
        c = 40.0 * np.clip(t / 0.06, 0, 1) * np.clip((dur - t) / 0.08, 0, 1) * np.sin(2 * np.pi * 5.5 * t)
        finst = f * np.power(2.0, c / 1200.0)
        phase = 2 * np.pi * np.cumsum(finst) / SR
    else:
        phase = 2 * np.pi * f * t
    y = np.zeros(n)
    for k in range(1, 9):
        fk = f * k
        if fk > 7000:
            break
        w = (1.0 / k ** 1.1) * (1.0 + 2.2 * math.exp(-((fk - 700.0) / 320.0) ** 2)
                                + 1.2 * math.exp(-((fk - 1250.0) / 420.0) ** 2))
        y += w * np.sin(k * phase + 0.2 * k)
    env = np.ones(n)
    na = min(n, int(0.012 * SR)); nr = min(n, int(0.035 * SR))
    env[:na] = np.linspace(0, 1, na)
    env[-nr:] *= np.linspace(1, 0, nr)
    return 0.12 * y * env


def main():
    blob = (WORK / 'song_events.bin').read_bytes()
    hdr, ev, meta = C.decode_stream(blob)
    dur_s = hdr['duration_ms'] / 1000.0
    N = int(round(dur_s * SR))
    out = np.zeros(N, dtype=np.float64)
    vocal = [e for e in ev if e['source'] == C.SRC_VOCAL]
    drums = [e for e in ev if e['source'] == C.SRC_DRUM]
    bass = [e for e in ev if e['source'] == C.SRC_BASS]
    chord = [e for e in ev if e['source'] == C.SRC_CHORD]

    # vocal: hold each token until the next vocal token (<= 0.5 s)
    for i, e in enumerate(vocal):
        t0 = e['time_ms'] / 1000.0
        t1 = vocal[i + 1]['time_ms'] / 1000.0 if i + 1 < len(vocal) else dur_s
        dur = min(0.5, max(0.05, t1 - t0))
        if e['midi'] > 0:
            y = synth_vocal_token(e['midi'], dur, bool((e['flags'] or 0) & C.FLAG_VIB))
            a = int(round(t0 * SR)); b = min(N, a + len(y))
            if a < N:
                out[a:b] += y[:b - a]
    # drums
    for e in drums:
        t = e['time_ms'] / 1000.0
        amp = {0: 1.0, 1: 0.78, 2: 0.55}.get(e['id'], 0.5)
        S.add_hit(out, int(round(t * SR)), S.DRUM_TEMPLATES[e['id']], amp * 0.55)
    # bass: hold until next bass token (<= 0.9 s)
    for i, e in enumerate(bass):
        t0 = e['time_ms'] / 1000.0
        t1 = bass[i + 1]['time_ms'] / 1000.0 if i + 1 < len(bass) else dur_s
        d = min(0.9, max(0.1, t1 - t0))
        y = S.synth_bass_note(e['midi'], d, amp=1.0) if e['midi'] > 0 else None
        if y is not None:
            a = int(round(t0 * SR)); b = min(N, a + len(y))
            if a < N:
                out[a:b] += y[:b - a] * 0.055
    # chords: hold until next chord token (<= 4 s)
    for i, e in enumerate(chord):
        t0 = e['time_ms'] / 1000.0
        t1 = chord[i + 1]['time_ms'] / 1000.0 if i + 1 < len(chord) else dur_s
        d = min(4.0, max(0.2, t1 - t0))
        root = e['midi']
        tones = [root, root + (3 if e['id'] == 1 else 4), root + 7]
        for k, m in enumerate(tones):
            y = S.synth_chord_note(m, d, amp=1.0, detune=0.0015 * (k - 1))
            a = int(round(t0 * SR)); b = min(N, a + len(y))
            if a < N:
                out[a:b] += y[:b - a] * 0.035

    # preview = window [WIN_START, WIN_START+WIN_DUR)
    a = int(round(WIN_START * SR)); b = min(N, a + int(round(WIN_DUR * SR)))
    clip = out[a:b]
    pk = float(np.abs(clip).max())
    if pk > 0.95:
        clip = clip * (0.95 / pk)
    # fade edges 15 ms
    nf = int(0.015 * SR)
    clip[:nf] *= np.linspace(0, 1, nf)
    clip[-nf:] *= np.linspace(1, 0, nf)
    clip_i16 = S.to_int16(clip)
    wav = WORK / 'preview_roundtrip.wav'
    S.write_wav(wav, clip_i16)
    subprocess.run(['ffmpeg', '-nostdin', '-y', '-v', 'error', '-i', str(wav),
                    '-c:a', 'libmp3lame', '-b:a', '128k',
                    '-metadata', 'title=WSSC1 token round-trip preview (synthetic, 0% copyright)',
                    '-metadata', 'comment=Re-synthesized only from WSSC1 tokens (work/song_events.bin)',
                    OUT_MP3], check=True)
    import os
    size = os.path.getsize(OUT_MP3)
    probe = subprocess.run(['ffprobe', '-v', 'error', '-show_entries',
                            'format=duration,size,bit_rate', '-of', 'json', OUT_MP3],
                           stdout=subprocess.PIPE, check=True).stdout.decode()
    pinfo = json.loads(probe)['format']
    n_win = {
        'vocal': sum(1 for e in vocal if WIN_START <= e['time_ms'] / 1000.0 < WIN_START + WIN_DUR),
        'drum': sum(1 for e in drums if WIN_START <= e['time_ms'] / 1000.0 < WIN_START + WIN_DUR),
        'bass': sum(1 for e in bass if WIN_START <= e['time_ms'] / 1000.0 < WIN_START + WIN_DUR),
        'chord': sum(1 for e in chord if WIN_START <= e['time_ms'] / 1000.0 < WIN_START + WIN_DUR),
    }
    res = {'source_tokens': str(WORK / 'song_events.bin'), 'tokens_total': len(ev),
           'window_s': [WIN_START, WIN_START + WIN_DUR], 'window_tokens': n_win,
           'mp3_path': OUT_MP3, 'mp3_bytes': size, 'mp3_kb': round(size / 1000.0, 1),
           'under_500kb': bool(size <= 500 * 1000), 'ffprobe': pinfo,
           'rms': round(float(np.sqrt((clip ** 2).mean())), 4), 'peak': round(float(np.abs(clip).max()), 3),
           'note': 'audio re-synthesized ONLY from the decoded WSSC1 event tokens (no original audio read)'}
    (RESULTS / 'preview.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(res, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
