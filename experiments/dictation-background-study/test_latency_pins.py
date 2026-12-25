import hashlib,sys,tempfile
from pathlib import Path
from latency_study import APPROVED_V3_FILES,load_approved_v3

# Validate rejection without executing caller code; all fixtures are text-only inert data.
with tempfile.TemporaryDirectory() as td:
 root=Path(td)
 for name in APPROVED_V3_FILES:
  (root/name).write_text('invalid fixture, never execute')
 try:load_approved_v3(root)
 except ValueError as e:assert 'pipeline_v3.py' in str(e)
 else:raise AssertionError('unapproved code accepted')
 assert 'pipeline_v3' not in sys.modules
assert list(APPROVED_V3_FILES.values())[0]!='264e748db589b1372eac51fe3fded9dc2209bd1a648b2298d7a99f93f62c88d3'
# Optional integration check: exact source and pin manifests are required together.
if len(sys.argv)>1:
 src=Path(sys.argv[1]).resolve()
 with tempfile.TemporaryDirectory() as td:
  root=Path(td)
  for name in APPROVED_V3_FILES:
   data=(src/name).read_bytes();assert hashlib.sha256(data).hexdigest()==APPROVED_V3_FILES[name]
   (root/name).write_bytes(data)
  for name in ('dependency-pins.json','approved-reference-pins.json'):
   p=root/name;data=p.read_bytes();p.write_bytes(data+b'\n')
   try:load_approved_v3(root)
   except ValueError as e:assert name in str(e)
   else:raise AssertionError('changed reference metadata accepted')
   assert 'pipeline_v3' not in sys.modules
   p.write_bytes(data)
  if len(sys.argv)>2:
   code=root/'pipeline_v3.py';approved=code.read_bytes();legacy=Path(sys.argv[2]).read_bytes()
   assert hashlib.sha256(legacy).hexdigest()=='264e748db589b1372eac51fe3fded9dc2209bd1a648b2298d7a99f93f62c88d3'
   code.write_bytes(legacy)
   try:load_approved_v3(root)
   except ValueError as e:assert 'pipeline_v3.py' in str(e)
   else:raise AssertionError('historic vulnerable implementation accepted')
   assert 'pipeline_v3' not in sys.modules
   code.write_bytes(approved)
  v3,snapshot=load_approved_v3(root)
  assert Path(v3.__file__).parent!=root and v3.V=='3.0.0-research'
  assert v3.approved_pins()['reference_label_count']==399
  snapshot.cleanup()
print('benchmark code and reference pin manifest checks PASS')
