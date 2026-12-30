#!/usr/bin/env python3
"""Fixed post-hoc exhaustive frame-cost comparison. No audio, training, writes to banks."""
import argparse
from collections import Counter
from contextlib import closing
from functools import lru_cache
import hashlib
import json
from pathlib import Path
import sqlite3
from statistics import median
import sys
import time

P = Path(__file__).resolve().parent
DESIGN_SHA = 'ff4a4f45ff2879daeb32dbd77fe8d10ab70832f33792e400d46885263e258cb0'
PINS = {
    'band0_index.py': '8505527142f2e8d2e3546cc4ceff050e80c4b2e9b8e871f5b4c722c78b9556e2',
    'bench_band0_index.py': '3622a8ed3db1e368ddece804eeb1f07fad92015d6925c59b76e2c3ae9d258b18',
    'human-ko/bank.bin': 'ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff',
    'human-ko/human-observations.json': 'cf6044ca99b2f99f4a9a4d119fac50b829e51c2e70af6cc376cf6cdfb533a9fe',
    'human-ko/sources.json': 'beaff531845f17e2cef1a3041d77c0f1820046461e3d78305e717772e54e1746',
    'human-failure/aggregate.json': '6ad1162ac8937eba84eec6df523fb900e6a323e40d0d6ccb52709ae85006c422',
    'human-failure/diagnose.py': '950f079c5be61812bcbed62ff39ee45856a5b106674a023cc4707a945b8fe701',
    'rank15_core.py': 'b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a',
    'main_pool.sqlite': 'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc',
}
ARMS = ('full8', 'B2', 'leader_weak_set', 'leader_weak_adjacent')


def check(flag, message):
    if not flag:
        raise ValueError(message)


