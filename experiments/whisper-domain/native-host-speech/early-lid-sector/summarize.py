"""Aggregate existing completed metrics, no new model calls."""
import json,pathlib,statistics
p=pathlib.Path(__file__).with_name('report.json')
r=json.loads(p.read_text()); rows=r['rows']
assert r['status']=='complete' and len(rows)==17
out={'classification':{},'decode':{}}
for ctx in ('192','1500'):
    result={}
    for split in ('dev','heldout','stress'):
        a=[x for x in rows if x['split']==split]
        pure=[x for x in a if x['group'] in ('ko','en')]
        result[split]={'conditions':len(a),'pure':len(pure),'correct_pure':sum(x['lid'][ctx]['decision']==x['group'] for x in pure),'wrong_pure':sum(x['lid'][ctx]['decision'] not in (x['group'],'abstain') for x in pure),'abstain_pure':sum(x['lid'][ctx]['decision']=='abstain' for x in pure),'abstain_all':sum(x['lid'][ctx]['decision']=='abstain' for x in a)}
    times=[x['lid'][ctx]['lid_ms'] for x in rows if 'lid_ms' in x['lid'][ctx]]
    result['actual_lid_count']=len(times);result['median_lid_ms']=statistics.median(times)
    result['min_lid_ms']=min(times);result['max_lid_ms']=max(times)
    out['classification'][ctx]=result
for group in ('ko','en','mixed'):
    a=[x for x in rows if x['split']=='heldout' and x['group']==group]
    assert len(a)==2
    o={}
    for mode in ('ko','en','auto'):
        d=[x['decode'][mode] for x in a]
        if any('errors' not in z for z in d):
            o[mode]={'status':'incomplete','failures':sum('errors' not in z for z in d)};continue
        ref=sum(z['ref'] for z in d); err=sum(z['errors'] for z in d)
        o[mode]={'ref':ref,'errors':err,'ratio':err/ref,'host_ms':sum(z['host_ms'] for z in d),'endpoints':sum(z['endpoints'] for z in d),'empty_spans':sum(z['empty_spans'] for z in d)}
    d=[x['decode'][x['lid']['192']['decision'] if x['lid']['192']['decision'] in ('ko','en') else 'ko'] for x in a]
    if all('errors' in z for z in d):
        ref=sum(z['ref'] for z in d); err=sum(z['errors'] for z in d)
        lid=sum(x['vad']['vad_ms']+x['lid']['192'].get('lid_ms',0) for x in a)
        o['modeled_policy']={'ref':ref,'errors':err,'ratio':err/ref,'classifier_ms':lid,'selected_decoder_ms':sum(z['host_ms'] for z in d),'sum_compute_ms':lid+sum(z['host_ms'] for z in d),'selected_modes':[x['lid']['192']['decision'] if x['lid']['192']['decision'] in ('ko','en') else 'ko' for x in a]}
    if all('errors' in x['decode'][m] for x in a for m in ('ko','en')):
        o['retrospective_oracle_errors']=sum(min(x['decode'][m]['errors'] for m in ('ko','en')) for x in a)
    out['decode'][group]=o
out['decode_attempts']=sum(len(x.get('decode',{})) for x in rows)
out['decode_completed']=sum('errors' in d for x in rows for d in x.get('decode',{}).values())
out['decode_endpoints']=sum(d.get('endpoints',0) for x in rows for d in x.get('decode',{}).values())
out['decode_empty_spans']=sum(d.get('empty_spans',0) for x in rows for d in x.get('decode',{}).values())
print(json.dumps(out,indent=2))
