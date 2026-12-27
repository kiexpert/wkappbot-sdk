"""Parity probe: regenerate already-covered syllables with the WASM eSpeak-NG
generator and compare
  (a) the NumPy rank15 sketch with the repository's pure-Python port
      (experiments/pronunciation-rank15-subset/rank15_subset.py), and
  (b) our synthesized sequences with the already packaged WK15CAN2 bank rows.

Usage: python3 probe_parity.py <wkappbot-sdk-path> [count] [--output parity-probe.json]
No arguments beyond the SDK path -> probes 24 deterministic syllables spread
over the 619 labels in the pinned bank (every rate/mode key that exists there).
The bank and the repo recipe are only read.
"""
import importlib.util
import json
import os
import pathlib
import struct
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
try:
    import rank15_core as core  # noqa: E402
except ImportError as _core_error:  # numpy absent on a bare runner: still allow no-arg usage
    core = None
    CORE_IMPORT_ERROR = _core_error
else:
    CORE_IMPORT_ERROR = None

NODE = os.environ.get('NODE', 'node')
FFMPEG = os.environ.get('FFMPEG', 'ffmpeg')


def load_recipe(sdk):
    path = pathlib.Path(sdk) / 'experiments/pronunciation-rank15-subset/rank15_subset.py'
    spec = importlib.util.spec_from_file_location('rank15_recipe', path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def synth_wav(voice, text, speed='160'):
    p = subprocess.run([NODE, str(HERE / 'espeak_wasm.mjs'), voice, text, speed],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=60)
    if not p.stdout:
        raise RuntimeError('empty wav: ' + p.stderr.decode(errors='replace'))
    return p.stdout


def wav_to_pcm16k(wav):
    p = subprocess.run([FFMPEG, '-nostdin', '-v', 'error', '-i', 'pipe:0', '-ac', '1', '-ar', '16000',
                        '-c:a', 'pcm_s16le', '-f', 's16le', 'pipe:1'],
                       input=wav, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=60)
    return p.stdout


def atempo(pcm, rate):
    if rate == '1':
        return pcm
    p = subprocess.run([FFMPEG, '-nostdin', '-v', 'error', '-f', 's16le', '-ar', '16000', '-ac', '1',
                        '-i', 'pipe:0', '-af', core.ATEMPO[rate], '-ar', '16000', '-ac', '1',
                        '-c:a', 'pcm_s16le', '-f', 's16le', 'pipe:1'],
                       input=pcm, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=60)
    return p.stdout


def main():
    if len(sys.argv) < 2 or sys.argv[1].startswith('-'):
        print('usage: python3 probe_parity.py <wkappbot-sdk-path> [count] [--output parity-probe.json]')
        return
    if core is None:
        raise SystemExit(f'rank15_core is unavailable ({CORE_IMPORT_ERROR}); install numpy first (pip install numpy)')
    sdk = pathlib.Path(sys.argv[1])
    count = 24
    out_path = HERE / 'parity-probe.json'
    args = sys.argv[2:]
    if '--output' in args:
        i = args.index('--output'); out_path = pathlib.Path(args[i + 1]); del args[i:i + 2]
    if args:
        count = int(args[0])
    recipe = load_recipe(sdk)
    bank = core.parse_can2((sdk / 'android-appbot/app/src/main/assets/dictation-candidates/'
                            'rank15-public-syllables-v2.bin').read_bytes())
    by_key = {(r['codepoint'], r['mode_index'], r['rate_index']): r for r in bank}
    labels = sorted({r['codepoint'] for r in bank})
    step = max(1, len(labels) // count)
    chosen = labels[::step][:count]
    stats = {
        'schema': 'rank15-parity-probe-v1',
        'scope': 'synthetic-only cross-check of the WASM eSpeak-NG generator against the packaged bank; not recognition',
        'generator': 'npm espeak-ng@1.0.2 WASM (reports eSpeak NG 1.52-dev), voices ko and ko+whisper, speed 160 pitch 50, ffmpeg n9.0.2',
        'labels_probed': len(chosen),
        'sketch_python_port_vs_numpy': {'compared': 0, 'equal': 0},
        'bank_sequence_comparison': {
            'max_codes_compared': 0,
            'full_sequence_equal': 0,
            'by_mode': {m: {'compared': 0, 'full_equal': 0, 'mean_code_position_agreement': None}
                        for m in core.VOICES},
        },
    }
    agree_sum = {m: 0.0 for m in core.VOICES}
    details = []
    for cp in chosen:
        ch = chr(cp)
        for mode_name, voice in core.VOICES.items():
            wav = synth_wav(voice, ch)
            raw = wav_to_pcm16k(wav)
            base = bytes(6400) + raw + bytes(6400)
            for ri, rate in enumerate(core.RATES):
                x = atempo(base, rate)
                codes_np = core.sketch(x)
                py_blob = recipe.sketch(x)
                codes_py = list(struct.unpack('<' + 'H' * (len(py_blob) // 2), py_blob))
                stats['sketch_python_port_vs_numpy']['compared'] += 1
                stats['sketch_python_port_vs_numpy']['equal'] += int(codes_np == codes_py)
                key = (cp, core.MODE_INDEX[mode_name], ri)
                if key not in by_key:
                    continue
                ref = by_key[key]['codes']
                same = codes_np == ref
                bm = stats['bank_sequence_comparison']['by_mode'][mode_name]
                bm['compared'] += 1
                bm['full_equal'] += int(same)
                n = max(len(codes_np), len(ref))
                pos_agree = sum(1 for i in range(n) if i < len(codes_np) and i < len(ref)
                                and codes_np[i] == ref[i]) / n
                agree_sum[mode_name] += pos_agree
                details.append({'spelling': ch, 'mode': mode_name, 'rate': rate,
                                'our_codes': len(codes_np), 'bank_codes': len(ref),
                                'full_equal': same, 'position_agreement': round(pos_agree, 3)})
    bc = stats['bank_sequence_comparison']
    bc['max_codes_compared'] = sum(bm['compared'] for bm in bc['by_mode'].values())
    bc['full_sequence_equal'] = sum(bm['full_equal'] for bm in bc['by_mode'].values())
    for m, bm in bc['by_mode'].items():
        bm['mean_code_position_agreement'] = round(agree_sum[m] / bm['compared'], 4) if bm['compared'] else None
    stats['details'] = details
    out_path = out_path if out_path.is_absolute() else HERE / out_path
    out_path.write_text(json.dumps(stats, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({k: stats[k] for k in ('labels_probed', 'sketch_python_port_vs_numpy', 'bank_sequence_comparison')},
                     ensure_ascii=False, indent=2))
    print('wrote', out_path)


if __name__ == '__main__':
    main()
