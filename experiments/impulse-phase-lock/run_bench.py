#!/usr/bin/env python3
"""Impulse Phase Lock (IPC) dedicated impact-removal track — paired benchmark.

Compares 4 conditions (no LLM, host CPython only):
  Baseline : existing stack = VAD audio gate (r10, vad_gate.audio_gate) + theta-PLL
             (ThetaPLLBezier, confirmed code) boundaries + Delta-tempo hints
             (remix_lib.TempoHinter, confirmed operating point w=3, thr=1.40)
  A        : IPC alone        M_A[t] = ipc10[t] >= tau
  B        : IPC + 2-stage plosive protection
             M_B[t] = M_A[t] and NOT sustain(t), sustain = max db10[t+40..t+100ms] >= sus_db
  C        : B + existing 135 BPM drum fingerprint gate (codec_lib.beat_fingerprint,
             z >= 9.0 drum mode, confirmed operating point)  -> M_C = M_B | fp.active

A baseline boundary b (20 ms frame) is removed when a condition mask is 1 in the 10 ms
look-back window [t_b-60ms, t_b+20ms] (window fixed on the dev ghost offsets: ghost
boundaries sit 30-50 ms after the impact onset).  Tempo hints are re-derived from the
kept boundaries.

Test panel (dev / test split, disjoint):
  * interference-only 5 s clips : beat 135 BPM / irregular taps / click impulses / wind
  * synthetic Korean sentence + interference mixes (espeak-WASM ko / ko+whisper, 0/5/10 dB)
  * real human Korean speech (FLEURS ko_kr, CC-BY-4.0, local cache) + interference mixes
  * plosive-initial syllables (r8_base espeak syllables; ㄱ ㄷ ㅂ ㅋ ㅌ ㅍ, normal/whisper)
    + non-plosive initial control
  * 3-stage physical signature (steering) [1] pre-onset closure 20-80 ms ->
    [2] IPC-high onset -> [3] following VOWEL-LIKE sustain (40-100 ms): an
    energetic frame whose formant-band (312-3375 Hz) / low-band (31-281 Hz)
    energy ratio >= vowel_ratio_thr (default 1.0, dev-fixed) -> s3.  The ratio
    reuses the same 512/160 Hann spectrum as IPC (0 new FFT).  The previous
    plain energy-sustain [3] is kept alongside as s3_energy / all3_energy for
    before/after comparison.

Outputs: results-impulse-phase-lock.json, work/panel.sqlite (PCM cache for pool ingest)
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
        _wk_missing += [f for f in ['rank15-round8/work/r8_base.sqlite',
                                    'rhythm-bezier-pll/work/rhythm_samples.sqlite',
                                    'real-human-smoke/data/real_human.sqlite',
                                    'rank15-round10/work/vad_model.json',
                                    'real-human-stream-remix/remix_lib.py']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import json
import math
import os
import sqlite3
import sys
import time
import zlib
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent     # <repo>/experiments/impulse-phase-lock
EXP = HERE.parent                          # <repo>/experiments
ROOT = EXP.parent                          # repository root


def _dir(marker, *cands):
    """first candidate directory that holds `marker`; else first existing dir; else last."""
    for c in cands:
        if (Path(c) / marker).is_file():
            return str(c)
    for c in cands:
        if Path(c).is_dir():
            return str(c)
    return str(cands[-1])


# sibling experiment directories (same layout inside the repo: experiments/<name>)
DEP_DIRS = {
    'rhythm-bezier-pll': _dir('theta_pll_bezier.py', EXP / 'rhythm-bezier-pll'),
    'speech-sep-light': _dir('interference.py', EXP / 'speech-sep-light'),
    'rank15-round10': _dir('vad_gate.py', EXP / 'rank15-round10'),
    'song-score-codec': _dir('codec_lib.py', EXP / 'song-score-codec'),
    'audio-tokens-v2': _dir('audio_tokens_v2.py', EXP / 'audio-tokens-v2',
                            ROOT / 'sdk-audio-tokens' / 'experiments' / 'audio-tokens-v2'),
    'real-human-stream-remix': _dir('remix_lib.py', EXP / 'real-human-stream-remix'),
}
for _d in DEP_DIRS.values():
    sys.path.insert(0, _d)
sys.path.insert(0, str(HERE))   # last insert -> first searched (this dir's ipc_core wins)

import theta_pll_bezier as TH          # noqa: E402
import interference as IF              # noqa: E402
import vad_gate as VG                  # noqa: E402
import audio_tokens_v2 as AT           # noqa: E402
import ipc_core as IC                  # noqa: E402
import codec_lib as CL                 # noqa: E402
import remix_lib as RL                 # noqa: E402

SR = 16000
HOP = 160
FRAME = 320
SEED = 20261229
DEV_SEEDS = (11, 12, 13)
TEST_SEEDS = (21, 22, 23)
KINDS = ('beat', 'tap_irregular', 'impulse', 'wind_gust')
KIND_LABEL = {'beat': 'percussive_135bpm', 'tap_irregular': 'tap_irregular',
              'impulse': 'click_impulse', 'wind_gust': 'wind_gust'}
SNRS = (0.0, 5.0, 10.0)
WL10, WR10 = 6, 2            # 60 ms look-back, 20 ms forward (10 ms frames), dev-fixed
# stage [3] vowel-like sustain: spectral energy ratio (0 new FFT; same 512/160 spectrum)
STAGE3_LOW_BAND = (1, 10)        # 31 .. 281 Hz  (kick / thud fundamental band)
STAGE3_FORMANT_BAND = (10, 109)  # 312 .. 3375 Hz (vowel formant band)
STAGE3_RATIO_THR = 1.0           # formant/low energy ratio, dev-fixed (dev_stage3_sweep.py)
STAGE3_ENERGY_DB = -45.0         # energetic sustain frame (same as the old [3] floor)
PLOS_INITIALS = (0, 3, 7, 15, 16, 17)      # ㄱ ㄷ ㅂ ㅋ ㅌ ㅍ
NONPLOS_INITIALS = (2, 5, 6, 9, 11, 12, 14, 18)  # ㄴ ㄹ ㅁ ㅅ ㅇ ㅈ ㅊ ㅎ
INITIAL_CHAR = {0: 'ㄱ', 3: 'ㄷ', 7: 'ㅂ', 15: 'ㅋ', 16: 'ㅌ', 17: 'ㅍ'}

# data panels (large local work caches; never committed).  Env overrides for another layout.
R8_BASE = os.environ.get('IPL_R8_BASE') or str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
RHYTHM_SAMPLES = (os.environ.get('IPL_RHYTHM_SAMPLES')
                  or str(EXP / 'rhythm-bezier-pll' / 'work' / 'rhythm_samples.sqlite'))
FLEURS_DB = (os.environ.get('IPL_FLEURS_DB')
             or str(EXP / 'real-human-smoke' / 'data' / 'real_human.sqlite'))
OUT_JSON = str(HERE / 'results-impulse-phase-lock.json')
PANEL_DB = str(HERE / 'work' / 'panel.sqlite')

VM = VG.load_model()


# ---------------------------------------------------------------------------
# data
# ---------------------------------------------------------------------------
def load_synth():
    """4 eSpeak sentences x {normal(ko), whisper(ko+whisper)} at 1x (rhythm cache)."""
    c = sqlite3.connect(RHYTHM_SAMPLES)
    out = {}
    for label, mode, pz in c.execute(
            "SELECT label, mode, pcm_z FROM samples WHERE kind='const_rate' AND speed='1'"):
        out[(label, 'normal' if mode == 'normal' else 'whisper')] = \
            np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.int16)
    c.close()
    sents = sorted({k[0] for k in out})
    # dev = first two alphabetically in the rhythm cache ('빠르게...', '안녕하세요...'); test = rest
    dev = sents[:2]
    split = {s: ('dev' if s in dev else 'test') for s in sents}
    return out, split


def load_fleurs(n_dev=6, n_test=14):
    c = sqlite3.connect(FLEURS_DB)
    rows = c.execute("SELECT clip_id, duration_s, pcm_z FROM clips "
                     "WHERE corpus='google/fleurs' AND lang='ko' "
                     "AND duration_s BETWEEN 5 AND 20 ORDER BY clip_id").fetchall()
    c.close()
    rng = np.random.RandomState(SEED)
    idx = np.sort(rng.choice(len(rows), n_dev + n_test, replace=False))
    out = []
    for j, i in enumerate(idx):
        cid, dur, pz = rows[i]
        out.append({'clip_id': int(cid), 'split': ('dev' if j < n_dev else 'test'),
                    'pcm': np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.int16)})
    return out


def load_plosive(n_dev=60, n_test=60):
    """plosive-initial syllables (+ non-plosive initial control) from r8_base (160 wpm)."""
    c = sqlite3.connect(R8_BASE)
    by_cp = {}
    for cp, mode, pz in c.execute("SELECT codepoint, mode, pcm_z FROM base WHERE speed=160"):
        by_cp.setdefault(cp, {})[mode] = np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.int16)
    c.close()
    rng = np.random.RandomState(SEED)
    out = []
    for group, inits in (('plosive', PLOS_INITIALS), ('nonplosive', NONPLOS_INITIALS)):
        cps = sorted(cp for cp in by_cp if (cp - 0xAC00) // 588 in inits)
        perm = rng.permutation(len(cps))
        sel = {'dev': [cps[i] for i in perm[:n_dev]], 'test': [cps[i] for i in perm[n_dev:n_dev + n_test]]}
        for split, labs in sel.items():
            for cp in labs:
                for mode in ('normal', 'whisper'):
                    out.append({'group': group, 'split': split, 'cp': int(cp),
                                'initial': (cp - 0xAC00) // 588, 'mode': mode,
                                'pcm': by_cp[cp][mode]})
    return out


# ---------------------------------------------------------------------------
# interference generators (reused) + ground-truth impact onsets (samples)
# ---------------------------------------------------------------------------
def beat_onsets(n):
    beat = SR * 60.0 / 135.0
    bar = int(round(4 * beat))
    out = []
    for b in range(n // bar + 2):
        base = int(round(b * bar))
        for i in range(4):
            out.append(('kick', base + int(round(i * beat))))
        for i in (1, 3):
            out.append(('snare', base + int(round(i * beat))))
        for k in range(8):
            out.append(('hihat', base + int(round(k * 0.5 * beat))))
    return [(k, p) for k, p in out if 0 <= p < n]


def energy_onsets(y, rel_db=30.0, abs_db=-55.0):
    F = len(y) // HOP
    fr = y[:F * HOP].reshape(F, HOP)
    db = 20 * np.log10(np.sqrt((fr * fr).mean(1)) + 1e-9)
    if db.size == 0:
        return []
    act = db > max(abs_db, db.max() - rel_db)
    out = []
    for i in range(F):
        if act[i] and (i == 0 or not act[i - 1]):
            out.append(i * HOP)
    return out


def impulse_onsets(y):
    idx = np.flatnonzero(np.abs(y) > 0.3)
    out = []
    last = -100
    for i in idx:
        if i - last > 5:
            out.append(int(i))
        last = i
    return out


def noise_track(kind, n, seed):
    """-> (float noise array, [(subkind, onset_sample), ...])"""
    if kind == 'beat':
        y = IF.make_percussive_135bpm(n, np.random.RandomState(seed)).astype(np.float64)
        return y, beat_onsets(n)
    if kind == 'tap_irregular':
        y = IF.make_tap_irregular(n, np.random.RandomState(seed)).astype(np.float64)
        return y, [('tap', p) for p in energy_onsets(y)]
    if kind == 'impulse':
        y = AT.make_noise('impulse', n, np.random.RandomState(seed)).astype(np.float64)
        return y, [('click', p) for p in impulse_onsets(y)]
    if kind == 'wind_gust':
        y = IF.make_wind_gust(n, np.random.RandomState(seed)).astype(np.float64)
        return y, []
    raise ValueError(kind)


def mix_with(pcm, kind, snr, seed):
    """mix speech int16 with interference at active-speech RMS SNR -> (mix int16, noise float, onsets)"""
    noise, ons = noise_track(kind, len(pcm), seed)
    mix, _, _ = IF.mix_snr(pcm, noise, float(snr))
    return IF.to_pcm(mix), noise, ons


# ---------------------------------------------------------------------------
# baseline stack (reused confirmed code)
# ---------------------------------------------------------------------------
def theta_boundaries(pcm_i16):
    x = pcm_i16.astype(np.float64) / 32768.0
    n = len(x) // FRAME
    fr = x[:n * FRAME].reshape(n, FRAME)
    rms = np.sqrt((fr * fr).mean(axis=1))
    zcr = (np.diff(np.signbit(fr).astype(np.int8), axis=1) != 0).sum(axis=1) / float(FRAME - 1)
    d = np.diff(fr, axis=1)
    hf = (d * d).mean(axis=1) / ((fr * fr).mean(axis=1) + 1e-12)
    det = TH.ThetaPLLBezier()
    out = [det.step(float(r), float(z), float(h)) for r, z, h in zip(rms, zcr, hf)]
    return [i - 1 for i, o in enumerate(out) if o[0]]


def vad_audio_gate(pcm_i16):
    x = pcm_i16.astype(np.float64) / 32768.0
    feat = VG.frame_features(x)
    mask, _, _ = VG.gate_frames(feat, VM)
    return VG.audio_gate(pcm_i16, VM, feat=feat, mask=mask)


def hints_of(bounds):
    h = RL.TempoHinter(w=3, ratio_thr=1.40, sustain=1)
    out = []
    prev = None
    for b in bounds:
        iv = (b - prev) if prev is not None else None
        r = h.on_boundary(b * 0.02, iv)
        if r is not None:
            out.append(b)
        prev = b
    return out


def baseline_of(pcm_i16):
    """Existing stack: VAD audio gate -> theta-PLL -> boundaries -> Delta-tempo hints.
    IPC / db10 are computed on the ORIGINAL (pre-VAD) audio: the impact track sees raw audio."""
    g = vad_audio_gate(pcm_i16)
    bounds = theta_boundaries(g)
    x = pcm_i16.astype(np.float64) / 32768.0
    ipc = IC.ipc_track(x)
    db10 = IC.frame_db10(x)
    T = len(ipc)
    if len(db10) < T:
        db10 = np.concatenate([db10, np.full(T - len(db10), -180.0)])
    db10 = db10[:T]
    return {'bounds': bounds, 'hints': hints_of(bounds), 'ipc': ipc, 'db10': db10}


def build_masks(base, tau, sus_db, fp_active=None):
    ipc = base['ipc']
    db10 = base['db10']
    T = len(ipc)
    A = ipc >= tau
    suff = np.zeros(T, dtype=bool)
    for t in range(T):
        lo = t + 4
        hi = min(T, t + 11)
        if lo < T and float(db10[lo:hi].max()) >= sus_db:
            suff[t] = True
    B = A & ~suff
    C = B.copy()
    if fp_active is not None:
        m = min(T, len(fp_active))
        C[:m] |= np.asarray(fp_active[:m], dtype=bool)
    return {'A': A, 'B': B, 'C': C}


def drop_bounds(bounds, mask, wl=WL10, wr=WR10):
    keep, drop = [], []
    T = len(mask)
    for b in bounds:
        t = 2 * b
        lo = max(0, t - wl)
        hi = min(T, t + wr + 1)
        if hi > lo and mask[lo:hi].any():
            drop.append(b)
        else:
            keep.append(b)
    return keep, drop


# ---------------------------------------------------------------------------
# 3-stage physical signature
# ---------------------------------------------------------------------------
def signature_tracks(x):
    """(db10, ipc, formant_ratio) from ONE 512/160 Hann spectrum (0 new FFT).

    db10          : 10 ms hop block RMS (dBFS), identical to ipc.frame_db10(x)
    ipc           : identical to ipc_core.ipc_track(x)
    formant_ratio : per frame  sum|S[k]|^2 (312..3375 Hz) / sum|S[k]|^2 (31..281 Hz)
    """
    x = np.asarray(x, dtype=np.float64)
    if len(x) < IC.N:
        x = np.concatenate([x, np.zeros(IC.N - len(x))])
    S = IC.spectrum10(x)
    T = len(S)
    P = S.real ** 2 + S.imag ** 2
    lo0, lo1 = STAGE3_LOW_BAND
    fo0, fo1 = STAGE3_FORMANT_BAND
    ratio = P[:, fo0:fo1].sum(axis=1) / (P[:, lo0:lo1].sum(axis=1) + 1e-12)
    db_spec = IC.frame_db_from_spec(S)
    ipc = np.zeros(T)
    for t in range(T):
        if db_spec[t] >= IC.DEF_FLOOR_DB:
            ipc[t] = IC.ipc_frame(S[t])
    db10 = IC.frame_db10(x)
    if len(db10) < T:
        db10 = np.concatenate([db10, np.full(T - len(db10), -180.0)])
    return db10[:T], ipc, ratio


def onset3(db10, ipc, ratio, t0, tau, ratio_thr=STAGE3_RATIO_THR):
    """[1] pre-onset closure/low prep (20-80 ms) -> [2] IPC-high onset ->
    [3] VOWEL-LIKE sustain (40-100 ms): any frame with db10 >= -45 dBFS and
        formant/low energy ratio >= ratio_thr.  s3_energy = old plain energy [3]."""
    n = len(db10)
    pre_lo, pre_hi = max(0, t0 - 8), max(0, t0 - 1)
    pre = float(db10[pre_lo:pre_hi].max()) if pre_hi > pre_lo else -180.0
    pk_lo, pk_hi = max(0, t0 - 3), min(n, t0 + 6)
    peak = float(db10[pk_lo:pk_hi].max()) if pk_hi > pk_lo else -180.0
    s1 = (pre <= -45.0) or (peak - pre >= 12.0)
    ipc_hi = ipc[max(0, t0 - 3):min(len(ipc), t0 + 6)]
    s2 = bool(ipc_hi.size and float(ipc_hi.max()) >= tau)
    su_lo, su_hi = t0 + 4, min(n, t0 + 11)
    s3_energy = bool(su_lo < n and float(db10[su_lo:su_hi].max()) >= STAGE3_ENERGY_DB)
    if su_lo < n and su_hi > su_lo:
        s3 = bool(np.any((db10[su_lo:su_hi] >= STAGE3_ENERGY_DB)
                         & (ratio[su_lo:su_hi] >= ratio_thr)))
    else:
        s3 = False
    # quiet gap length (10 ms frames) ending at onset
    gap = 0
    j = t0 - 1
    while j >= 0 and db10[j] < -45.0:
        gap += 1
        j -= 1
    return {'s1': bool(s1), 's2': bool(s2), 's3': s3, 'all3': bool(s1 and s2 and s3),
            's3_energy': s3_energy, 'all3_energy': bool(s1 and s2 and s3_energy),
            'pre_db': round(pre, 1), 'peak_db': round(peak, 1), 'gap_ms': gap * 10}


def agg_sig(st):
    """aggregate a list of onset3() results -> percentages (vowel [3] + old energy [3])."""
    def p(key):
        return round(100.0 * float(np.mean([s[key] for s in st])), 1) if st else None
    return {'n': len(st),
            's1_pct': p('s1'), 's2_pct': p('s2'),
            's3_pct': p('s3'), 'all3_pct': p('all3'),
            's3_energy_pct': p('s3_energy'), 'all3_energy_pct': p('all3_energy'),
            'median_gap_ms': round(float(np.median([s['gap_ms'] for s in st])), 0) if st else None}


# ---------------------------------------------------------------------------
# panel sqlite (PCM cache + pool ingest source)
# ---------------------------------------------------------------------------
def panel_conn():
    os.makedirs(os.path.dirname(PANEL_DB), exist_ok=True)
    c = sqlite3.connect(PANEL_DB, timeout=30)
    c.execute('PRAGMA journal_mode=WAL')
    c.execute('''CREATE TABLE IF NOT EXISTS items(
        item_id INTEGER PRIMARY KEY AUTOINCREMENT,
        group_name TEXT, split TEXT, tag TEXT, meta TEXT,
        pcm_z BLOB, pcm_sha256 TEXT, samples INTEGER)''')
    c.commit()
    return c


def store_item(conn, group, split, tag, meta, pcm_i16):
    import hashlib
    raw = np.asarray(pcm_i16, dtype='<i2').tobytes()
    conn.execute('INSERT INTO items(group_name,split,tag,meta,pcm_z,pcm_sha256,samples) VALUES (?,?,?,?,?,?,?)',
                 (group, split, tag, json.dumps(meta, ensure_ascii=False),
                  zlib.compress(raw, 6), hashlib.sha256(raw).hexdigest(), len(pcm_i16)))


# ---------------------------------------------------------------------------
# main benchmark
# ---------------------------------------------------------------------------
def aggregate_removal(rows, sfx=''):
    """rows: list of dicts with keys ghosts/true counts and per-condition dropped counts."""
    out = {}
    for cnd in ('A', 'B', 'C'):
        g = sum(r['ghosts' + sfx] for r in rows)
        gd = sum(r['drop_ghost' + sfx + '_' + cnd] for r in rows)
        t = sum(r['true' + sfx] for r in rows)
        td = sum(r['drop_true' + sfx + '_' + cnd] for r in rows)
        out[cnd] = {'ghosts': g, 'ghost_removed': gd,
                    'ghost_removal_pct': round(100.0 * gd / g, 1) if g else None,
                    'true': t, 'true_dropped': td,
                    'true_loss_pct': round(100.0 * td / t, 1) if t else None}
    return out


def agg_hints(rows, key_prefix=''):
    out = {'baseline': sum(r['hints'] for r in rows)}
    for cnd in ('A', 'B', 'C'):
        out[cnd] = sum(r['hints_' + cnd] for r in rows)
    b = out['baseline']
    out['removed_pct'] = {c: (round(100.0 * (1 - out[c] / b), 1) if b else None) for c in ('A', 'B', 'C')}
    return out


def main():
    t_all = time.time()
    print('loading panel ...', flush=True)
    synth, synth_split = load_synth()
    fleurs = load_fleurs()
    plos = load_plosive()
    conn = panel_conn()
    conn.execute('DELETE FROM items')
    conn.commit()

    # ---------------- dev sweep: tau, sustain_db ----------------
    # dev impact events: dev interference-only clips (5 s, 3 seeds, 3 kinds with onsets)
    dev_interf = []
    for kind in ('beat', 'tap_irregular', 'impulse'):
        for sd in DEV_SEEDS:
            noise, ons = noise_track(kind, SR * 5, sd)
            pcm = IF.to_pcm(noise / (np.abs(noise).max() + 1e-9) * 0.3)
            dev_interf.append({'kind': kind, 'seed': sd, 'pcm': pcm, 'onsets': ons})

    # dev plosive syllable analyses (IPC + db10 precomputed)
    dev_plos = [p for p in plos if p['split'] == 'dev' and p['group'] == 'plosive']
    dev_specech = []
    for p in dev_plos:
        x = p['pcm'].astype(np.float64) / 32768.0
        db10 = IC.frame_db10(x)
        ipc = IC.ipc_track(x)
        act = np.flatnonzero(db10 > max(-55.0, db10.max() - 30.0))
        if act.size == 0:
            continue
        t0 = int(act[0])
        dev_specech.append({'mode': p['mode'], 'cp': p['cp'], 'initial': p['initial'],
                            't0': t0, 'db10': db10, 'ipc': ipc})

    # dev clean speech (synth dev + fleurs dev) for frame-level false-mask rate
    dev_clean = []
    for (label, mode), pcm in synth.items():
        if synth_split[label] == 'dev':
            dev_clean.append(pcm)
    for f in fleurs:
        if f['split'] == 'dev':
            dev_clean.append(f['pcm'])

    dev_clean_ipc = []
    for pcm in dev_clean:
        x = pcm.astype(np.float64) / 32768.0
        db10 = IC.frame_db10(x)
        ipc = IC.ipc_track(x)
        T = len(ipc)
        db10 = db10[:T] if len(db10) >= T else np.concatenate([db10, np.full(T - len(db10), -180.0)])
        dev_clean_ipc.append((ipc, db10))

    # dev impact onset frames
    dev_imp_events = []
    for it in dev_interf:
        x = it['pcm'].astype(np.float64) / 32768.0
        ipc = IC.ipc_track(x)
        db10 = IC.frame_db10(x)
        T = len(ipc)
        db10 = db10[:T] if len(db10) >= T else np.concatenate([db10, np.full(T - len(db10), -180.0)])
        for sub, s in it['onsets']:
            t0 = int(s // HOP)
            if t0 + 12 < T:
                dev_imp_events.append({'kind': it['kind'], 'sub': sub, 't0': t0, 'ipc': ipc, 'db10': db10})

    def seg_masked(mask, t0):
        lo = max(0, t0 - 3)
        hi = min(len(mask), t0 + 6)
        return bool(mask[lo:hi].any())

    taus = [0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95]
    dev_sweep_tau = {}
    for tau in taus:
        hit = sum(1 for e in dev_imp_events if seg_masked(e['ipc'] >= tau, e['t0']))
        hit_n = len(dev_imp_events)
        pres = sum(1 for e in dev_specech if not seg_masked(e['ipc'] >= tau, e['t0']))
        pres_n = len(dev_specech)
        fpr_frames = 0
        frames_n = 0
        for ipc, db10 in dev_clean_ipc:
            act = db10 > -45.0
            frames_n += int(act.sum())
            fpr_frames += int(((ipc >= tau) & act).sum())
        tpr = hit / hit_n if hit_n else 0.0
        fpr = fpr_frames / frames_n if frames_n else 0.0
        dev_sweep_tau[str(tau)] = {
            'impact_hit_rate': round(tpr, 3), 'impact_events': hit_n,
            'plosive_preservation_A': round(pres / pres_n, 3) if pres_n else None,
            'clean_speech_frame_mask_rate': round(fpr, 4),
            'youden_J': round(tpr - fpr, 3),
        }

    # pick tau = max Youden J on dev
    best_tau = max(taus, key=lambda t: dev_sweep_tau[str(t)]['youden_J'])
    print('chosen tau (dev Youden J):', best_tau, dev_sweep_tau[str(best_tau)], flush=True)

    # sustain threshold sweep for B at chosen tau
    sus_grid = [-55.0, -50.0, -45.0, -40.0, -35.0]
    dev_sweep_sus = {}
    for sus in sus_grid:
        hit = 0
        for e in dev_imp_events:
            m = build_masks(e, best_tau, sus)['B']
            hit += seg_masked(m, e['t0'])
        pres = 0
        for e in dev_specech:
            m = build_masks(e, best_tau, sus)['B']
            pres += (not seg_masked(m, e['t0']))
        fpr_frames = 0
        frames_n = 0
        for ipc, db10 in dev_clean_ipc:
            m = build_masks({'ipc': ipc, 'db10': db10}, best_tau, sus)['B']
            act = db10 > -45.0
            frames_n += int(act.sum())
            fpr_frames += int((m & act).sum())
        tpr = hit / len(dev_imp_events) if dev_imp_events else 0.0
        fpr = fpr_frames / frames_n if frames_n else 0.0
        dev_sweep_sus[str(sus)] = {
            'impact_hit_rate_B': round(tpr, 3),
            'plosive_preservation_B': round(pres / len(dev_specech), 3) if dev_specech else None,
            'clean_speech_frame_mask_rate': round(fpr, 4),
            'youden_J': round(tpr - fpr, 3),
        }
    best_sus = max(sus_grid, key=lambda s: dev_sweep_sus[str(s)]['youden_J'])
    print('chosen sustain_db (dev Youden J):', best_sus, dev_sweep_sus[str(best_sus)], flush=True)
    tau, sus_db = best_tau, best_sus

    results = {
        'schema': 'impulse-phase-lock-v2',
        'timestamp': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
        'scope': ('host CPython 3.12 / numpy 2.5.4; synthetic TTS (eSpeak-WASM) + CC-BY-4.0 FLEURS ko_kr '
                  'real human speech + synthetic interferences; no phone timing, no LLM'),
        'config': {'ipc_D': IC.DEF_D, 'ipc_rel': IC.DEF_REL, 'ipc_min_pairs': IC.DEF_MIN_PAIRS,
                   'ipc_floor_db': IC.DEF_FLOOR_DB, 'tau': tau, 'sustain_db': sus_db,
                   'window_lookback_ms': WL10 * 10, 'window_forward_ms': WR10 * 10,
                   'dev_seeds': list(DEV_SEEDS), 'test_seeds': list(TEST_SEEDS),
                   'snrs': list(SNRS), 'tau_sweep_dev': dev_sweep_tau, 'sustain_sweep_dev': dev_sweep_sus,
                   'stage3_vowel_ratio_thr': STAGE3_RATIO_THR,
                   'stage3_low_band_hz': [STAGE3_LOW_BAND[0] * SR / IC.N, (STAGE3_LOW_BAND[1] - 1) * SR / IC.N],
                   'stage3_formant_band_hz': [STAGE3_FORMANT_BAND[0] * SR / IC.N,
                                              (STAGE3_FORMANT_BAND[1] - 1) * SR / IC.N],
                   'stage3_energy_db': STAGE3_ENERGY_DB,
                   'stage3_sustain_window_ms': [40, 100],
                   'stage3_thr_fixed_on': 'dev only (dev_stage3_sweep.py: rho grid 0..2, any/maxdb rules; '
                                          'Youden-style gap = plosive all3 - mix impact all3)'},
        'panel_sizes': {}, 'dev': {}, 'test': {}, 'signature': {}, 'latency': {},
    }

    # helper: process one pcm with conditions given fp_active (or None)
    def analyse_item(pcm, need_fp=True):
        base = baseline_of(pcm)
        fp_act = None
        if need_fp:
            x = pcm.astype(np.float64) / 32768.0
            fp = CL.beat_fingerprint(x)
            fp_act = fp['active']
        masks = build_masks(base, tau, sus_db, fp_act)
        return base, masks, fp_act

    # ---------------- interference-only panel ----------------
    def run_interference(split, seeds):
        out = {}
        for kind in KINDS:
            rows = []
            for sd in seeds:
                noise, ons = noise_track(kind, SR * 5, sd)
                pcm = IF.to_pcm(noise / (np.abs(noise).max() + 1e-9) * 0.3)
                base, masks, fp_act = analyse_item(pcm)
                rec = {'seed': sd, 'bounds': len(base['bounds']), 'hints': len(base['hints'])}
                for cnd in ('A', 'B', 'C'):
                    keep, drop = drop_bounds(base['bounds'], masks[cnd])
                    rec['kept_' + cnd] = len(keep)
                    rec['dropped_' + cnd] = len(drop)
                    rec['hints_' + cnd] = len(hints_of(keep))
                rec['fp_active_frames'] = int(np.sum(fp_act)) if fp_act is not None else None
                rows.append(rec)
                store_item(conn, 'interference', split, kind,
                           {'seed': sd, 'kind': kind}, pcm)
            out[kind] = {
                'n_clips': len(rows),
                'baseline_ghost_boundaries': sum(r['bounds'] for r in rows),
                'baseline_hints': sum(r['hints'] for r in rows),
                'for_A': {'remaining_bounds': sum(r['kept_A'] for r in rows),
                          'removed_bounds': sum(r['dropped_A'] for r in rows),
                          'remaining_hints': sum(r['hints_A'] for r in rows)},
                'for_B': {'remaining_bounds': sum(r['kept_B'] for r in rows),
                          'removed_bounds': sum(r['dropped_B'] for r in rows),
                          'remaining_hints': sum(r['hints_B'] for r in rows)},
                'for_C': {'remaining_bounds': sum(r['kept_C'] for r in rows),
                          'removed_bounds': sum(r['dropped_C'] for r in rows),
                          'remaining_hints': sum(r['hints_C'] for r in rows)},
                'per_clip': rows,
            }
        return out

    print('dev interference ...', flush=True)
    results['dev']['interference'] = run_interference('dev', DEV_SEEDS)
    print('test interference ...', flush=True)
    results['test']['interference'] = run_interference('test', TEST_SEEDS)

    # ---------------- sentence mixes: synthetic + real-human ----------------
    def run_mixes(items, split, label):
        # items: list of {'key', 'pcm', 'meta'}
        agg = {'by_kind': {}, 'by_snr': {}, 'all': None, 'clean': None}
        all_rows = []
        clean_rows = []
        # clean analyses (baseline + masks) per clip
        for it in items:
            pcm0 = it['pcm']
            base0, masks0, fp0 = analyse_item(pcm0)
            c_bounds = base0['bounds']
            c_hints = base0['hints']
            crec = {'key': it['key'], 'bounds': len(c_bounds), 'hints': len(c_hints)}
            for cnd in ('A', 'B', 'C'):
                keep, drop = drop_bounds(c_bounds, masks0[cnd])
                crec['kept_' + cnd] = len(keep)
                crec['dropped_' + cnd] = len(drop)
                crec['hints_' + cnd] = len(hints_of(keep))
            clean_rows.append(crec)
            store_item(conn, label + '_clean', split, it['key'], it.get('meta', {}), pcm0)
            # mixes
            for ki, kind in enumerate(KINDS):
                for si, snr in enumerate(SNRS):
                    seed = SEED + (0 if split == 'dev' else 50000) + ki * 1000 + si * 100 + it['idx']
                    mixp, noise, ons = mix_with(pcm0, kind, snr, seed)
                    base, masks, fp_act = analyse_item(mixp)
                    bounds = base['bounds']
                    ghost = [b for b in bounds if all(abs(b - cb) > 2 for cb in c_bounds)]
                    true = [b for b in bounds if any(abs(b - cb) <= 2 for cb in c_bounds)]
                    ghost4 = [b for b in bounds if all(abs(b - cb) > 4 for cb in c_bounds)]
                    true4 = [b for b in bounds if any(abs(b - cb) <= 4 for cb in c_bounds)]
                    rec = {'key': it['key'], 'kind': kind, 'snr': snr, 'seed': seed,
                           'bounds': len(bounds), 'ghosts': len(ghost), 'true': len(true),
                           'ghosts4': len(ghost4), 'true4': len(true4),
                           'fp_active_frac': round(float(np.mean(fp_act)), 3) if fp_act is not None and len(fp_act) else None,
                           'hints': len(base['hints'])}
                    for cnd in ('A', 'B', 'C'):
                        keep, drop = drop_bounds(bounds, masks[cnd])
                        rec['drop_ghost_' + cnd] = sum(1 for b in drop if b in set(ghost))
                        rec['drop_true_' + cnd] = sum(1 for b in drop if b in set(true))
                        rec['drop_ghost4_' + cnd] = sum(1 for b in drop if b in set(ghost4))
                        rec['drop_true4_' + cnd] = sum(1 for b in drop if b in set(true4))
                        rec['hints_' + cnd] = len(hints_of(keep))
                    # extra hints = hints not matched to a clean hint (+-0.3 s)
                    ch = [h * 0.02 for h in c_hints]
                    rec['extra_hints'] = sum(1 for h in base['hints']
                                             if all(abs(h * 0.02 - x) > 0.3 for x in ch))
                    all_rows.append(rec)
                    store_item(conn, label + '_mix', split, f'{it["key"]}|{kind}|{snr:g}',
                               {'key': it['key'], 'kind': kind, 'snr': snr}, mixp)
        agg['all'] = {'removal': aggregate_removal(all_rows), 'removal_tol4': aggregate_removal(all_rows, '4'),
                      'hints': agg_hints(all_rows),
                      'fp_active_frac_mean': round(float(np.mean([r['fp_active_frac'] for r in all_rows
                                                                  if r['fp_active_frac'] is not None])), 3),
                      'n_mixes': len(all_rows),
                      'full_ghost_clips': round(float(np.mean([r['ghosts'] > 0 for r in all_rows])), 3)}
        agg['clean'] = {'n_clips': len(clean_rows),
                        'bounds': sum(r['bounds'] for r in clean_rows),
                        'dropped': {c: sum(r['dropped_' + c] for r in clean_rows) for c in ('A', 'B', 'C')},
                        'bound_loss_pct': {c: (round(100.0 * sum(r['dropped_' + c] for r in clean_rows) /
                                                         max(1, sum(r['bounds'] for r in clean_rows)), 1))
                                           for c in ('A', 'B', 'C')},
                        'hints_baseline': sum(r['hints'] for r in clean_rows),
                        'hints': {c: sum(r['hints_' + c] for r in clean_rows) for c in ('A', 'B', 'C')}}
        for kind in KINDS:
            sub = [r for r in all_rows if r['kind'] == kind]
            agg['by_kind'][kind] = {'removal': aggregate_removal(sub), 'removal_tol4': aggregate_removal(sub, '4'),
                                    'hints': agg_hints(sub), 'n_mixes': len(sub),
                                    'fp_active_frac_mean': round(float(np.mean([r['fp_active_frac'] for r in sub
                                                                              if r['fp_active_frac'] is not None])), 3)}
        for snr in SNRS:
            sub = [r for r in all_rows if r['snr'] == snr]
            agg['by_snr'][str(snr)] = {'removal': aggregate_removal(sub), 'removal_tol4': aggregate_removal(sub, '4'),
                                        'hints': agg_hints(sub), 'n_mixes': len(sub)}
        return agg

    # synthetic sentence clips (dev + test)
    synth_items = {'dev': [], 'test': []}
    for i, ((label, mode), pcm) in enumerate(sorted(synth.items())):
        sp = synth_split[label]
        synth_items[sp].append({'key': f'{label[:6]}|{mode}', 'pcm': pcm, 'idx': len(synth_items[sp]),
                                'meta': {'label': label, 'mode': mode}})
    print('dev synth mixes ...', flush=True)
    results['dev']['synth_mix'] = run_mixes(synth_items['dev'], 'dev', 'synth')
    print('test synth mixes ...', flush=True)
    results['test']['synth_mix'] = run_mixes(synth_items['test'], 'test', 'synth')

    fleurs_items = {'dev': [], 'test': []}
    for f in fleurs:
        fleurs_items[f['split']].append({'key': f'fleurs:{f["clip_id"]}', 'pcm': f['pcm'],
                                         'idx': len(fleurs_items[f['split']]),
                                         'meta': {'clip_id': f['clip_id']}})
    print('dev fleurs mixes ...', flush=True)
    results['dev']['real_mix'] = run_mixes(fleurs_items['dev'], 'dev', 'real')
    print('test fleurs mixes ...', flush=True)
    results['test']['real_mix'] = run_mixes(fleurs_items['test'], 'test', 'real')

    # ---------------- plosive syllable preservation ----------------
    def run_plosive(split):
        out = {}
        for group in ('plosive', 'nonplosive'):
            for mode in ('normal', 'whisper'):
                rows = []
                for p in plos:
                    if p['split'] != split or p['group'] != group or p['mode'] != mode:
                        continue
                    x = p['pcm'].astype(np.float64) / 32768.0
                    db10 = IC.frame_db10(x)
                    ipc = IC.ipc_track(x)
                    act = np.flatnonzero(db10 > max(-55.0, db10.max() - 30.0))
                    if act.size == 0:
                        continue
                    t0 = int(act[0])
                    T = len(ipc)
                    db10a = db10[:T] if len(db10) >= T else np.concatenate([db10, np.full(T - len(db10), -180.0)])
                    base = {'ipc': ipc, 'db10': db10a[:T], 'bounds': [], 'hints': []}
                    fp = CL.beat_fingerprint(x)
                    masks = build_masks(base, tau, sus_db, fp['active'])
                    rec = {'cp': p['cp'], 'initial': p['initial'], 't0': t0}
                    for cnd in ('A', 'B', 'C'):
                        rec['masked_' + cnd] = seg_masked(masks[cnd], t0)
                    # IPC value at onset (diagnostic)
                    rec['ipc_onset'] = round(float(ipc[max(0, t0 - 3):min(T, t0 + 6)].max()), 3)
                    rows.append(rec)
                    store_item(conn, 'plosive_' + group, split, f'{p["cp"]}|{mode}',
                               {'cp': p['cp'], 'mode': mode, 'group': group}, p['pcm'])
                n = len(rows)
                out[f'{group}_{mode}'] = {
                    'n': n,
                    'preserved_pct': {c: (round(100.0 * sum(1 for r in rows if not r['masked_' + c]) / n, 1)
                                          if n else None) for c in ('A', 'B', 'C')},
                    'masked_pct': {c: (round(100.0 * sum(1 for r in rows if r['masked_' + c]) / n, 1)
                                       if n else None) for c in ('A', 'B', 'C')},
                    'ipc_onset_median': round(float(np.median([r['ipc_onset'] for r in rows])), 3) if n else None,
                }
        return out

    print('dev plosive ...', flush=True)
    results['dev']['plosive'] = run_plosive('dev')
    print('test plosive ...', flush=True)
    results['test']['plosive'] = run_plosive('test')

    # ---------------- clean frame false-mask rate (test) ----------------
    def clean_frame_rate(split):
        pcms = [pcm for (label, mode), pcm in synth.items() if synth_split[label] == split]
        pcms += [f['pcm'] for f in fleurs if f['split'] == split]
        n_frames = 0
        masked = {'A': 0, 'B': 0, 'C': 0}
        for pcm in pcms:
            x = pcm.astype(np.float64) / 32768.0
            db10 = IC.frame_db10(x)
            ipc = IC.ipc_track(x)
            T = len(ipc)
            d = db10[:T] if len(db10) >= T else np.concatenate([db10, np.full(T - len(db10), -180.0)])
            base = {'ipc': ipc, 'db10': d[:T]}
            fp = CL.beat_fingerprint(x)['active']
            masks = build_masks(base, tau, sus_db, fp)
            act = d[:T] > -45.0
            n_frames += int(act.sum())
            for c in ('A', 'B', 'C'):
                masked[c] += int((masks[c] & act).sum())
        return {'active_frames': n_frames,
                'masked_pct': {c: round(100.0 * masked[c] / max(1, n_frames), 2) for c in ('A', 'B', 'C')}}

    results['test']['clean_frames'] = clean_frame_rate('test')
    results['dev']['clean_frames'] = clean_frame_rate('dev')

    # ---------------- 3-stage physical signature (steering update) ----------------
    # [3] strengthened: vowel-like sustain (formant/low energy ratio, 0 new FFT).
    # Both the strengthened [3] and the old energy [3] are reported.
    sig = {'stage3_rule': {'vowel': 'any frame in [t0+40ms, t0+100ms] with db10 >= -45 dBFS '
                                    'and formant(312-3375 Hz)/low(31-281 Hz) energy ratio >= '
                                    f'{STAGE3_RATIO_THR}',
                           'energy_legacy': 'max db10[t0+40ms..t0+100ms] >= -45 dBFS'}}
    # plosive syllables (test, isolated): onset t0 = first active 10 ms frame
    for mode in ('normal', 'whisper'):
        st = []
        for p in plos:
            if p['split'] != 'test' or p['group'] != 'plosive' or p['mode'] != mode:
                continue
            x = p['pcm'].astype(np.float64) / 32768.0
            db10, ipc, ratio = signature_tracks(x)
            act = np.flatnonzero(db10 > max(-55.0, db10.max() - 30.0))
            if act.size == 0:
                continue
            t0 = int(act[0])
            st.append(onset3(db10, ipc, ratio, t0, tau))
        sig[f'plosive_{mode}'] = agg_sig(st)
    # impacts: isolated test interference clips and the same onsets inside mixes (test synth + fleurs)
    imp_iso = {}
    for kind in ('beat', 'tap_irregular', 'impulse'):
        st = []
        for sd in TEST_SEEDS:
            noise, ons = noise_track(kind, SR * 5, sd)
            pcm = IF.to_pcm(noise / (np.abs(noise).max() + 1e-9) * 0.3)
            x = pcm.astype(np.float64) / 32768.0
            db10, ipc, ratio = signature_tracks(x)
            T = len(ipc)
            for sub, s in ons:
                t0 = int(s // HOP)
                if t0 + 12 < T:
                    r = onset3(db10, ipc, ratio, t0, tau)
                    r['sub'] = sub
                    st.append(r)
        agg = agg_sig(st)
        if kind == 'beat':
            agg['by_sub'] = {sub: agg_sig([r for r in st if r['sub'] == sub])
                             for sub in sorted({r['sub'] for r in st})}
        imp_iso[kind] = agg
    sig['impact_isolated'] = imp_iso

    # impacts in mixed context: test fleurs clips mixed with beat/tap/impulse at 0 dB (10 mixes each)
    imp_mix = {}
    for kind in ('beat', 'tap_irregular', 'impulse'):
        st = []
        for it in fleurs_items['test'][:6]:
            pcm0 = it['pcm']
            mixp, noise, ons = mix_with(pcm0, kind, 0.0, SEED + 70000 + len(st))
            x = mixp.astype(np.float64) / 32768.0
            db10, ipc, ratio = signature_tracks(x)
            T = len(ipc)
            for sub, s in ons:
                t0 = int(s // HOP)
                if t0 + 12 < T:
                    r = onset3(db10, ipc, ratio, t0, tau)
                    r['sub'] = sub
                    st.append(r)
        agg = agg_sig(st)
        if kind == 'beat':
            agg['by_sub'] = {sub: agg_sig([r for r in st if r['sub'] == sub])
                             for sub in sorted({r['sub'] for r in st})}
        imp_mix[kind] = agg
    sig['impact_in_mix_0dB'] = imp_mix
    results['signature'] = sig

    # ---------------- latency (host CPython) ----------------
    lat = {}
    c = sqlite3.connect(FLEURS_DB)
    pz = c.execute("SELECT pcm_z FROM clips WHERE clip_id=1").fetchone()[0]
    c.close()
    x = np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.float64) / 32768.0
    S = IC.spectrum10(x)
    db = IC.frame_db_from_spec(S)
    T = len(S)
    # warmup
    for i in range(min(100, T)):
        IC.ipc_frame(S[i])
    runs = []
    for rep in range(7):
        t0 = time.perf_counter()
        for i in range(T):
            IC.ipc_frame(S[i])
        runs.append((time.perf_counter() - t0) / T * 1e6)
    np_us = float(min(runs))
    runs = []
    for rep in range(3):
        t0 = time.perf_counter()
        for i in range(T):
            IC.ipc_scalar(S[i])
        runs.append((time.perf_counter() - t0) / T * 1e6)
    sc_us = float(min(runs))
    runs = []
    for rep in range(7):
        t0 = time.perf_counter()
        S2 = IC.spectrum10(x)
        runs.append((time.perf_counter() - t0) / T * 1e6)
    fft_us = float(min(runs))
    lat = {'frames': int(T), 'ipc_numpy_us_per_10ms_frame': round(np_us, 2),
           'ipc_scalar_purepython_us_per_frame': round(sc_us, 1),
           'stft_512_160_rfft_us_per_frame': round(fft_us, 2),
           'note': ('incremental cost given the existing Rank15 512/160 spectrum (no new FFT); '
                    'host CPython 3.12; pure-Python scalar loop is not the Kotlin/ART speed; '
                    'no phone measurement')}
    # end-to-end ipc_track including STFT
    runs = []
    for rep in range(5):
        t0 = time.perf_counter()
        IC.ipc_track(x)
        runs.append((time.perf_counter() - t0) / T * 1e6)
    lat['ipc_track_with_stft_us_per_frame'] = round(float(min(runs)), 2)
    results['latency'] = lat

    # panel sizes
    results['panel_sizes'] = {
        'synth_clean': len(synth), 'fleurs_clips': len(fleurs),
        'plosive_syllables': len(plos),
        'test_interference_clips': 4 * len(TEST_SEEDS),
        'test_synth_mixes': len(synth_items['test']) * len(KINDS) * len(SNRS),
        'test_fleurs_mixes': len(fleurs_items['test']) * len(KINDS) * len(SNRS),
    }

    conn.commit()
    conn.close()
    with open(OUT_JSON, 'w') as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
    print('wrote', OUT_JSON, 'elapsed', round(time.time() - t_all, 1), 's', flush=True)
    print(json.dumps(results['test']['plosive'], ensure_ascii=False))
    return results


if __name__ == '__main__':
    main()
