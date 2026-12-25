import json
from pathlib import Path
p=Path(__file__).parent
x=json.loads((p/'noise-matched-report.json').read_text())
expected={'bus_10dB':(54,79),'bus_0dB':(35,54),'bus_-5dB':(21,42),'fan_10dB':(68,89),'fan_0dB':(33,63),'fan_-5dB':(10,24)}
for k,v in expected.items():
 a=x[k]['summary'];assert a['matched']['n']==96
 assert a['clean']['rerank_rank']['top1_guaranteed']==0
 assert (a['matched']['rerank_rank']['top1_guaranteed'],a['matched']['rerank_rank']['top5_guaranteed'])==v
for mode in ['clean','matched']:
 a=x['clean_control']['summary'][mode]['rerank_rank'];assert (a['top1_guaranteed'],a['top5_guaranteed'])==(91,95)
for n in ('bus_noise_only','fan_noise_only'):
 for row in x[n]:
  assert not row['clean']['recognized'] and not row['matched']['recognized']
print('noise candidate aggregate evidence checks PASS; no ASR or VAD claim')
