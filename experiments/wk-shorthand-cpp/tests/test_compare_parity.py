#!/usr/bin/env python3
"""A config missing from the C++ JSON must be reported as DIFF, not crash compare_parity.py."""
import json
import subprocess
import sys
import tempfile
from pathlib import Path

tool = Path(__file__).resolve().parent.parent / 'tools' / 'compare_parity.py'
with tempfile.TemporaryDirectory() as d:
    ref = Path(d) / 'py_ref.json'
    cpp = Path(d) / 'cpp.json'
    ref.write_text(json.dumps({'configs': ['c1'], 'samples': {'s1': {'configs': {'c1': {}}}}}))
    cpp.write_text(json.dumps({'samples': {'s1': {'configs': {}}}}))
    run = subprocess.run([sys.executable, str(tool), str(ref), str(cpp)], capture_output=True, text=True)
ok = run.returncode == 1 and 'missing config in cpp json' in run.stdout and 'Traceback' not in run.stderr
print('compare_parity missing config:', 'PASS' if ok else 'FAIL\n' + run.stdout + run.stderr)
sys.exit(0 if ok else 1)
