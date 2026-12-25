"""Actual host foreground/review worker integration. Existing fixture files only."""
import argparse, collections, concurrent.futures, heapq, json, time
from pathlib import Path
from latency_study import load_approved_v3, APPROVED_V3_FILES
from review_scheduler import ReviewScheduler, Ticket

def now(): return time.perf_counter_ns()
def stats(values):
    import numpy as np
    return {f'p{p}_ms':round(float(np.percentile(values,p)),3) for p in (50,95,99)} | {'max_ms':round(max(values),3),'n':len(values)}

def run(v3, pipeline, fixtures, asynchronous, inject_failure=False, capacity=4, interval_ms=5, additional_contexts=()):
    """Arrival times are externally scheduled finished-file availability, not live capture."""
    origin=now()
    at=lambda:(now()-origin)/1e6
    ledger={}; completed={}; ready=[]; raw_lat=[]; done_lat=[]; deferred=0; retries=0; failures=0; stale_rejected=0; stale={}
    contexts=(pipeline,*additional_contexts)
    scheduler=ReviewScheduler(capacity,len(contexts) if asynchronous else 1)
    def raw(i):
        path,mode,kind=fixtures[i]
        token=v3.old_token(v3.inspect_audio(path))
        arrival=i*interval_ms
        entry=scheduler.submit(Ticket(i,token,0,arrival),round(at())) if asynchronous else None
        ledger[i]=entry
        ready.append(i);raw_lat.append(at()-arrival)
        return token
    def review(i,token,context=pipeline):
        path,mode,kind=fixtures[i]
        q=context.process(path,i*2000,mode,'clean_hint','ko',fixture=kind)
        assert q['accepted_text'] is None and q['automatic_commit'] is False and not q['asr_review']['accepted']
        assert q['raw_shorthand']==token
        return (q['candidate_search']['status'],q['asr_review']['status'],q['asr_review']['text'])
    if not asynchronous:
        for i in range(len(fixtures)):
            time.sleep(max(0,(i*interval_ms-at())/1000))
            token=raw(i);completed[i]=review(i,token);done_lat.append(at()-i*interval_ms)
    else:
        futures={}
        next_i=0
        def invoke(e,context):
            if inject_failure and e.ticket.segment==2 and e.ticket.segment not in stale:
                raise RuntimeError('intentional worker failure before review')
            return review(e.ticket.segment,e.ticket.raw,context)
        from contextlib import ExitStack
        with ExitStack() as stack:
            executors=[stack.enter_context(concurrent.futures.ThreadPoolExecutor(max_workers=1)) for _ in contexts]
            available=list(range(len(contexts)))
            while next_i<len(fixtures) or futures or len(completed)<len(fixtures):
                if next_i<len(fixtures) and at()>=next_i*interval_ms:
                    raw(next_i)
                    deferred+=ledger[next_i].state=='DEFERRED_UNRESOLVED'
                    next_i+=1
                for f,(e,slot) in list(futures.items()):
                    if not f.done():continue
                    del futures[f];available.append(slot);i=e.ticket.segment
                    try: result=f.result()
                    except RuntimeError:
                        if not (inject_failure and i==2 and i not in stale):raise
                        stale[i]=e;ledger[i]=scheduler.fail(e);failures+=1
                    else:
                        ledger[i]=scheduler.complete(e,round(at()));completed[i]=result;done_lat.append(at()-i*interval_ms)
                for i,e in ledger.items():
                    if scheduler.occupied>=capacity: break
                    if e.state=='DEFERRED_UNRESOLVED':
                        ledger[i]=scheduler.retry(e);retries+=1
                for e in scheduler.dispatch():
                    i=e.ticket.segment;ledger[i]=e
                    if i in stale:
                        try:scheduler.complete(stale[i],round(at()))
                        except ValueError:stale_rejected+=1
                        else:raise AssertionError('stale attempt completed')
                    slot=available.pop(0)
                    futures[executors[slot].submit(invoke,e,contexts[slot])]=(e,slot)
                if next_i==len(fixtures) and not futures and len(completed)!=len(fixtures):raise AssertionError('unresolved stranded')
                if next_i>=len(fixtures) or at()<next_i*interval_ms:time.sleep(.0007)
        assert scheduler.occupied==0 and all(e.state=='REVIEW_ONLY' for e in ledger.values())
    assert ready==list(range(len(fixtures))) and len(completed)==len(fixtures)
    return dict(raw_ready=stats(raw_lat),review_end_to_end=stats(done_lat),makespan_ms=round(at(),3),max_queue_plus_active=scheduler.max_occupied if asynchronous else 1,arrival_deferred=deferred,requeues=retries,worker_failures=failures,stale_attempts_rejected=stale_rejected,dropped=len(fixtures)-len(completed),unresolved_at_end=0,accepted=0,foreground_order_preserved=True,completed=len(completed),review_status_counts=dict(collections.Counter(x[1] for x in completed.values()))),completed