def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def main(pool, root):
    import numpy as np

    inputs = {k: root / k for k in PINS if k not in ('rank15_core.py', 'main_pool.sqlite')}
    inputs['rank15_core.py'] = root.parent / 'rank15-expansion/rank15_core.py'
    inputs['main_pool.sqlite'] = pool
    pins = {k: sha(p) for k, p in inputs.items()}
    check(pins == PINS and sha(P / 'design.json') == DESIGN_SHA, 'pinned input/design mismatch')
    sys.path.insert(0, str(root.parent / 'rank15-expansion'))
    sys.path.insert(0, str(root))
    import rank15_core as c
    import band0_index as b
    from bench_band0_index import _load_tokens

    samples = json.loads(inputs['human-ko/human-observations.json'].read_text())
    sources = json.loads(inputs['human-ko/sources.json'].read_text())
    source_map = {x['pageid']: (x['label'], x['sha256']) for x in sources}
    check(len(samples) == 75 and len(source_map) == 25 and len({x['label'] for x in samples}) == 24,
          'human count mismatch')
    check(Counter(x['rate'] for x in samples) == {'1': 25, '1.5': 25, '3': 25}, 'rate split mismatch')
    check(len({(x['pageid'], x['rate']) for x in samples}) == 75, 'duplicate query identity')
    check(all(source_map[x['pageid']] == (x['label'], x['sha256']) and b.valid_sequence(x['codes'])
              and x['verified_hits'] == 0 and x['autoaccept'] is False and x['training'] is False
              for x in samples), 'unsafe or invalid actual query')
    # The existing diagnostic independently replayed raw PCM into exactly these pinned codes.
    # We use only those codes now, not reconstructed audio or expected-string parsing.
    prior = json.loads(inputs['human-failure/aggregate.json'].read_text())
    check(prior['raw_replay'] == 75 and prior['bounded_exact_parity'] == 300, 'prior replay evidence mismatch')
    query_filter = "lang='ko' AND noise='clean' AND length(label)=1 AND unicode(label) BETWEEN 44032 AND 55223"
    with closing(sqlite3.connect(pool.resolve().as_uri() + '?immutable=1&mode=ro', uri=True)) as db:
        check(db.execute('select count(*) from tokens').fetchone() == (114575,), 'pool count changed')
        official = _load_tokens(db, query_filter + " AND mode='normal' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        synth_whisper = _load_tokens(db, query_filter + " AND mode='whisper' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        synth_fast = _load_tokens(db, query_filter + " AND mode='normal' AND speed='wpm200' AND origin='R8_F3SCALE'")
    apk = c.parse_can2(inputs['human-ko/bank.bin'].read_bytes())
    check(len(official) == 3256 and len(apk) == 4770, 'gallery size mismatch')
    human = [(x['label'], x['codes'], x['rate']) for x in samples]
    sample_labels = {x['label'] for x in samples}
    control = {}
    for name, refs in [('synthetic_fast', synth_fast), ('synthetic_whisper', synth_whisper)]:
        control[name] = [(label, refs[label], None)
                         for label in sorted(sample_labels & set(official) & set(refs))]
        check(len(control[name]) == 20, 'matched control coverage changed')

    valid = np.array([x for x in range(32768) if b.valid_code(x)], dtype=np.int32)
    lookup = np.full(32768, -1, dtype=np.int32)
    lookup[valid] = np.arange(len(valid))
    slots = ((valid[:, None] >> np.array([12, 9, 6, 3, 0])) & 7).astype(np.int8)
    leaders = slots[:, 0]
    weak = slots[:, 1:]
    masks = np.bitwise_or.reduce(1 << weak.astype(np.int32), axis=1)
    positions = np.full((len(valid), 8), -1, dtype=np.int8)
    for i in range(4):
        positions[np.arange(len(valid)), weak[:, i]] = i
    pop = np.array(b._POPCOUNT, dtype=np.uint8)
    pack = np.array(b.DROP7_RANKPACK, dtype=np.uint32)[valid]

    @lru_cache(maxsize=1024)
    def costs(arm, qidx):
        if arm == 'full8':
            return pop[valid ^ valid[qidx]]
        if arm == 'B2':
            x = pack ^ pack[qidx]
            x = (x | (x >> 1) | (x >> 2) | (x >> 3)) & 0x1111111
            return sum(((x >> i) & 1) for i in range(0, 28, 4)).astype(np.uint8)
        out = 4 * (leaders != leaders[qidx]).astype(np.int16) + 4 - pop[masks & masks[qidx]]
        if arm == 'leader_weak_adjacent':
            common = (positions >= 0) & (positions[qidx] >= 0)
            distance = np.maximum(0, np.abs(positions - positions[qidx]) - 1)
            out = out + (distance * common).sum(axis=1)
        return out.astype(np.uint8)

    # Tiny exact controls before evaluating actual observations.
    def packed(order):
        code = 0
        for index in order:
            code = (code << 3) | index
        return int(lookup[code])

    a = packed((0, 1, 2, 3, 4))
    adjacent = packed((0, 2, 1, 3, 4))
    far = packed((0, 4, 2, 3, 1))
    changed_leader = packed((1, 0, 2, 3, 4))
    changed_set = packed((0, 1, 2, 3, 5))
    checks = (
        ('leader_weak_set', adjacent, 0),
        ('leader_weak_set', far, 0),
        ('leader_weak_set', changed_leader, 5),
        ('leader_weak_set', changed_set, 1),
        ('leader_weak_adjacent', adjacent, 0),
        ('leader_weak_adjacent', far, 4),
    )
    for arm, other, expected in checks:
        check(int(costs(arm, a)[other]) == int(costs(arm, other)[a]) == expected,
              f'cost algebra failed: {arm}/{expected}')
    for arm in ARMS:
        check(costs(arm, a)[a] == 0, 'nonzero self cost')
    costs.cache_clear()

    def make_bank(obs):
        labels = sorted({label for label, _ in obs})
        ids = {label: i for i, label in enumerate(labels)}
        li = np.array([ids[label] for label, _ in obs], dtype=np.int32)
        refs = lookup[np.array([b.sampled(x, 24) for _, x in obs], dtype=np.int32)]
        check((refs >= 0).all(), 'invalid gallery packed rank')
        return labels, li, refs

    banks = {
        'official': make_bank(list(official.items())),
        'apk': make_bank([(r['spelling'], r['codes']) for r in apk]),
    }
    check(len(banks['apk'][0]) == 619, 'APK label count changed')

    def vector(q, bank, arm):
        labels, li, refs = bank
        sampled = lookup[np.array(b.sampled(q, 24), dtype=np.int32)]
        check((sampled >= 0).all(), 'invalid query code')
        prev = np.full((len(li), 25), 30000, dtype=np.int32)
        prev[:, 0] = 0
        for i in range(1, 25):
            cost = costs(arm, int(sampled[i - 1]))
            cur = np.full_like(prev, 30000)
            for j in range(max(1, i - 4), min(24, i + 4) + 1):
                d = cost[refs[:, j - 1]].astype(np.int32)
                cur[:, j] = 2 * d if i == j == 1 else np.minimum(
                    np.minimum(prev[:, j - 1] + 2 * d, prev[:, j] + d), cur[:, j - 1] + d)
            prev = cur
        fine = np.full(len(labels), 30000, dtype=np.int32)
        np.minimum.at(fine, li, prev[:, 24])
        return fine

    def summarize(scores, labels, answer):
        order = np.lexsort((np.arange(len(labels)), scores))
        best = scores[order[0]]
        nbest = int((scores == best).sum())
        r = dict(covered=answer in labels, ordered_top1=False, strict_unique_top1=False,
                 top1_boundary=False, ordered_top5=False, top5_boundary=False, best_tie=nbest > 1,
                 best_tie_size=nbest)
        if answer in labels:
            i = labels.index(answer)
            score = scores[i]
            r.update(ordered_top1=bool(order[0] == i), strict_unique_top1=bool(score == best and nbest == 1),
                     top1_boundary=bool(score == best), ordered_top5=bool(i in order[:5]),
                     top5_boundary=bool(score <= scores[order[min(4, len(order) - 1)]]),
                     true_rank=1 + int((scores < score).sum()))
        return r

    def aggregate(rows):
        covered = [x for x in rows if x['covered']]
        keys = ('ordered_top1', 'strict_unique_top1', 'top1_boundary', 'ordered_top5',
                'top5_boundary', 'best_tie')
        return dict(n=len(rows), covered=len(covered), oov=len(rows)-len(covered),
                    **{k: sum(x[k] for x in rows) for k in keys},
                    median_true_rank_covered=median(x['true_rank'] for x in covered) if covered else None,
                    median_best_tie_size=median(x['best_tie_size'] for x in rows))

    def parity(bank_name, domain, arm, measured):
        key = '/'.join((bank_name, arm, domain))
        prev = prior['counts'][key]
        prev_rank = prior['rank_medians_covered'][key]['exhaustive_true']
        check((measured['n'], measured['covered'], measured['ordered_top1'],
               measured['top1_boundary'], measured['top5_boundary'], measured['median_true_rank_covered']) ==
              (prev['n'], prev['covered'], prev['exhaustive']['top1'], prev['exhaustive']['tied'],
               prev['exhaustive']['top5'], prev_rank), f'baseline parity failed: {key}')

    results = {}
    baseline_checks = []
    for arm in ARMS:
        # All baseline arms complete and verified before the two novel cost arms.
        costs.cache_clear()
        for bank_name, bank in banks.items():
            conditions = {'raw': human}
            if bank_name == 'official':
                conditions.update(control)
            for domain, queries in conditions.items():
                rows = []
                timings = []
                for label, codes, rate in queries:
                    start = time.perf_counter_ns()
                    result = summarize(vector(codes, bank, arm), bank[0], label)
                    timings.append((time.perf_counter_ns() - start) / 1e6)
                    rows.append(dict(result, rate=rate))
                measured = aggregate(rows)
                if arm in ('full8', 'B2'):
                    parity(bank_name, domain, arm, measured)
                    baseline_checks.append('/'.join((bank_name, arm, domain)))
                measured['by_rate'] = {rate: aggregate([x for x in rows if x['rate'] == rate])
                                       for rate in ('1', '1.5', '3')} if domain == 'raw' else None
                measured['host_median_ms'] = median(timings)
                measured['host_p95_ms'] = sorted(timings)[int(.95*(len(timings)-1))]
                results['/'.join((bank_name, arm, domain))] = measured
                print(bank_name, arm, domain, measured['ordered_top1'], measured['top5_boundary'],
                      file=sys.stderr, flush=True)
        if arm == 'B2':
            check(len(baseline_checks) == 8, 'both baseline arms not verified')

    check({k: sha(p) for k, p in inputs.items()} == PINS, 'input changed during experiment')
    official_ranks = {tuple(x) for x in official.values()}
    apk_ranks = {tuple(r['codes']) for r in apk}
    return dict(scope='post-hoc actual human metadata-label diagnostics, no independent accuracy or deployment',
                input_pins=pins, design_sha=DESIGN_SHA, prior_raw_replay=prior['raw_replay'],
                baseline_checks=baseline_checks, gallery={'official': 3256, 'apk_labels': 619, 'apk_refs': 4770},
                human_queries=75, human_sources=25, human_labels=24,
                human_exact_code_overlap={'official': sum(tuple(x[1]) in official_ranks for x in human),
                                          'apk': sum(tuple(x[1]) in apk_ranks for x in human)},
                synthetic_controls={name: len(q) for name, q in control.items()},
                host_latency_scope='sequential host exhaustive scoring+sort, includes cold partial cost cache, excludes audio; not mobile',
                arms=results, verified_hits=0, autoaccept=False, training=False, production=False)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--pool', type=Path)
    p.add_argument('--source-root', type=Path, help='existing rank15-band0-index folder')
    args = p.parse_args()
    if args.pool is None:
        p.print_help()
    elif args.source_root is None:
        p.error('--source-root required for actual run')
    else:
        print(json.dumps(main(args.pool, args.source_root), indent=2, ensure_ascii=False))
