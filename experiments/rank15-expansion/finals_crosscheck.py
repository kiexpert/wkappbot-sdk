#!/usr/bin/env python3
"""Cross-check the experimental WK15OBS2 rows against the already shipped
separate finals experimental bundle
(android-appbot/app/src/main/assets/dictation-finals-experimental/
 finals-public-experimental-compact-v1.zip, 10,773 final-bearing labels,
 2 modes x 3 rates 1/1.5/3 = 64,638 links) and record combined coverage.

Usage: python3 finals_crosscheck.py <wkappbot-sdk-path> [--output finals-crosscheck.json]
All inputs are read-only. Writes finals-crosscheck.json.
"""
import hashlib
import json
import pathlib
import struct
import sys
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
try:
    import rank15_core as core  # noqa: E402
except ImportError as _core_error:  # numpy absent on a bare runner: still allow no-arg usage
    core = None
    CORE_IMPORT_ERROR = _core_error
else:
    CORE_IMPORT_ERROR = None

FINALS_REL = ('android-appbot/app/src/main/assets/dictation-finals-experimental/'
              'finals-public-experimental-compact-v1.zip')
FINALS_SHA = '4a2dea6a77c1e87488fce3a80addc1aa102da2198ae36a5c52659fbc6144ea5f'
FINALS_RATES = {0: 0, 1: 1, 3: 2}  # our rate_index -> finals ordinal (1, 1.5, 3)


def main():
    if len(sys.argv) < 2 or sys.argv[1].startswith('-'):
        print('usage: python3 finals_crosscheck.py <wkappbot-sdk-path> [--output finals-crosscheck.json]')
        return
    if core is None:
        raise SystemExit(f'rank15_core is unavailable ({CORE_IMPORT_ERROR}); install numpy first (pip install numpy)')
    sdk = pathlib.Path(sys.argv[1])
    out_path = HERE / 'finals-crosscheck.json'
    if '--output' in sys.argv:
        out_path = pathlib.Path(sys.argv[sys.argv.index('--output') + 1])
    fp = sdk / FINALS_REL
    raw = fp.read_bytes()
    if hashlib.sha256(raw).hexdigest() != FINALS_SHA:
        raise SystemExit('finals bundle SHA mismatch')
    z = zipfile.ZipFile(fp)
    manifest = json.loads(z.read('manifest.json'))
    features = z.read('features.bin'); pcm = z.read('pcm.bin'); links = z.read('links.bin')
    FEATURES, PCMS, LINKS = manifest['feature_objects'], manifest['pcm_objects'], manifest['training_links']
    offsets = []
    at = 0
    for _ in range(FEATURES):
        length = struct.unpack_from('>H', features, at)[0]
        offsets.append((at, length))
        at += 2 + length + 96
    if at != len(features):
        raise SystemExit('features parse mismatch')
    finals_cps = [cp for cp in range(0xAC00, 0xD7A4) if (cp - 0xAC00) % 28 != 0]
    cp_index = {cp: i for i, cp in enumerate(finals_cps)}
    if len(finals_cps) != manifest['labels'] or len(links) != LINKS * 4:
        raise SystemExit('finals label/link count mismatch')

    def u16(b, o): return struct.unpack_from('>H', b, o)[0]

    def u32(b, o): return struct.unpack_from('>I', b, o)[0]

    def link_codes(label_idx, mode_ord, rate_ord):
        off = (label_idx * 6 + mode_ord * 3 + rate_ord) * 4
        pi = u16(links, off + 2) * 38
        f = u16(pcm, pi + 36)
        o, length = offsets[f]
        return list(struct.unpack('<H', features[o + 2:o + 4]) if length == 2
                    else struct.unpack('<' + 'H' * (length // 2), features[o + 2:o + 2 + length]))

    exp = core.parse_exp_bin((HERE / 'rank15-observations-exp-v2.bin').read_bytes())
    bank = core.parse_can2((sdk / 'android-appbot/app/src/main/assets/dictation-candidates/'
                            'rank15-public-syllables-v2.bin').read_bytes())

    cmp_stats = {'normal': {'compared': 0, 'exact_sequence_equal': 0, 'same_length': 0},
                 'whisper_variant': {'compared': 0, 'exact_sequence_equal': 0, 'same_length': 0}}
    for r in exp['rows']:
        ri = r['rate_index']
        if ri not in FINALS_RATES:
            continue
        codes = link_codes(cp_index[r['codepoint']], r['mode_index'], FINALS_RATES[ri])
        key = ('normal', 'whisper_variant')[r['mode_index']]
        cmp_stats[key]['compared'] += 1
        cmp_stats[key]['exact_sequence_equal'] += int(codes == r['codes'])
        cmp_stats[key]['same_length'] += int(len(codes) == len(r['codes']))

    basic = [ord(c) for c in core.BASIC_TABLE]
    bank_cps = {r['codepoint'] for r in bank}
    exp_cps = {r['codepoint'] for r in exp['rows']}
    finals_set = set(finals_cps)
    all_modern = set(range(0xAC00, 0xAC00 + 11172))
    cv_cps = {ord(c) for c in core.CV_TABLE}
    result = {
        'schema': 'rank15-finals-crosscheck-v1',
        'scope': 'synthetic-only separate bundle cross-check; not recognition',
        'finals_bundle': {
            'file': FINALS_REL, 'sha256': FINALS_SHA, 'bytes': len(raw),
            'labels': manifest['labels'], 'training_links': manifest['training_links'],
            'feature_objects': manifest['feature_objects'], 'pcm_objects': manifest['pcm_objects'],
            'modes': ['normal', 'whisper_variant'], 'rates': ['1', '1.5', '3'],
            'run_id': manifest.get('run_id'), 'source_head': manifest.get('source_head'),
        },
        'cross_bundle_sequence_parity_on_shared_keys': cmp_stats,
        'shared_keys_definition': 'experimental labels 2,637 x 2 modes x rates {1, 1.5, 3} = 15,822 links',
        'coverage_with_finals_bundle': {
            'elementary_basic_table_3192': {
                'covered_by_wk15can2': sum(1 for cp in basic if cp in bank_cps),
                'additional_covered_by_exp_or_finals': sum(1 for cp in basic if cp in exp_cps or cp in finals_set),
                'covered_by_finals_alone_coda_forms': sum(1 for cp in basic if cp not in cv_cps and cp in finals_set),
                'covered_union': sum(1 for cp in basic if cp in bank_cps or cp in exp_cps or cp in finals_set),
            },
            'all_modern_11172': {
                'covered_by_wk15can2': len(bank_cps),
                'covered_by_finals_alone': len(finals_set),
                'covered_union_wk15can2_plus_finals': len(bank_cps | finals_set),
                'covered_union_plus_exp': len(bank_cps | finals_set | exp_cps),
            },
        },
    }
    out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(result['cross_bundle_sequence_parity_on_shared_keys'], indent=2))
    print(json.dumps(result['coverage_with_finals_bundle'], indent=2))
    print('wrote', out_path)


if __name__ == '__main__':
    main()
