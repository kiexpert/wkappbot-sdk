#!/usr/bin/env python3
"""Compare WK Shorthand C++ parity JSON against the Python reference (py_ref.json).

Checks the same 27 fields x 36 runs = 972 checks as the JS-vs-Python parity gate.
Usage:
  compare_parity.py <py_ref.json> <cpp_parity.json> [--json-out report.json] [--py-timing py.json] [--js-timing js.json]
"""
import json
import math
import sys

# CI guard: a bare runner runs this file with no arguments (and without numpy) -> safe exit 0.
if __name__ == '__main__' and len(sys.argv) == 1:
    print('compare_parity.py: no-argument run skipped (needs <py_ref.json> <cpp_parity.json>); see README.md')
    sys.exit(0)

FIELDS = [
    'raw_candidates', 'accepted', 'rejected_votes', 'echo_suppressed', 'bootstrap_accepts',
    'expired_ttl', 'expired_cap', 'expired_echo', 'cap_hit_events', 'peak_tracks', 'mean_tracks',
    'peak_echoes', 'mean_echoes', 'peak_total', 'n_theta_frames',
    'accepted_times', 'rejected_times', 'echo_times', 'echo_delay_ms', 'echo_parent_t',
    'votes_all', 'votes_accepted', 'votes_rejected', 'accepted_votes', 'accepted_bootstrap',
    'nl_raw_ghost', 'nl_acc_ghost',
]


def val_eq(a, b, tol=1e-9):
    if isinstance(a, bool) or isinstance(b, bool):
        return bool(a) == bool(b)
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return abs(float(a) - float(b)) <= tol
    return a == b


def arr_eq(a, b, tol=1e-9):
    if a is None or b is None or len(a) != len(b):
        return False
    for x, y in zip(a, b):
        if isinstance(x, bool) or isinstance(y, bool):
            if bool(x) != bool(y):
                return False
        elif isinstance(x, (int, float)) and isinstance(y, (int, float)):
            if abs(float(x) - float(y)) > tol:
                return False
        elif x != y:
            return False
    return True


def main():
    args = sys.argv[1:]
    if len(args) < 2:
        print(__doc__)
        return 2
    py_path, cpp_path = args[0], args[1]
    json_out = None
    py_timing = None
    js_timing = None
    i = 2
    while i < len(args):
        if args[i] == '--json-out':
            json_out = args[i + 1]; i += 2
        elif args[i] == '--py-timing':
            py_timing = args[i + 1]; i += 2
        elif args[i] == '--js-timing':
            js_timing = args[i + 1]; i += 2
        else:
            i += 1
    ref = json.load(open(py_path, encoding='utf-8'))
    cpp = json.load(open(cpp_path, encoding='utf-8'))

    total_checks = 0
    total_miss = 0
    runs_with_diff = 0
    report = []
    cpp_total_ms = 0.0
    audio_total_s = 0.0
    for name, entry in ref['samples'].items():
        centry = cpp['samples'].get(name)
        if centry is None:
            print('MISSING sample in cpp json:', name)
            total_miss += 1
            continue
        for cname in ref['configs']:
            py = entry['configs'][cname]
            cc = centry['configs'].get(cname)
            diffs = []
            if cc is None:
                diffs.append('missing config in cpp json')
                total_miss += 27
            else:
                for f in FIELDS:
                    total_checks += 1
                    a = py.get(f)
                    b = cc.get(f)
                    if isinstance(a, list) or isinstance(b, list):
                        ok = arr_eq(a, b)
                    else:
                        ok = val_eq(a, b)
                    if not ok:
                        total_miss += 1
                        if isinstance(a, list) or isinstance(b, list):
                            la = len(a) if isinstance(a, list) else None
                            lb = len(b) if isinstance(b, list) else None
                            extra = ''
                            if la == lb and la is not None:
                                for k, (x, y) in enumerate(zip(a, b)):
                                    if not val_eq(x, y):
                                        extra = f' first_diff[{k}]: py={x} cpp={y}'
                                        break
                            diffs.append(f'{f}: py.len={la} cpp.len={lb}{extra}')
                        else:
                            diffs.append(f'{f}: py={a} cpp={b}')
                cpp_total_ms += float(cc.get('compute_ms', 0.0))
                audio_total_s += float(cc.get('audio_s', 0.0))
            if diffs:
                runs_with_diff += 1
            rtf = cc.get('rtf', None) if cc else None
            report.append({
                'sample': name, 'config': cname,
                'accepted': cc.get('accepted') if cc else None,
                'compute_ms': cc.get('compute_ms') if cc else None,
                'rtf': rtf, 'diffs': diffs,
            })
            mark = 'DIFF' if diffs else 'OK  '
            print(f"{mark} {name:<13} {cname:<19} acc={str((cc or {}).get('accepted', '?')):>4} "
                  f"compute={(cc or {}).get('compute_ms', 0):8.3f}ms rtf={rtf if rtf is not None else float('nan'):.6f}")
            for d in diffs:
                print('       ' + d)

    print(f"\nPARITY SUMMARY: {len(report)} runs, checks={total_checks}, mismatched={total_miss}, runs_with_diff={runs_with_diff}")
    summary = {
        'schema': 'wk-shorthand-cpp-parity-report-v1',
        'runs': len(report),
        'checks': total_checks,
        'mismatched': total_miss,
        'runs_with_diff': runs_with_diff,
        'cpp_total_compute_ms': round(cpp_total_ms, 3),
        'audio_total_s': round(audio_total_s, 3),
        'cpp_avg_rtf': round(cpp_total_ms / 1000.0 / audio_total_s, 6) if audio_total_s > 0 else None,
        'runs_detail': report,
    }
    if py_timing and js_timing:
        try:
            p = json.load(open(py_timing, encoding='utf-8'))
            j = json.load(open(js_timing, encoding='utf-8'))
            py_ms = float(p.get('total_compute_ms', 0.0))
            js_ms = float(j.get('total_compute_ms', 0.0))
            summary['py_total_compute_ms'] = round(py_ms, 3)
            summary['js_total_compute_ms'] = round(js_ms, 3)
            summary['cpp_vs_py_speedup'] = round(py_ms / cpp_total_ms, 2) if cpp_total_ms > 0 else None
            summary['cpp_vs_js_speedup'] = round(js_ms / cpp_total_ms, 2) if cpp_total_ms > 0 else None
            print(f"SPEED: cpp {cpp_total_ms:.2f} ms | python {py_ms:.2f} ms ({py_ms / cpp_total_ms:.1f}x slower) | js {js_ms:.2f} ms ({js_ms / cpp_total_ms:.1f}x slower)")
        except Exception as e:  # noqa: BLE001
            print('timing compare skipped:', e)
    if json_out:
        with open(json_out, 'w', encoding='utf-8') as f:
            json.dump(summary, f, ensure_ascii=False, indent=2)
        print('report written:', json_out)
    return 1 if total_miss else 0


if __name__ == '__main__':
    sys.exit(main())
