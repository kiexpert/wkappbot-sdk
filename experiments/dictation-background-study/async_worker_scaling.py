"""Repeated real host worker comparison with independent mutable review contexts."""
import argparse, json, resource, time
from pathlib import Path
from async_host_study import run, now
from latency_study import load_approved_v3, APPROVED_V3_FILES

def rss_kib():
    for line in Path('/proc/self/status').read_text().splitlines():
        if line.startswith('VmRSS:'):return int(line.split()[1])
    return None

def main():
    p=argparse.ArgumentParser()
    for k in ('v3','db','normal','fast','whisper','bus','fan','asr-model','asr-spec','output'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args()
    v3,snapshot=load_approved_v3(a.v3)
    baseline=rss_kib();t=now()
    v3.configure_dependencies(a.v3/'portable-deps/feature',a.v3/'portable-deps/pilot',a.v3/'portable-deps/routing')
    deps={'ms':round((now()-t)/1e6,3),'rss_kib':rss_kib()}
    def make():
        t=now()
        asr=v3.ASRReview(a.asr_model,a.asr_spec)
        context=v3.Pipeline(a.db,a.normal,a.bus,a.fan,asr,a.whisper)
        return context,{'ms':round((now()-t)/1e6,3),'rss_kib':rss_kib()}
    first,cold_first=make()
    print('first context',cold_first,flush=True)
    second,cold_second=make()
    print('second context',cold_second,flush=True)
    normal=v3.load(a.normal,'normal')
    def get(root,name):
        return {r['text']:root/r['wav'] for line in (root/name).read_text().splitlines() for r in [json.loads(line)]}
    fast=get(a.fast,'fast.jsonl');whisper=get(a.whisper,'whisper.jsonl')
    fixtures=[]
    for i in range(0,399,33):
        label,path=normal[i]
        fixtures.extend([(path,'ordinary','synthetic_tts_fixture'),(fast[label],'ordinary','synthetic_tts_fixture'),(whisper[label],'whisper','synthetic_tts_fixture')])
    for context in (first,second):
        for path,mode,kind in fixtures[:3]:context.process(path,0,mode,'clean_hint','ko',fixture=kind)
    rows=[];expected=None
    # Counterbalanced ABBA order; both contexts remain resident for all warm runs.
    for workers in (1,2,2,1):
        report,actual=run(v3,first,fixtures,True,capacity=4,additional_contexts=(second,) if workers==2 else ())
        if expected is None:expected=actual
        assert actual==expected
        report.update(workers=workers,throughput_segments_per_s=round(1000*len(fixtures)/report['makespan_ms'],3))
        rows.append(report)
        print('workers',workers,'metrics',report,flush=True)
    output={'method':'same 39 existing synthetic finished-file fixtures and 5ms offered arrivals, two independent complete v3 contexts (each has own router, recognizer and banks), context setup sequential; bounded total occupied4, counterbalanced ABBA two repetitions per condition. Every worker context assigned at most one executor thread at a time, no shared mutable model/router. Both remain resident in warm measurements. Actual host RSS and process peak before teardown, no mobile claim, no new audio or input copies. Exact review text/status parity checked in memory and discarded; no acceptance.', 'source_sha256':APPROVED_V3_FILES['pipeline_v3.py'],'baseline_rss_kib':baseline,'dependency_setup':deps,'first_context_setup':cold_first,'second_context_setup':cold_second,'peak_rss_kib':resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,'rows':rows,'exact_parity':True}
    a.output.write_text(json.dumps(output,indent=2)+'\n')
    for context in (first,second):context.router.close()
    snapshot.cleanup()
if __name__=='__main__':main()
