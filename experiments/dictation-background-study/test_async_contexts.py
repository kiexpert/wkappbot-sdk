"""Asset-free worker routing, failure/retry and per-context exclusivity regression."""
import threading,time
from async_host_study import run
class V:
    @staticmethod
    def inspect_audio(x):return x
    @staticmethod
    def old_token(p):return '='+str(p)
class Context:
    def __init__(self):self.lock=threading.Lock();self.runs=[]
    def process(self,path,*args,**kwargs):
        assert self.lock.acquire(blocking=False)
        try:
            self.runs.append(path);time.sleep(.015)
            return {'accepted_text':None,'automatic_commit':False,'raw_shorthand':'='+str(path),'candidate_search':{'status':'REVIEW_ONLY'},'asr_review':{'accepted':False,'status':'REVIEW_ONLY','text':str(path)}}
        finally:self.lock.release()
def main():
    fixtures=[(i,'ordinary','synthetic_tts_fixture') for i in range(12)]
    serial,expected=run(V,Context(),fixtures,False,interval_ms=1)
    a,b=Context(),Context()
    try:run(V,a,fixtures,True,additional_contexts=(a,))
    except ValueError:pass
    else:raise AssertionError("duplicate review context accepted")
    result,actual=run(V,a,fixtures,True,True,capacity=4,interval_ms=1,additional_contexts=(b,))
    assert actual==expected and a.runs and b.runs
    assert sorted(a.runs+b.runs)==list(range(12))
    assert result['max_queue_plus_active']==4 and result['arrival_deferred']>0
    assert result['worker_failures']==result['stale_attempts_rejected']==1
    assert result['dropped']==result['unresolved_at_end']==0 and result['accepted']==0
    print('actual thread fixture exclusivity/capacity/retry/stale callback/parity PASS')
if __name__=='__main__':main()
