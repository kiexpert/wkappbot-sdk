#!/usr/bin/env python3
"""Round-10 axis 2 — 3-class mode gate (normal / whisper / noise).

Token-level features from vocoder_feats.token_features on:
  * speech tokens: 3,256 WK15OBS2+CAN2 labels, normal & whisper.
      train split: 70% of labels (base 160 wpm + gen2 120/200 wpm)  -> 2,256 labels
      test  split: 30% of labels (base + gen2), reported separately
      (split by label codepoint; whisper realisations are non-deterministic)
  * noise tokens (noise-only clips):
      - 135 round-9 stress interference clips (noise_z: percussive / tap / wind x 3 SNR)
      - generated: percussive_135bpm / tap_irregular / wind_gust (40 seeds each,
        length 0.6-1.6 s, peak level scaled to one of 3 RMS levels) + white and
        pink gaussian noise (20 each)  -> all scaled to {-30,-24,-18} dBFS RMS
      split 70/30 by clip index.
Classifier: multinomial logistic regression (numpy, balanced class weights),
  Gate A : LPF + R0  -> [lpf_median, log10(G_median), R0_mean]  (3)
  Gate A2: LPF + R0  -> [lpf_median, R0_mean]                     (2)
  Gate B : bc[1..6]                                               (6)
  Gate C : bc[1..6] + LPF + R0                                    (9)
Metrics: accuracy, macro-F1, one-vs-rest ROC AUC, confusion matrix.
Supplementary: noisy speech (test labels mixed with noise at 10 dB / 0 dB) ->
  which class does the gate predict?  (robustness under noise)

Writes results-axis2-gate.json, work/gate_noise_feats.npz.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round10/work/voc_feat_base.npz', 'speech-sep-light/work/stress.sqlite', 'rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import pathlib
import sqlite3
import sys
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(EXP / 'speech-sep-light'))
sys.path.insert(0, str(EXP / 'rank15-expansion'))
import vocoder_feats as VF  # noqa: E402
import vad_gate as VG  # noqa: E402
import interference as IF  # noqa: E402

SEED = 20261228
STRESS = str(EXP / 'speech-sep-light' / 'work' / 'stress.sqlite')
CLASSES = ('normal', 'whisper', 'noise')


def gen_noise_clips():
    """Deterministic extra noise-only clips -> list of (kind, pcm_i16)."""
    rng = np.random.RandomState(SEED + 77)
    out = []
    for ki, kind in enumerate(IF.INTERFERENCES):
        for s in range(40):
            L = int(rng.uniform(0.6, 1.6) * 16000)
            y = IF.make_interference(kind, L, SEED + 5000 + ki * 1000 + s)
            rms_t = 10 ** (rng.choice([-30.0, -24.0, -18.0]) / 20.0)
            y = y / (np.sqrt(np.mean(y ** 2)) + 1e-12) * rms_t
            out.append((kind, IF.to_pcm(np.clip(y, -0.999, 0.999))))
    for kind in ('white', 'pink'):
        for s in range(20):
            L = int(rng.uniform(0.6, 1.6) * 16000)
            w = rng.normal(0.0, 1.0, L)
            if kind == 'pink':
                X = np.fft.rfft(w)
                f = np.fft.rfftfreq(L, 1 / 16000.0)
                X = X / np.sqrt(np.maximum(f, 20.0))
                w = np.fft.irfft(X, n=L)
            rms_t = 10 ** (rng.choice([-30.0, -24.0, -18.0]) / 20.0)
            w = w / (np.sqrt(np.mean(w ** 2)) + 1e-12) * rms_t
            out.append((kind, IF.to_pcm(np.clip(w, -0.999, 0.999))))
    # syllable-length clips: 3 interference kinds x 3 SNR (0/5/10 dB) x 60 lengths
    rng3 = np.random.RandomState(SEED + 78)
    for i in range(60):
        L = int(rng3.uniform(0.8, 1.6) * 16000)
        rms_sp = 10 ** (rng3.uniform(-30.0, -18.0) / 20.0)
        for ki, kind in enumerate(IF.INTERFERENCES):
            y0 = IF.make_interference(kind, L, SEED + 7000 + i * 10 + ki)
            for snr in (0.0, 5.0, 10.0):
                scale = rms_sp / 10 ** (snr / 20.0) / (np.sqrt(np.mean(y0 ** 2)) + 1e-12)
                out.append((kind, IF.to_pcm(np.clip(y0 * scale, -0.999, 0.999))))
    return out


def noise_features():
    cache = WORK / 'gate_noise_feats.npz'
    if cache.exists():
        z = np.load(cache, allow_pickle=True)
        return z['feat'], list(z['kind']), list(z['src'])
    feats, kinds, srcs = [], [], []
    conn = sqlite3.connect(STRESS)
    for (nz,) in conn.execute('SELECT noise_z FROM mixes ORDER BY mix_id'):
        pcm = np.frombuffer(zlib.decompress(nz), dtype='<i2')
        feats.append(VF.pack(VF.token_features(pcm)))
        kinds.append('stress')
        srcs.append('stress')
    conn.close()
    for kind, pcm in gen_noise_clips():
        feats.append(VF.pack(VF.token_features(pcm)))
        kinds.append(kind)
        srcs.append('gen')
    feat = np.array(feats, dtype=np.float32)
    np.savez_compressed(cache, feat=feat, kind=np.array(kinds), src=np.array(srcs))
    return feat, kinds, srcs


def softmax(z):
    z = z - z.max(axis=1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(axis=1, keepdims=True)


def fit_logreg(X, y, n_cls, iters=500, lr=0.8, l2=1e-3):
    mu = X.mean(0)
    sd = X.std(0) + 1e-9
    Z = (X - mu) / sd
    n, d = Z.shape
    W = np.zeros((d, n_cls))
    b = np.zeros(n_cls)
    cnt = np.bincount(y, minlength=n_cls).astype(np.float64)
    sw = (n / (n_cls * np.maximum(cnt, 1.0)))[y]
    Y = np.zeros((n, n_cls))
    Y[np.arange(n), y] = 1.0
    for _ in range(iters):
        P = softmax(Z @ W + b)
        G = (P - Y) * sw[:, None] / n
        W -= lr * (Z.T @ G + l2 * W)
        b -= lr * G.sum(0)
    return {'mu': mu, 'sd': sd, 'W': W, 'b': b}


def predict(model, X):
    Z = (X - model['mu']) / model['sd']
    P = softmax(Z @ model['W'] + model['b'])
    return P.argmax(1), P


def auc_ovr(y_bin, score):
    order = np.argsort(score)
    ranks = np.empty(len(score), dtype=np.float64)
    ranks[order] = np.arange(1, len(score) + 1)
    # average ties
    npos = float(y_bin.sum())
    nneg = float(len(y_bin) - npos)
    if npos == 0 or nneg == 0:
        return float('nan')
    return float((ranks[y_bin == 1].sum() - npos * (npos + 1) / 2) / (npos * nneg))


def metrics(y, pred, P=None):
    n = len(y)
    acc = float((pred == y).mean())
    f1s = []
    cm = np.zeros((3, 3), dtype=int)
    for t, p in zip(y, pred):
        cm[t, p] += 1
    for c in range(3):
        tp = int(((pred == c) & (y == c)).sum())
        fp = int(((pred == c) & (y != c)).sum())
        fn = int(((pred != c) & (y == c)).sum())
        f1s.append(2 * tp / max(1, 2 * tp + fp + fn))
    out = {'n': int(n), 'acc': round(acc, 4), 'macro_f1': round(float(np.mean(f1s)), 4),
           'f1_per_class': {CLASSES[c]: round(float(f1s[c]), 4) for c in range(3)},
           'confusion': cm.tolist()}
    if P is not None:
        out['roc_auc_ovr'] = {CLASSES[c]: round(auc_ovr((y == c).astype(int), P[:, c]), 4)
                              for c in range(3)}
        out['macro_auc'] = round(float(np.mean([out['roc_auc_ovr'][c] for c in CLASSES])), 4)
    return out


def main():
    fb = np.load(WORK / 'voc_feat_base.npz')
    fg = np.load(WORK / 'voc_feat_gen2.npz')
    labels = fb['labels']
    base = fb['feat']      # (2, 3256, 14)
    gen2 = fg['feat']      # (2, 3256, 2, 14)
    rng = np.random.default_rng(SEED)
    perm = rng.permutation(len(labels))
    n_tr = int(round(0.70 * len(labels)))
    tr_idx = np.sort(perm[:n_tr])
    te_idx = np.sort(perm[n_tr:])
    print('labels train', len(tr_idx), 'test', len(te_idx), flush=True)

    nfeat, nkind, nsrc = noise_features()
    n_noise = len(nfeat)
    nperm = np.random.default_rng(SEED + 1).permutation(n_noise)
    n_ntr = int(round(0.70 * n_noise))
    ntr_idx, nte_idx = np.sort(nperm[:n_ntr]), np.sort(nperm[n_ntr:])
    print('noise tokens', n_noise, 'train', len(ntr_idx), 'test', len(nte_idx), flush=True)

    # column map: 0..5 bc, 6 lpf_median, 7 lpf_mean, 8 G_median, 9 R0_mean, 10 R0_max, 11 R0_p90, 12 zcr, 13 hf
    def fold_speech(feat, idx, mode, speeds=None, logG=True):
        return np.array(feat)

    def stack_speech(arr, idx):
        cols = []
        for mi in (0, 1):
            X = arr[mi, idx]
            if X.ndim == 3:            # gen2: (n, 2 speeds, 14)
                X = X.reshape(-1, X.shape[-1])
            cols.append(X)
        return np.concatenate(cols, axis=0)

    def transform(X, cols):
        X = X[:, cols].astype(np.float64)
        if 8 in cols:
            j = cols.index(8)
            X[:, j] = np.log10(np.maximum(X[:, j], 1e-6))
        return X

    gates = {
        'A_lpf_r0_3': [6, 8, 9],
        'A2_lpf_r0_2': [6, 9],
        'B_bc6': [0, 1, 2, 3, 4, 5],
        'C_bc6_lpf_r0': [0, 1, 2, 3, 4, 5, 6, 8, 9],
    }
    res = {'schema': 'rank15-r10-gate-v1', 'seed': SEED,
           'split': {'speech_train_labels': len(tr_idx), 'speech_test_labels': len(te_idx),
                     'noise_train': len(ntr_idx), 'noise_test': len(nte_idx),
                     'noise_kinds_test': {k: int(sum(1 for i in nte_idx if nkind[i] == k))
                                          for k in sorted(set(nkind))}},
           'gates': {}}

    # train / test datasets
    Xtr_s = stack_speech(base, tr_idx)                       # (2256*2, 14) base
    ytr_s = np.array([0] * len(tr_idx) + [1] * len(tr_idx))
    Xtr_g = stack_speech(gen2, tr_idx)                       # gen2
    ytr_g = np.array([0] * (len(tr_idx) * 2) + [1] * (len(tr_idx) * 2))
    Xte_base = stack_speech(base, te_idx)
    yte_base = np.array([0] * len(te_idx) + [1] * len(te_idx))
    Xte_gen2 = stack_speech(gen2, te_idx)
    yte_gen2 = np.array([0] * (len(te_idx) * 2) + [1] * (len(te_idx) * 2))
    Xn_tr = nfeat[ntr_idx]
    Xn_te = nfeat[nte_idx]

    for gname, cols in gates.items():
        Tr_s = transform(Xtr_s, cols)
        Tr_g = transform(Xtr_g, cols)
        Tr_n = transform(Xn_tr, cols)
        Xtr = np.concatenate([Tr_s, Tr_g, Tr_n], axis=0)
        ytr = np.concatenate([ytr_s, ytr_g, np.full(len(Tr_n), 2)])
        model = fit_logreg(Xtr, ytr, 3)
        out = {'cols': cols}
        for tag, Xs, ys in (('base', Xte_base, yte_base), ('gen2', Xte_gen2, yte_gen2)):
            X = np.concatenate([transform(Xs, cols), transform(Xn_te, cols)], axis=0)
            y = np.concatenate([ys, np.full(len(Xn_te), 2)])
            pred, P = predict(model, X)
            out[tag] = metrics(y, pred, P)
        # combined test (base + gen2 + noise)
        X = np.concatenate([transform(Xte_base, cols), transform(Xte_gen2, cols),
                            transform(Xn_te, cols)], axis=0)
        y = np.concatenate([yte_base, yte_gen2, np.full(len(Xn_te), 2)])
        pred, P = predict(model, X)
        out['all'] = metrics(y, pred, P)
        # per noise kind acceptance (predicted as speech = normal/whisper)
        nk = [nkind[i] for i in nte_idx]
        predn, _ = predict(model, transform(Xn_te, cols))
        out['noise_test_by_kind'] = {}
        for k in sorted(set(nk)):
            m = np.array([x == k for x in nk])
            out['noise_test_by_kind'][k] = {
                'n': int(m.sum()),
                'pred_noise_pct': round(100.0 * float((predn[m] == 2).mean()), 1),
                'pred_whisper_pct': round(100.0 * float((predn[m] == 1).mean()), 1),
                'pred_normal_pct': round(100.0 * float((predn[m] == 0).mean()), 1)}
        res['gates'][gname] = out
        print(gname, 'all acc', out['all']['acc'], 'macroF1', out['all']['macro_f1'],
              'macroAUC', out['all']['macro_auc'], '| base acc', out['base']['acc'],
              'gen2 acc', out['gen2']['acc'], flush=True)

    # supplementary: noisy speech (test labels x 3 noise kinds x {10 dB, 0 dB})
    # two feature variants: (a) plain POWER_FLOOR active frames as in training,
    # (b) axis-1 VAD active-frame mask (vad_gate) restricting the token features.
    conn = sqlite3.connect(VF.R8_BASE)
    rng2 = np.random.RandomState(SEED + 9)
    sub = te_idx[rng2.choice(len(te_idx), 150, replace=False)]
    vad_model = VG.load_model()
    noisy = {10.0: ([], [], []), 0.0: ([], [], [])}
    for mi, mode in ((0, 'normal'), (1, 'whisper')):
        for li in sub:
            cp = int(labels[li])
            r = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                             (cp, mode)).fetchone()
            pcm = np.frombuffer(zlib.decompress(r[0]), dtype='<i2')
            for ki, kind in enumerate(IF.INTERFERENCES):
                for snr in (10.0, 0.0):
                    noise = IF.make_interference(kind, len(pcm), SEED + 9000 + ki * 100 + int(li))
                    mix, _, _ = IF.mix_snr(pcm, noise, snr)
                    mp = IF.to_pcm(mix)
                    noisy[snr][0].append(VF.pack(VF.token_features(mp)))
                    f = VG.frame_features(mp.astype(np.float64) / 32768.0)
                    mask, _, _ = VG.gate_frames(f, vad_model)
                    noisy[snr][1].append(VF.pack(VF.token_features(mp, frame_mask=mask)))
                    noisy[snr][2].append(mi)
    conn.close()
    supp = {'plain': {}, 'with_vad_active_frames': {}}
    for tag, fi in (('plain', 0), ('with_vad_active_frames', 1)):
        for gname, cols in gates.items():
            Tr_s = transform(Xtr_s, cols)
            Tr_g = transform(Xtr_g, cols)
            Tr_n = transform(Xn_tr, cols)
            Xtr = np.concatenate([Tr_s, Tr_g, Tr_n], axis=0)
            ytr = np.concatenate([ytr_s, ytr_g, np.full(len(Tr_n), 2)])
            model = fit_logreg(Xtr, ytr, 3)
            supp[tag][gname] = {}
            for snr in (10.0, 0.0):
                X = transform(np.array(noisy[snr][fi], dtype=np.float32), cols)
                y = np.array(noisy[snr][2])
                pred, P = predict(model, X)
                supp[tag][gname][f'{snr:g}dB'] = {
                    'n': int(len(y)),
                    'speech_kept_pct': round(100.0 * float((pred != 2).mean()), 1),
                    'mode_correct_pct': round(100.0 * float((pred == y).mean()), 1),
                    'false_noise_pct': round(100.0 * float((pred == 2).mean()), 1),
                    'pred_counts': [int((pred == c).sum()) for c in range(3)]}
            print('noisy speech', tag, gname, supp[tag][gname], flush=True)
    res['noisy_speech_supplement'] = supp

    (HERE / 'results-axis2-gate.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print('wrote results-axis2-gate.json')


if __name__ == '__main__':
    main()
