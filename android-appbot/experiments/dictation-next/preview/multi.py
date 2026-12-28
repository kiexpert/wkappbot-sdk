import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python multi.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
"""Virtual capture-clock replay with a single real decoder worker.
Each input is an independently supplied source; no source separation claim.
"""
import math,numpy as np
from scheduling import FS,chars,tokens,ed,patch,low_energy
def run(sources,starts,decode,policy):
    if policy not in ('fixed-rr','adaptive-fair'):raise ValueError(policy)
    states=[]
    for i,(x,start) in enumerate(zip(sources,starts)):
        x=np.asarray(x,dtype=np.float32)
        states.append(dict(i=i,x=x,start=float(start),end=float(start)+len(x)/FS,
                  due=float(start)+(2. if policy=='fixed-rr' else 1.5),last_served=float(start),
                  events=[],final=None,quiet_skips=0,coalesced=0,raw=''))
    now=min(starts);cursor=0;ema=None;trace=[];max_ready=0;total_wall=0.;total_cpu=0.
    while any(s['final'] is None for s in states):
        finals=[s for s in states if s['final'] is None and s['end']<=now+1e-9]
        ready=[s for s in states if s['final'] is None and s['start']<=now and now<s['end'] and s['due']<=now+1e-9]
        max_ready=max(max_ready,len(finals)+len(ready))
        if finals:
            s=min(finals,key=lambda a:(a['end'],a['i']))
            text,wall,cpu=decode(s['i'],s['x'],'final')
            finish=now+wall;total_wall+=wall;total_cpu+=cpu
            s['final']=dict(text=text,start_s=now,finish_s=finish,wait_s=now-s['end'],delay_s=finish-s['end'],wall_s=wall,cpu_s=cpu,samples=len(s['x']))
            trace.append(dict(source=s['i'],kind='final',start=now,finish=finish))
            # Final priority is enforced at each dispatch, no final audio loss.
            now=finish;continue
        if not ready:
            times=[s['end'] for s in states if s['final'] is None]
            times +=[s['due'] for s in states if s['final'] is None and s['due']<s['end'] and s['due']>now+1e-9]
            future=[t for t in times if t>now+1e-9]
            if not future:raise RuntimeError('scheduler made no progress')
            now=min(future);continue
        if policy=='fixed-rr':
            s=min(ready,key=lambda a:(a['i']-cursor)%len(states));cursor=(s['i']+1)%len(states)
            latest=s['due']+2*math.floor(max(0,now-s['due'])/2)
            s['coalesced']+=round((latest-s['due'])/2);prefix_s=latest-s['start'];s['due']=latest+2.
        else:
            # Prefer least recently served among eligible active streams.
            s=max(ready,key=lambda a:(now-a['last_served'],now-a['due'],-a['i']))
            prefix_s=math.floor((now-s['start'])*10+1e-8)/10
            if now>s['due']+.1:s['coalesced']+=1
            if low_energy(s['x'][:round(prefix_s*FS)]):
                s['quiet_skips']+=1;s['due']=now+.5;continue
        stop=min(len(s['x']),round(prefix_s*FS))
        # Model sees only already available source PCM; no future and no padding.
        assert stop<=math.floor((now-s['start'])*FS+1e-5)+1
        text,wall,cpu=decode(s['i'],s['x'][:stop],'preview')
        finish=now+wall;total_wall+=wall;total_cpu+=cpu
        publish=finish<s['end'];edit=patch(s['raw'],text)
        s['events'].append(dict(prefix_s=stop/FS,start_s=now,finish_s=finish,wall_s=wall,cpu_s=cpu,publish=publish,raw=text,replace=edit,eligible_wait_s=now-max(s['start'],s['due']-2 if policy=='fixed-rr' else s['due'])))
        if publish:s['raw']=text
        s['last_served']=now
        if policy=='adaptive-fair':
            ema=wall if ema is None else .6*ema+.4*wall
            active=sum(a['start']<=now<a['end'] for a in states)
            # Budget shared compute, not a source count or UI display cap.
            interval=max(1.7,ema*max(1,active)/.72)
            s['due']=s['start']+prefix_s+interval
        trace.append(dict(source=s['i'],kind='preview',start=now,finish=finish,publish=publish))
        now=finish
    result=[]
    for s in states:
        pub=[e for e in s['events'] if e['publish']]
        visible=0.
        for j,e in enumerate(pub):
            if e['raw'].strip():visible+=(pub[j+1]['finish_s'] if j+1<len(pub) else s['end'])-e['finish_s']
        nonempty=[e for e in pub if e['raw'].strip()]
        first=nonempty[0]['finish_s']-s['start'] if nonempty else None
        times=[s['start']]+[e['finish_s'] for e in nonempty]+[s['end']]
        result.append(dict(source=s['i'],start=s['start'],seconds=len(s['x'])/FS,first_preview_s=first,
                            coverage=visible/(len(s['x'])/FS),max_no_update_gap_s=max(np.diff(times)),
                            published=len(nonempty),preview_jobs=len(s['events']),discarded=sum(not e['publish'] for e in s['events']),
                            quiet_skips=s['quiet_skips'],coalesced=s['coalesced'],events=s['events'],final=s['final']))
    capture_span=max(a['end'] for a in states)-min(starts)
    return dict(policy=policy,streams=result,dispatch=trace,capture_span_s=capture_span,total_wall_s=total_wall,
                worker_rtf=total_wall/capture_span,process_cpu_rtf=total_cpu/capture_span,max_ready_pending=max_ready,
                maximum_final_delay_s=max(s['final']['delay_s'] for s in result),
                mean_final_delay_s=float(np.mean([s['final']['delay_s'] for s in result])),
                streams_without_nonempty_preview=sum(s['first_preview_s'] is None for s in result))
