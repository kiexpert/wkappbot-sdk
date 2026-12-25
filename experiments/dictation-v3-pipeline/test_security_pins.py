"""Asset-free security regression: unpinned module never executes; counterfeit pins rejected."""
import json,shutil,sys,tempfile
from pathlib import Path
from pipeline_v3 import configure_dependencies,verified_asr_spec,verified_db_bytes,approved_pins
root=Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as td:
    tmp=Path(td);deps=tmp/'deps';shutil.copytree(root/'portable-deps',deps,ignore=shutil.ignore_patterns('__pycache__'))
    marker=tmp/'sentinel-executed';malicious=deps/'feature'/'numpy.py'
    malicious.write_text(f'from pathlib import Path\nPath({str(marker)!r}).write_text("EXECUTED")\n')
    path_before=list(sys.path);modules_before=set(sys.modules)
    try:configure_dependencies(deps/'feature',deps/'pilot',deps/'routing')
    except ValueError as e:assert 'inventory mismatch' in str(e)
    else:raise AssertionError('unpinned source accepted')
    assert not marker.exists() and sys.path==path_before and set(sys.modules)==modules_before
    malicious.unlink()
    sys.path.insert(0,str(deps/'feature'))
    try:
        try:configure_dependencies(deps/'feature',deps/'pilot',deps/'routing')
        except ValueError as e:assert 'already on Python import path' in str(e)
        else:raise AssertionError('caller root on import path accepted')
    finally:sys.path[:]=path_before
    p=deps/'routing'/'routing_contract.py';p.write_text(p.read_text()+'\n# changed\n')
    try:configure_dependencies(deps/'feature',deps/'pilot',deps/'routing')
    except ValueError as e:assert 'changed pinned dependency' in str(e)
    else:raise AssertionError('modified pinned source accepted')
    assert not marker.exists() and sys.path==path_before
    # Caller cannot create a new approved checkpoint spec by naming the model and providing own hashes.
    counterfeit=tmp/'spec.json';x=approved_pins()['asr'];x['file_hashes']={k:'0'*64 for k in x['file_hashes']};counterfeit.write_text(json.dumps(x))
    try:verified_asr_spec(counterfeit)
    except ValueError as e:assert 'unapproved' in str(e)
    else:raise AssertionError('caller-supplied ASR spec trusted')
    assert verified_asr_spec()['model']=='sherpa-onnx-zipformer-korean-2024-06-24'
    bad_db=tmp/'counterfeit.db';bad_db.write_bytes(b'SQLite format 3\x00 fake')
    try:verified_db_bytes(bad_db)
    except ValueError as e:assert 'unapproved' in str(e)
    else:raise AssertionError('caller-supplied DB trusted')
print('security pins PASS: unpinned sentinel unexecuted; modified file, counterfeit spec, counterfeit DB rejected')
