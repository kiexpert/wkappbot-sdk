#!/usr/bin/env python3
"""Closed-set identity of two authorized originals, aggregate analysis only."""
import argparse
import hashlib
import json
from pathlib import Path
from statistics import median
import subprocess
import time

P = Path(__file__).resolve().parent
DESIGN_SHA = '6142b7aab4b9d11951f808e19159e747b49feb70a21ccb7ecdfd852d6f75a77f'
LABELS = ('theme', 'trot')
SOURCE_SHA = ('01fa7f1bdae2728c91f9b2053e1bb546495c5f8cc4340d2f8b9b46ecf58eee63',
              '573109cc5d1adaeb4d5620ffca9214b86c53c05f7ef761894a8991234f59c7f9')
FS = 16000
CONDITIONS = ('raw', 'gain_minus18db', 'resample_12k_roundtrip', 'noise_15db', 'noise_5db',
              'tempo_1.5', 'tempo_2', 'tempo_3')


def check(flag, message):
    if not flag:
        raise ValueError(message)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def file_sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def run(paths):
    import numpy as np
    import scipy
    from scipy.signal import find_peaks, resample_poly

    design = json.loads((P / 'design.json').read_text())
    check(file_sha(P / 'design.json') == DESIGN_SHA, 'frozen design mismatch')
    check(tuple(file_sha(path) for path in paths) == SOURCE_SHA, 'authorized original hash mismatch')
    train_starts = design['enrollment_starts']
    held_starts = design['heldout_starts']
    check(len(train_starts) == len(held_starts) == 11 and tuple(design['conditions']) == CONDITIONS,
          'split/condition mismatch')
    check(max(train_starts) + 5 <= min(held_starts) - 5 and
          all(b >= a + 5 for starts in (train_starts, held_starts) for a,b in zip(starts, starts[1:])),
          'overlapping original windows')

    def decode(path):
        return subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(path),
                                        '-ar','16000','-ac','1','-f','s16le','pipe:1'], timeout=30)

    def quantize(x):
        check(np.isfinite(x).all(), 'nonfinite waveform')
        peak = float(np.max(np.abs(x)))
        scale = min(1.0, 32767 / 32768 / peak) if peak > 0 else 1.0
        raw = np.rint(x * scale * 32768).clip(-32768, 32767).astype('<i2').tobytes()
        return raw, scale

    def perturb(raw, name, start):
        x = np.frombuffer(raw, dtype='<i2').astype(np.float64) / 32768
        snr = None
        if name == 'raw':
            out = raw
        elif name == 'gain_minus18db':
            out, _ = quantize(x * 10 ** (-18 / 20))
        elif name == 'resample_12k_roundtrip':
            y = resample_poly(resample_poly(x, 3, 4), 4, 3)[:len(x)]
            check(len(y) == len(x), 'resample duration changed')
            out, _ = quantize(y)
        elif name.startswith('noise_'):
            target = 15 if name == 'noise_15db' else 5
            rng = np.random.default_rng(20261230 + start * 100 + CONDITIONS.index(name))
            n = rng.standard_normal(len(x))
            n *= np.sqrt(np.mean(x*x) / np.mean(n*n)) * 10 ** (-target/20)
            out, scale = quantize(x+n)
            y = np.frombuffer(out, dtype='<i2').astype(np.float64) / 32768
            snr = float(10 * np.log10(np.mean((scale*x)**2) / np.mean((y-scale*x)**2)))
            check(abs(snr-target) < .1, 'measured perturbation SNR differs')
        else:
            rate = float(name.removeprefix('tempo_'))
            chain = 'atempo=1.5,atempo=2' if rate == 3 else f'atempo={rate:g}'
            out = subprocess.check_output(
                ['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0',
                 '-af',chain,'-f','s16le','pipe:1'], input=raw, timeout=20)
            check(abs(len(raw)/len(out)/rate-1) < .12, 'actual tempo duration outside tolerance')
        check(len(out) >= 1024 and len(out) % 2 == 0, 'invalid transformed PCM')
        return out, dict(samples=len(out)//2, ratio=len(raw)/len(out), actual_snr_db=snr)

    def band_edges(n):
        # Strictly increasing discrete nonempty bins; geometric nominal spacing.
        edge = np.rint(np.geomspace(1,257,n+1)).astype(int)
        for i in range(1,n):
            edge[i] = max(edge[i-1]+1,min(edge[i],257-(n-i)))
        check(edge[0] == 1 and edge[-1] == 257 and (np.diff(edge)>0).all(), 'empty band')
        return edge

    edges8, edges24 = band_edges(8), band_edges(24)
    hann = np.hanning(512)

    def features(raw):
        x = np.frombuffer(raw,dtype='<i2').astype(np.float64) / 32768
        frames = np.lib.stride_tricks.sliding_window_view(x,512)[::160]
        p = abs(np.fft.rfft(frames*hann,axis=1))**2
        total = np.maximum(1e-12,p[:,1:].sum(axis=1,keepdims=True))
        rel = p / total

        def band(edge):
            return np.log10(np.maximum(1e-8,np.stack(
                [rel[:,a:b].sum(axis=1) for a,b in zip(edge,edge[1:])],axis=1)))

        z8, z24 = band(edges8), band(edges24)
        log_rms = np.log10(np.maximum(1e-8,np.sqrt(np.mean(frames*frames,axis=1))))
        delta = np.diff(log_rms)
        flux = np.maximum(0,np.diff(rel[:,1:],axis=0)).sum(axis=1)
        centered = flux - flux.mean()
        denom = float(np.dot(centered,centered))
        ac = np.correlate(centered,centered,mode='full')[len(centered)-1:] / max(denom,1e-12)
        lo, hi = 20, min(150,len(ac)-1)
        peaks, _ = find_peaks(ac[lo:hi+1])
        heights = sorted((float(ac[lo+k]) for k in peaks if ac[lo+k] > 0), reverse=True)[:3]
        heights += [0.] * (3-len(heights))
        rhythm = np.array([delta.mean(),delta.std(),np.median(flux),np.quantile(flux,.9),*heights])
        return z8.mean(axis=0), np.concatenate([z24.mean(axis=0),z24.std(axis=0),rhythm])

    def scale(train):
        mu, sd = train.mean(axis=0), np.maximum(.1,train.std(axis=0))
        return lambda v: np.clip((v-mu)/sd,-5,5)

    def margin_and_label(dist, ids):
        d = [float(dist[ids == index].min()) for index in range(2)]
        check(all(np.isfinite(d)), 'invalid distance')
        return int(np.argmin(d)), d[0] == d[1], abs(d[0]-d[1])

    wave = [decode(path) for path in paths]
    source = []
    for i,raw in enumerate(wave):
        check(len(raw)//2 >= (max(held_starts)+5)*FS, 'short original')
        source.append(dict(label=LABELS[i],source_sha256=SOURCE_SHA[i],decoded_pcm_sha256=digest(raw),
                           decoded_samples=len(raw)//2))

    def interval(raw, start):
        return raw[start*FS*2:(start+5)*FS*2]

    train = [[],[]]
    train_ids = []
    train_pcm = set()
    enrollment_receipt = hashlib.sha256()
    for i,raw in enumerate(wave):
        for start in train_starts:
            seg = interval(raw,start)
            h = digest(seg)
            check(h not in train_pcm, 'identical enrollment interval')
            train_pcm.add(h)
            enrollment_receipt.update(bytes.fromhex(h))
            vals = features(seg)
            for a,v in enumerate(vals):train[a].append(v)
            train_ids.append(i)
    ids = np.array(train_ids)
    funcs = [scale(np.stack(arr)) for arr in train]
    gallery = [f(np.stack(arr)) for f,arr in zip(funcs,train)]
    check(gallery[0].shape == (22,8) and gallery[1].shape == (22,55), 'feature dimensions changed')
    query_receipt = hashlib.sha256()
    rows = []
    perturbed_counts = []
    held_pcm = set()
    for i,raw in enumerate(wave):
        for start in held_starts:
            seg = interval(raw,start)
            h = digest(seg)
            check(h not in train_pcm and h not in held_pcm, 'held interval repeats enrollment')
            held_pcm.add(h)
            for name in CONDITIONS:
                transformed, meta = perturb(seg,name,start)
                query_receipt.update(bytes.fromhex(digest(transformed)))
                start_ns = time.perf_counter_ns()
                f8, f55 = features(transformed)
                feature_ms = (time.perf_counter_ns()-start_ns)/1e6
                for arm, v in enumerate((f8,f55)):
                    start_ns = time.perf_counter_ns()
                    diff = (gallery[arm] - funcs[arm](v))**2
                    if arm == 0:
                        dist = diff.mean(axis=1)
                    else:
                        dist = .5*diff[:,:24].mean(axis=1) + .25*diff[:,24:48].mean(axis=1) + .25*diff[:,48:].mean(axis=1)
                    label,tie,margin = margin_and_label(dist,ids)
                    latency = (time.perf_counter_ns()-start_ns)/1e6
                    rows.append(dict(arm=arm, source=LABELS[i], condition=name, strict=label==i and not tie,
                                     ordered=label==i, tie=tie, margin=margin, feature_ms=feature_ms, match_ms=latency))
                perturbed_counts.append(dict(meta, condition=name))

    def aggregate(group):
        check(bool(group), 'empty metric group')
        def stats(key):
            v = sorted(x[key] for x in group)
            return dict(median=median(v),p95=v[int(.95*(len(v)-1))])
        return dict(n=len(group),strict=sum(x['strict'] for x in group),
                    ordered=sum(x['ordered'] for x in group),ties=sum(x['tie'] for x in group),
                    minimum_class_margin=min(x['margin'] for x in group),
                    feature_ms=stats('feature_ms'),match_ms=stats('match_ms'))

    arms={}
    for arm,name in enumerate(('baseline8','pooled_timbre_rhythm')):
        rs=[r for r in rows if r['arm']==arm]
        check(len(rs)==176,'query denominator changed')
        arms[name]=dict(overall=aggregate(rs),
                        by_condition={c:aggregate([r for r in rs if r['condition']==c])for c in CONDITIONS},
                        by_source={s:aggregate([r for r in rs if r['source']==s])for s in LABELS})
    meta={}
    for name in CONDITIONS:
        group=[r for r in perturbed_counts if r['condition']==name]
        check(len(group)==22,'condition denominator changed')
        snrs=[r['actual_snr_db']for r in group if r['actual_snr_db'] is not None]
        meta[name]=dict(n=len(group),samples_min=min(r['samples'] for r in group),
                        samples_max=max(r['samples'] for r in group),
                        actual_ratio_min=min(r['ratio'] for r in group),actual_ratio_max=max(r['ratio'] for r in group),
                        snr_db_min=min(snrs) if snrs else None,snr_db_max=max(snrs) if snrs else None)
    check(tuple(file_sha(path) for path in paths) == SOURCE_SHA,'authorized original altered')
    return dict(scope=design['scope'],design_sha=DESIGN_SHA,source=source,
                split={'enrollment_windows':22,'held_original_windows':22,'dependent_queries':176,
                       'exact_pcm_overlap':len(train_pcm&held_pcm),'gap_seconds':5},
                enrollment_pcm_receipt_sha256=enrollment_receipt.hexdigest(),
                query_pcm_receipt_sha256=query_receipt.hexdigest(),
                discrete_bin_edges={'baseline8':edges8.tolist(),'candidate24':edges24.tolist()},
                transforms=meta,arms=arms,
                environment={'numpy':np.__version__,'scipy':scipy.__version__,
                             'ffmpeg':subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0]},
                latency_scope='host sequential feature+matching in RAM, excludes audio decoding and perturbation; not Android',
                production=False,acceptance=False,unknown_rejection=False)


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--theme',type=Path)
    p.add_argument('--trot',type=Path)
    a=p.parse_args()
    if a.theme is None and a.trot is None:
        p.print_help()
    elif a.theme is None or a.trot is None:
        p.error('both authorized originals are required')
    else:
        print(json.dumps(run((a.theme,a.trot)),indent=2))
