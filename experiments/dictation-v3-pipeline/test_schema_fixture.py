"""Asset-free CI smoke: example schema, unsafe mutations, CLI help without research deps."""
import copy,hashlib,json,subprocess,sys
from pathlib import Path
import jsonschema
root=Path(__file__).resolve().parent
schema=json.loads((root/'packet.schema.json').read_text());packet=json.loads((root/'example.packet.json').read_text())
jsonschema.validate(packet,schema)
assert packet['evidence']['input_kind']=='illustrative_schema_fixture'
assert packet['reference_db_sha256']=='0'*64 and packet['asr_review']['text'] is None and packet['candidate_search']['candidates']==[]
for field,value in [('accepted_text','fixture'),('automatic_commit',True),('spatial',{'status':'not_measured','x':1}),('group',{'label':'fixture','identity':'fixture','basis':'caller_group_hint_unverified','confidence_verified':True}),('raw_audio','forbidden'),('device_id','forbidden')]:
 bad=copy.deepcopy(packet);bad[field]=value
 try:jsonschema.validate(bad,schema)
 except jsonschema.ValidationError:pass
 else:raise AssertionError('unsafe mutation accepted: '+field)
pins=json.loads((root/'dependency-pins.json').read_text())
files=set()
for role,info in pins.items():
 for rel,digest in info['files'].items():
  path=root/'portable-deps'/role/rel
  assert hashlib.sha256(path.read_bytes()).hexdigest()==digest
  files.add(path.resolve())
assert files=={p.resolve() for p in (root/'portable-deps').rglob('*.py')} and len(files)==12
subprocess.run([sys.executable,str(root/'pipeline_v3.py'),'--help'],check=True,capture_output=True,text=True)
print('asset-free fixture/schema/12 dependency pins/CLI help PASS')
