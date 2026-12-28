#!/usr/bin/env python3
"""Build language-specific human syllable segment records for English tracks.

English fixed path (separate from Korean):
  clip PCM -> theta-PLL peaks -> energy-valley syllable segments
           -> eSpeak-NG WASM en-us IPA per transcript word
           -> heuristic onset/nucleus/coda syllable chunks
           -> time-proportional segment alignment (same rule as Korean)
Also builds the oracle-count uniform segmentation control.
Tracks: FLEURS en_us (normal) and Hebrish Whispered-Sentences (whisper).
"""

# No-argument run on a bare runner (numpy unavailable): nothing to run here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see docs/research/dictation-r12-song-codec-20261228/ for the full commands')
            raise SystemExit(0)

import json
import sys
import pathlib
import numpy as np

import r12_lib as R

sys.path.insert(0, str(R.HERE.parent / 'real-human-smoke'))
import smoke_lib as SL  # noqa: E402

IPA_PATH = R.WORK / 'en_ipa_words.json'
IPA = json.loads(IPA_PATH.read_text())
VOWELS = sorted([
    'aɪə', 'aʊə', 'eɪ', 'aɪ', 'ɔɪ', 'oʊ', 'aʊ', 'ɪə', 'ɛə', 'eə', 'ʊə',
    'iː', 'ɑː', 'ɔː', 'uː', 'ɜː', 'ɐː', 'ɪː', 'eː', 'oː',
    'i', 'y', 'ɨ', 'ʉ', 'ɯ', 'u', 'ɪ', 'ʏ', 'ʊ', 'e', 'ø', 'ɘ', 'ɵ', 'ɤ', 'o',
    'ə', 'ɛ', 'œ', 'ɜ', 'ɞ', 'ʌ', 'ɔ', 'æ', 'ɐ', 'ɶ', 'ɑ', 'ɒ', 'ɚ', 'ɝ', 'ᵻ',
], key=len, reverse=True)
STRIP = 'ˈˌ͡‿ '


def syllabify_word(word):
    w = word.lower().strip('.,!?;:"()“”[]{}')
    s = IPA.get(w, '')
    if not s:
        s = IPA.get(word.strip('.,!?;:"()'), '')
    s = ''.join(ch for ch in s if ch not in STRIP)
    if not s:
        return []
    vpos = []
    i = 0
    while i < len(s):
        hit = None
        for v in VOWELS:
            if s.startswith(v, i):
                hit = v
                break
        if hit:
            vpos.append((i, i + len(hit)))
            i += len(hit)
        else:
            i += 1
    if not vpos:
        return [s]
    bounds = [0]
    for (p, q), (p2, q2) in zip(vpos[:-1], vpos[1:]):
        clen = p2 - q
        if clen <= 1:
            b = p2
        else:
            b = q + clen // 2
        bounds.append(b)
    bounds.append(len(s))
    out = []
    for k in range(len(vpos)):
        ch = s[bounds[k]:bounds[k + 1]]
        if ch:
            out.append(ch)
    return out


def clip_syllables(clip):
    out = []
    for wi, w in enumerate(clip['syl_groups']):
        for ch in syllabify_word(w):
            out.append((ch, wi))
    return out


def align_to_syllables(segs, span, n_syl):
    s0, s1 = span
    out = []
    prev = 0
    for j, (a, b) in enumerate(segs):
        mid = (a + b) / 2.0
        frac = (mid - s0) / max(1.0, float(s1 - s0))
        si = int(frac * n_syl)
        si = min(max(si, 0), n_syl - 1)
        if si < prev:
            si = prev
        prev = si
        out.append(si)
    return out


def build_track(lang, corpus, variant_name, out_name):
    where = f"lang='{lang}' AND corpus='{corpus}'"
    clips = R.load_clips(where)
    print(f'[{variant_name}] clips {len(clips)} corpus={corpus}', flush=True)
    recs_base, recs_unif = [], []
    for cid, clip in sorted(clips.items()):
        pcm = clip['pcm']
        syls = clip_syllables(clip)
        n_syl = len(syls)
        th = SL.theta_run(pcm)
        bs = th['bs']; rms = th['rms']
        segs, span = SL.segments_from_peaks(pcm, bs, rms)
        assign = align_to_syllables(segs, span, n_syl) if n_syl else []
        for j, (a, b) in enumerate(segs):
            if b - a < 640 or not n_syl:
                continue
            si = assign[j]
            truth, wi = syls[si]
            recs_base.append({
                'clip_id': cid, 'key': clip['key'], 'variant': variant_name,
                'seg_idx': j, 'syl_idx': si, 'word_idx': wi,
                'truth': truth, 'truth_cp': truth,  # English labels are strings; splitter uses key
                'label': truth, 'in_gallery': True,
                'a_s': round(a / R.SR, 4), 'b_s': round(b / R.SR, 4),
                'dur_ms': round((b - a) / 16.0, 1), 'eval': {'placeholder': True},
            })
        s0, s1 = span
        if s1 > s0 and n_syl > 0:
            edges = np.linspace(s0, s1, n_syl + 1).astype(int)
            for i in range(n_syl):
                a, b = int(edges[i]), int(edges[i + 1])
                if b - a < 640:
                    continue
                truth, wi = syls[i]
                recs_unif.append({
                    'clip_id': cid, 'key': clip['key'], 'variant': variant_name + '_uniform',
                    'seg_idx': i, 'syl_idx': i, 'word_idx': wi,
                    'truth': truth, 'truth_cp': truth, 'label': truth, 'in_gallery': True,
                    'a_s': round(a / R.SR, 4), 'b_s': round(b / R.SR, 4),
                    'dur_ms': round((b - a) / 16.0, 1), 'eval': {'placeholder': True},
                })
    # Same validity rule as the existing Korean base records: keep only segments
    # whose padded Rank15 sketch is non-empty (length >= 1024 bytes + power floor).
    def _valid(r):
        clip = clips[r['clip_id']]
        a = int(round(r['a_s'] * R.SR)); b = int(round(r['b_s'] * R.SR))
        seg = np.asarray(clip['pcm'][a:b], dtype=np.int16)
        padded = np.concatenate([np.zeros(160, dtype=np.int16), seg,
                                 np.zeros(320, dtype=np.int16)])
        return len(padded.tobytes()) >= 1024 and bool(SL.core.sketch(padded.tobytes()))
    recs_base = [r for r in recs_base if _valid(r)]
    recs_unif = [r for r in recs_unif if _valid(r)]
    out = {'lang': lang, 'corpus': corpus, 'variant': variant_name,
           'n_clips': len(clips), 'n_base_records': len(recs_base),
           'n_uniform_records': len(recs_unif),
           'filter_note': 'records with empty Rank15 sketch removed (same validity rule as Korean base records)',
           'base': recs_base, 'uniform': recs_unif}
    (R.WORK / out_name).write_text(json.dumps(out, ensure_ascii=False))
    # coverage
    import collections
    by = collections.defaultdict(set)
    for r in recs_base:
        by[r['truth_cp']].add(r['clip_id'])
    print(variant_name, 'base', len(recs_base), 'uniform', len(recs_unif),
          'unique labels', len(by), '>=2clips', sum(len(v) >= 2 for v in by.values()), flush=True)


if __name__ == '__main__':
    build_track('en', 'google/fleurs', 'en_fleurs', 'en_fleurs_segments.json')
    build_track('en', 'Hebrish/Whispered-Sentences', 'en_hebrish', 'en_hebrish_segments.json')
