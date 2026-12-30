"""Exact official candidate bank coverage and optional actual Kotlin candidate-only review."""
import argparse, collections, hashlib, json, pathlib, sqlite3, struct, subprocess, tempfile
from contextlib import closing
H = lambda b: hashlib.sha256(b).hexdigest()
POOL = 'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
RECEIPT = '61e51bbbd50c991f33b42c111787ace794b585a188738bfe1ccdc0195ac45ff2'
BANK = 'ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff'

def sha(p):
    with p.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--pool', type=pathlib.Path)
    p.add_argument('--receipt', type=pathlib.Path)
    p.add_argument('--host-jar', type=pathlib.Path)
    p.add_argument('--stdlib', type=pathlib.Path)
    p.add_argument('--main-class')
    a = p.parse_args()
    if a.pool is None:
        return p.print_help()
    if not (a.receipt is not None and sha(a.pool) == POOL and (sha(a.receipt) == RECEIPT)):
        raise ValueError('exact input/coverage validation failed')
    with closing(sqlite3.connect(a.pool.resolve().as_uri() + '?mode=ro&immutable=1', uri=True)) as c:
        if not c.execute('select count(*) from tokens').fetchone() == (114575,):
            raise ValueError('exact input/coverage validation failed')
        labels = set((x[0] for x in c.execute("select distinct label from tokens where lang='ko'")))
        packed = bytearray(struct.pack('<8sHH', b'WK15CAN2', 619, 4770))
        ref_labels = set()
        ref_rank = set()
        for i, r in enumerate(c.execute("select origin_row,canonical_id,codepoint,mode,code_count,extra,frames_blob,frames_sha256 from tokens where origin='WK15CAN2' order by origin_row")):
            ordinal, cid, cp, mode, n, extra, blob, rank = r
            e = json.loads(extra)
            if not (ordinal == i and len(blob) == 2 * n and (H(blob) == rank)):
                raise ValueError('exact input/coverage validation failed')
            packed.extend(struct.pack('<HHBBBB', cid, cp, 0 if mode == 'normal' else 1, e['rate_index'], n, e['can2_source']) + blob)
            ref_labels.add(chr(cp))
            ref_rank.add(rank)
        if not (len(packed) == 299504 and H(packed) == BANK):
            raise ValueError('exact input/coverage validation failed')
    j = json.loads(a.receipt.read_text())
    if not len(j['sources']) == 10:
        raise ValueError('exact input/coverage validation failed')
    q = []
    word_coverage = []
    all_chars = []
    for i, s in enumerate(j['sources']):
        label = s['source']['label']
        if not s['source']['confirmed_hits'] == 0:
            raise ValueError('exact input/coverage validation failed')
        missing = [ch for ch in label if ch not in ref_labels]
        word_coverage.append(dict(label=label, whole_pool=label in labels, whole_bank=label in ref_labels, bank_constituents_present=[ch for ch in label if ch in ref_labels], bank_constituents_missing=missing, pool_constituents_missing=[ch for ch in label if ch not in labels]))
        all_chars.extend(label)
        for obs in s['observations']:
            if not (obs['valid'] and obs['candidate_eligible'] and (not obs['confirmed_hits'])):
                raise ValueError('exact input/coverage validation failed')
            data = struct.pack('<' + 'H' * len(obs['codes']), *obs['codes'])
            if not (H(data) == obs['rank_sha'] and obs['rank_sha'] not in ref_rank):
                raise ValueError('exact input/coverage validation failed')
            q.append((i, label, obs['rate'], obs['codes']))
    if not (len(q) == 40 and len({t[0] for t in q}) == 10):
        raise ValueError('exact input/coverage validation failed')
    result = dict(pool_sha=POOL, bank_sha=BANK, bank_bytes=len(packed), bank_labels=len(ref_labels), bank_refs=4770, bank_origin='WK15CAN2 original synthetic-only asset, no new training and not counted as human', receipt_sha=RECEIPT, known_word_labels=sum((x['whole_pool'] for x in word_coverage)), all_words=len(word_coverage), oov_queries=sum((label not in labels for _, label, _, _ in q)), queries=len(q), exact_bank_rank_overlap=0, word_coverage=word_coverage, bank_constituent_occurrences={'total': len(all_chars), 'covered': sum((x in ref_labels for x in all_chars))}, bank_constituent_types={'total': len(set(all_chars)), 'covered': len(set(all_chars) & ref_labels)}, pool_constituent_types={'total': len(set(all_chars)), 'covered': len(set(all_chars) & labels)}, scope='Human isolated metadata hints only. OOV whole words; no segmentation ground truth, no independent adjudication, no acceptance or word accuracy claim.')
    if a.host_jar is not None:
        if not (a.stdlib is not None and a.main_class):
            raise ValueError('exact input/coverage validation failed')
        import os, statistics
        with tempfile.TemporaryDirectory() as td:
            td = pathlib.Path(td)
            b = td / 'bank.bin'
            b.write_bytes(packed)
            queries = td / 'queries.tsv'
            queries.write_text('\n'.join((f'{i}\t{label}\t{rate:g}\t' + ','.join(map(str, codes)) for i, label, rate, codes in q)) + '\n')
            out = subprocess.check_output(['java', '-cp', str(a.host_jar.resolve()) + os.pathsep + str(a.stdlib.resolve()), a.main_class, str(b), str(queries)], text=True)
        rows = [x.split('\t') for x in out.splitlines()]
        if not len(rows) == 40:
            raise ValueError('exact input/coverage validation failed')
        arms = {}
        for name, off in [('H8_K24_C40_exact_legacy', 3), ('H32_K96_C192_research_same_DTW', 7)]:
            g = {}
            for rate in ('1', '1.5', '2', '3'):
                selected = [r for r in rows if r[2] == rate]
                if not len(selected) == 10:
                    raise ValueError('exact input/coverage validation failed')
                status = collections.Counter((r[off] for r in selected))
                raw = [r for r in selected if r[off] == 'CANDIDATE_ONLY' and r[off + 3]]
                timings = [int(r[off + 2]) / 1000000.0 for r in selected]
                g[rate] = dict(queries=len(selected), known_whole_words=0, raw_candidates=len(raw), strict_metadata_match=sum((r[off + 3].split(',')[0].split(':')[0] == r[1] for r in raw)), top5_metadata_match=sum((r[1] in [x.split(':')[0] for x in r[off + 3].split(',')] for r in raw)), top_ties=sum((r[off + 1] == 'true' for r in selected)), status=dict(status), median_ms=statistics.median(timings), p95_ms=sorted(timings)[int(0.95 * (len(timings) - 1))])
            arms[name] = g
        result.update(arms=arms, search_latency_scope='host Java call only, sequential cold-to-warm mix, excludes capture and extraction', raw_candidate_not_acceptance=True, selection_gate='No adoption: zero whole-word coverage, candidate-only negative diagnostic.')
    if not (sha(a.pool) == POOL and sha(a.receipt) == RECEIPT):
        raise ValueError('exact input/coverage validation failed')
    print(json.dumps(result, ensure_ascii=False, indent=2))
if __name__ == '__main__':
    main()