def main():
    p=argparse.ArgumentParser()
    for k in ('v3','db','normal','fast','whisper','bus','fan','asr-model','asr-spec','output'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args()
    v3,snapshot=load_approved_v3(a.v3)
    t=now();v3.configure_dependencies(a.v3/'portable-deps/feature',a.v3/'portable-deps/pilot',a.v3/'portable-deps/routing')
    asr=v3.ASRReview(a.asr_model,a.asr_spec)
    pipeline=v3.Pipeline(a.db,a.normal,a.bus,a.fan,asr,a.whisper)
    setup_ms=(now()-t)/1e6
    normal=v3.load(a.normal,'normal')
    def get(root,name):
        return {r['text']:root/r['wav'] for line in (root/name).read_text().splitlines() for r in [json.loads(line)]}
    fast=get(a.fast,'fast.jsonl');whisper=get(a.whisper,'whisper.jsonl')
    fixtures=[]
    for i in range(0,399,33):
        text,path=normal[i]
        fixtures.extend([(path,'ordinary','synthetic_tts_fixture'),(fast[text],'ordinary','existing_pcm_mixture_fixture'),(whisper[text],'whisper','synthetic_tts_fixture')])
    # Existing fast fixture is retimed synthetic, not a literal noise mixture; retain explicit aggregate provenance.
    fixtures=[(p,m,'synthetic_tts_fixture') for p,m,k in fixtures]
    for path,mode,kind in fixtures[:3]:pipeline.process(path,0,mode,'clean_hint','ko',fixture=kind)
    serial,expected=run(v3,pipeline,fixtures,False)
    parallel,actual=run(v3,pipeline,fixtures,True)
    fault,fixed=run(v3,pipeline,fixtures,True,True)
    assert expected==actual==fixed
    assert fault['worker_failures']==fault['stale_attempts_rejected']==1 and parallel['arrival_deferred']>0
    report={'method':'actual local host finished-file replay, fixed 5ms offered arrival spacing; 13 each existing normal synthetic, pitch-preserving fast synthetic and synthetic whisper variant; same fixture order, same pinned model and pipeline, warm runs; serial then one background worker, then injected failure before expensive review. No live capture, no mobile timing, no new audio, no copies of audio, no transcript in report. Ledger in memory holds ticket plus existing source index; no crash durability. Foreground raw time includes scheduled waiting, file read and token compute. Completion results exact in-memory parity including ASR review text, discarded after aggregation. No recognition accuracy claim.', 'cold_setup_ms':round(setup_ms,3),'source_sha256':APPROVED_V3_FILES['pipeline_v3.py'],'input_count':len(fixtures),'arrival_interval_ms':5,'capacity_including_active':4,'workers':1,'serial':serial,'async':parallel,'fault_injected_async':fault,'exact_review_result_parity':True}
    a.output.write_text(json.dumps(report,indent=2)+'\n')
    pipeline.router.close();snapshot.cleanup()
    print(json.dumps(report,indent=2))
if __name__=='__main__':main()
