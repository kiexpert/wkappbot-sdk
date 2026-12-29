"""Fail closed if a registered research test lacks an explicit CI or asset route."""
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WF = ROOT / '.github/workflows'
TEMPO = ROOT / 'experiments/tempo-pattern-search'
ASSET_TESTS = {
    'experiments/anonymous-speaker-study/continuity_test.py': (
        'experiments/anonymous-speaker-study/CONTINUITY.md',
        'python continuity_test.py --study',
        'licensed public Korean parquet; actual holdout, not toy continuity test'),
    'experiments/dictation-v3-pipeline/test_packet_edges.py': (
        'experiments/dictation-v3-pipeline/README.md',
        'python test_packet_edges.py --feature-deps',
        'approved DB, pinned dependency roots and authorized short WAV'),
    'experiments/dictation-v3-pipeline/integration_test.py': (
        'experiments/dictation-v3-pipeline/README.md',
        'python integration_test.py',
        'approved DB, pinned ordinary/whisper/noise/public audio; optional pinned ASR'),
}


def explicit_scripts(workflow, cwd):
    """Recognize current unquoted direct Python invocations, not comments/mentions."""
    lines = re.findall(r'(?m)^\s*(?:- run:\s*)?(?:python3?|/tmp/wk-(?:token|anonymous-test)-venv/bin/python)\s+([^\s]+\.py)(?=\s|$)', workflow)
    return {(cwd / f).resolve().relative_to(ROOT).as_posix() for f in lines}


def scripted_tests(workflow, script=None):
    """Tests run by the Rank15 suite script, counted only while the workflow runs that script."""
    name = '.github/workflows/scripts/run-rank15-exact-tests.sh'
    if not re.search(r'(?m)^\s*(?:- )?run:\s*bash ' + re.escape(name) + r'\s*$', workflow):
        return set()
    if script is None:
        script = (ROOT / name).read_text(encoding='utf-8')
    folders = dict(re.findall(r'(?m)^(\w+)="\$PWD/(experiments/[^"]+)"$', script))
    folders['PWD'] = '.'
    calls = re.findall(r'(?m)^\s*"\$py" "\$(\w+)/([^"]+\.py)"', script)
    # A C++ test needs both compile and actual execution.
    for line, output in re.findall(r'(?m)^\s*(g\+\+ [^\n]*) -o "\$tmp/([^"]+)"$', script):
        if re.search(r'(?m)^\s*"\$tmp/' + re.escape(output) + r'"(?: |$)', script):
            calls += re.findall(r'"\$(\w+)/(test[^"/]*\.cpp)"', line)
    return {(ROOT / folders[var] / path).resolve().relative_to(ROOT).as_posix() for var, path in calls}


def main():
    tempo = (WF / 'tempo-pattern-search.yml').read_text(encoding='utf-8')
    tts = (WF / 'pronunciation-tts-experiment.yml').read_text(encoding='utf-8')
    roots = {name for text in (tempo, tts)
             for name in re.findall(r"(?m)^\s*- 'experiments/([^/]+)/\*\*'\s*$", text)}
    discovered = set()
    for name in roots:
        for p in (ROOT / 'experiments' / name).rglob('*'):
            if p.is_file() and re.fullmatch(r'(?:test[^/]*|[^/]*_test)\.(?:py|cpp|sh|ps1)', p.name):
                discovered.add(p.relative_to(ROOT).as_posix())
    covered = explicit_scripts(tempo, TEMPO) | explicit_scripts(tts, ROOT / 'experiments/pronunciation-tts')
    # Native test needs both compile and actual execution.
    if (re.search(r'(?m)^\s*g\+\+[^\n]*\btest\.cpp\s+-o\s+/tmp/tempo-pattern-test\s*$', tempo)
            and re.search(r'(?m)^\s*/tmp/tempo-pattern-test\s*$', tempo)):
        covered.add('experiments/tempo-pattern-search/test.cpp')
    scripted = scripted_tests(tempo)
    # Control: a test that the suite script stops naming must be reported again.
    script = (WF / 'scripts/run-rank15-exact-tests.sh').read_text(encoding='utf-8')
    for test in (scripted & discovered) - covered:
        without = '\n'.join(line for line in script.splitlines() if '/' + Path(test).name not in line)
        if test not in discovered - covered - scripted_tests(tempo, without):
            raise AssertionError(f'a test missing from the suite script was not reported: {test}')
    covered |= scripted
    for path, (doc, command, reason) in ASSET_TESTS.items():
        if path not in discovered or command not in (ROOT / doc).read_text(encoding='utf-8'):
            raise AssertionError(f'stale asset-test contract: {path}')
        print(f'ASSET-DEPENDENT: {path}: {reason}; command: {doc}')
    omitted = discovered - covered - ASSET_TESTS.keys()
    if omitted:
        raise AssertionError('unrouted research tests: ' + ', '.join(sorted(omitted)))
    print(f'Research test inventory PASS: {len(discovered & covered)} explicit CI, {len(ASSET_TESTS)} explicitly asset-dependent')


if __name__ == '__main__':
    main()
