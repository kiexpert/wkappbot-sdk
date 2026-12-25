"""Actual fixture edge tests, explicit roots and source WAV required."""
import argparse,copy,json
from pathlib import Path
import jsonschema
from pipeline_v3 import Pipeline,configure_dependencies
def main():
 p=argparse.ArgumentParser()
 for k in ('feature-deps','pilot-deps','routing-deps','db','source'):p.add_argument('--'+k,type=Path,required=True)
 a=p.parse_args();configure_dependencies(a.feature_deps,a.pilot_deps,a.routing_deps)
 schema=json.loads(Path(__file__).with_name('packet.schema.json').read_text())
 first=Pipeline(a.db);source=a.source
 x=first.process(source,0,mode='ordinary',language='ko',lane=2)
 assert x['group']['label']=='unresolved' and x['asr_review']['status']=='NOT_RUN'
 y=first.process(source,1000,mode='whisper',language='ko',lane=2,group_confident=True)
 assert y['group']['label']=='화자 1' and y['candidate_search']['reason']=='whisper_domain_not_calibrated' and y['raw_shorthand']
 z=first.process(source,2000,mode='ordinary',language='ko',lane=9,group_confident=True)
 assert z['group']['label']=='화자 2'
 first.router.close();second=Pipeline(a.db)
 q=second.process(source,0,mode='ordinary',language='ko',lane=9,group_confident=True)
 assert q['group']['label']=='화자 1'
 assert q['group']['identity'] is None and not q['group']['confidence_verified']
 for item in (x,y,z,q):jsonschema.validate(item,schema)
 for key,value in [('accepted_text','fixture'),('automatic_commit',True),('spatial',{'status':'not_measured','x':1}),('group',{'label':'fixture','identity':'fixture','basis':'caller_group_hint_unverified','confidence_verified':True})]:
  bad=copy.deepcopy(q);bad[key]=value
  try:jsonschema.validate(bad,schema)
  except jsonschema.ValidationError:pass
  else:raise AssertionError('unexpected unsafe packet acceptance')
 second.router.close()
 print('edge tests PASS: unverified lane, synthetic whisper fallback, new session reset, invalid packet rejection')
if __name__=='__main__':main()
