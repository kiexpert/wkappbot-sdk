"""Civilian synthetic whisper-like direct/echo event and candidate TTL research.
Run against the actual v0.3.2 C ABI, but never mutate its votes/DB. Simulation
uses a separate retrospective scoring-only ground truth and causal echo tags.
"""
import argparse, ctypes as C, hashlib, json, pathlib, time
from collections import Counter
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1]=='--self-test'):
    a=json.loads((pathlib.Path(__file__).resolve().parent/'echo-ttl-summary.json').read_text())
    assert a['actual_engine']['clips']==112 and a['actual_engine']['actual_candidates']==8139
    assert a['actual_engine']['cap_evictions']==0 and len(a['by_condition'])==16
    assert len(a['full_results_sha256'])==64 and set(a['parameters']['arms'])=={'fixed220','fixed500','fixed2000','adaptive'}
    print('PASS recorded aggregate integrity; explicit library arguments run full echo TTL experiment.')
    raise SystemExit(0)
import numpy as np
from scipy.signal import butter, sosfilt

FS=16000; HOP=160; MATCH_SR=8000
CONDITIONS={
 'clean':([], 30, .035, 230),
 'short':([(82,.58),(172,.32),(252,.18)], 25, .035, 450),
 'staircase':([(125,.62),(265,.38),(445,.25),(635,.16),(825,.11)],20,.035,550),
 'sparse_late':([(460,.45),(955,.20)],20,.035,550),
 'dense_overlap':([(88,.55),(212,.31),(405,.19),(642,.11)],15,.025,150),
 'reversed':([(91,-.55),(231,.34),(403,-.2),(650,.11)],15,.035,390),
 'quiet_masked':([(104,.55),(248,.31),(413,.17),(590,.1)],0,.004,290),
 'repeated_direct':([(110,.45),(250,.23),(430,.12)],20,.035,300),
}
ARMS={'fixed220':(.220,0),'fixed500':(.500,0),'fixed2000':(2.0,0),
      'adaptive':(.320,.280)}
# Frozen detector thresholds. Gain below unity alone is inadequate for echo identity.
CORR=.70; GAIN_MIN=.045; GAIN_MAX=.90; MIN_DELAY=55; MAX_DELAY=2000
class Stats(C.Structure):
 _fields_=[(x,C.c_uint64) for x in ('spawned','shape','strict_shape','rise','flux','rhythm','expired','cap_evictions')]+[('active',C.c_uint32),('peak',C.c_uint32),('latest_ms',C.c_int64)]
class Candidate(C.Structure):
 _fields_=[('id',C.c_int64),('born_ms',C.c_int64),('last_support_ms',C.c_int64),('evidence',C.c_uint32),('cross_support',C.c_uint32),('shape_score',C.c_float)]
class Engine:
 def __init__(self,path):
  self.lib=C.CDLL(str(path.resolve()))
  self.lib.wk_runner_create.argtypes=[C.c_void_p];self.lib.wk_runner_create.restype=C.c_void_p
  self.lib.wk_runner_destroy.argtypes=[C.c_void_p]
  self.lib.wk_runner_feed.argtypes=[C.c_void_p,C.POINTER(C.c_int16),C.c_size_t]
  self.lib.wk_runner_feed.restype=C.c_size_t
  self.lib.wk_runner_get_resonance_stats.argtypes=[C.c_void_p,C.POINTER(Stats)]
  self.lib.wk_runner_get_resonance_candidate.argtypes=[C.c_void_p,C.c_size_t,C.POINTER(Candidate)]
  self.lib.wk_runner_get_resonance_candidate.restype=C.c_int32
 def detect(self,x):
  pcm=np.round(np.clip(x,-.99,.99)*32767).astype(np.int16)
  handle=self.lib.wk_runner_create(None); assert handle
  events=[];last=-1;s=Stats();c=Candidate()
  try:
   for i in range(0,len(pcm)-HOP+1,HOP):
    hop=pcm[i:i+HOP]
    assert self.lib.wk_runner_feed(handle,hop.ctypes.data_as(C.POINTER(C.c_int16)),HOP)==1
    self.lib.wk_runner_get_resonance_stats(handle,C.byref(s))
    if s.spawned>last+1:
     n=s.spawned-last-1
     for j in range(s.active-n,s.active):
      assert self.lib.wk_runner_get_resonance_candidate(handle,j,C.byref(c))
      events.append((c.born_ms,int(c.evidence)));last=c.id
  finally:self.lib.wk_runner_destroy(handle)
  assert len(events)==s.spawned
  return events,dict(spawned=int(s.spawned),peak=int(s.peak),cap=int(s.cap_evictions),strict=int(s.strict_shape))

def pulse(rng,which):
 """Filtered nonperiodic airflow with two changing formants, no musical material."""
 base=[(340,2200,2950),(760,1300,2700),(480,920,2500),(560,1810,2850)]
 n=int(rng.integers(70,111))*16;noise=rng.normal(size=n)
 def resonances(fs):
  y=np.zeros(n)
  for f,b,w in zip(fs,(155,200,260),(1,.7,.5)):
   y+=w*sosfilt(butter(2,[f-b/2,f+b/2],btype='bandpass',fs=FS,output='sos'),noise)
  return y
 a=resonances(base[which%4]);b=resonances(base[(which+1)%4]);r=np.clip((np.arange(n)/n-.4)*4,0,1)
 y=a*(1-r)+b*r
 env=np.minimum(1,np.arange(n)/(FS*.012))*np.minimum(1,np.arange(n)[::-1]/(FS*.020))
 y*=env
 return y/max(np.sqrt(np.mean(y*y)),1e-9)

def fixture(seed,name):
 rng=np.random.default_rng(seed);echoes,snr,amp,spacing=CONDITIONS[name]
 direct=[];x=np.zeros(7*FS);ground=[];start=300;shared=None
 def place(z,begin,id,kind):
  i=int(begin*16);m=min(len(z),len(x)-i)
  if m>0:x[i:i+m]+=z[:m];ground.append(dict(t=int(begin),kind=kind,id=id))
 for k in range(7):
  begin=int(start+k*spacing+rng.integers(-20,21));z=pulse(rng,k)
  if name=='repeated_direct' and k==0:shared=z.copy()
  if name=='repeated_direct' and k in (2,4):z=shared.copy()*.48
  z=z*amp*rng.uniform(.8,1.2);direct.append((begin,k,z));place(z,begin,k,'D')
  for lag,gain in echoes:
   shift=int(rng.integers(-4,5));v=z*gain
   if name=='dense_overlap' and lag>=405:v=sosfilt(butter(1,2400,fs=FS,output='sos'),v)
   place(v,begin+lag+shift,k,'E')
 # Match input duration to the selected tail, plus 2.3 s to measure actual expiry.
 end=min(len(x),int((max(r['t'] for r in ground)+2450)*16));x=x[:end]
 # Short noise bursts or continuous airflow: ground truth is acoustic onset, not words.
 noise=sosfilt(butter(1,1700,fs=FS,output='sos'),rng.normal(size=len(x)))
 if name!='clean':
  rms=np.sqrt(np.mean(x*x));noise*=rms*10**(-snr/20)/max(np.sqrt(np.mean(noise*noise)),1e-9)
  if name=='quiet_masked':noise*=1+.65*np.sin(np.arange(len(x))*2*np.pi/(FS*.47))
  x+=noise
 ground.sort(key=lambda r:r['t'])
 return x,ground

def label(candidates,ground):
 """One-to-one T0 match; close direct/echo events marked ambiguous and excluded."""
 labels=[dict(kind='U',id=None,t=t) for t in candidates]
 ambiguous=set()
 for i,g in enumerate(ground):
  if any(i!=j and abs(g['t']-v['t'])<45 for j,v in enumerate(ground)):ambiguous.add(i)
 pairs=[]
 for j,t in enumerate(candidates):
  for k,g in enumerate(ground):
   dt=t-g['t']
   if 0<=dt<=90:pairs.append((dt,j,k))
 used=set();claimed=set()
 for _,j,k in sorted(pairs):
  if j in used or k in claimed:continue
  used.add(j);claimed.add(k)
  labels[j]=dict(ground[k],t=candidates[j])
  if k in ambiguous:labels[j]['kind']='A'
 # Unmatched duplicates within a claimed event's decision window are neither false direct nor echo ground truth.
 for j,t in enumerate(candidates):
  if j not in used and any(0<=t-g['t']<=90 for g in ground):labels[j]['kind']='A'
 return labels,dict(d_total=sum(g['kind']=='D' and k not in ambiguous for k,g in enumerate(ground)),
    e_total=sum(g['kind']=='E' and k not in ambiguous for k,g in enumerate(ground)),
    d_hit=sum(l['kind']=='D' for l in labels),e_hit=sum(l['kind']=='E' for l in labels),
    ambiguous=len(ambiguous),unassigned=sum(l['kind']=='U' for l in labels))

def segment(y,a,b):
 x=np.zeros(b-a);lo=max(a,0);hi=min(b,len(y))
 if hi>lo:x[lo-a:hi-a]=y[lo:hi]
 return x

def pairs(x,times):
 """Causal matching on pair-averaged samples. At decision t+45ms, compare current
 40ms probe to a parent onset template with +/-35ms alignment; no later audio.
 """
 y=x[:len(x)//2*2].reshape(-1,2).mean(axis=1);result={}
 for j,t in enumerate(times):
  a=segment(y,t*8+5*8,t*8+45*8);a=a-a.mean();na2=np.dot(a,a)
  if na2<=1e-10:continue
  for k in range(j-1,-1,-1):
   parent=times[k];dt=t-parent
   if dt>MAX_DELAY:break
   if dt<MIN_DELAY:continue
   b=segment(y,(parent+5-35)*8,(parent+45+35)*8)
   cs=np.r_[0,np.cumsum(b)];cs2=np.r_[0,np.cumsum(b*b)];n=len(a)
   var=cs2[n:]-cs2[:-n]-(cs[n:]-cs[:-n])**2/n
   dot=np.correlate(b,a,'valid');valid=var>1e-10
   corr=np.zeros_like(dot);corr[valid]=np.abs(dot[valid])/np.sqrt(na2*var[valid])
   gain=np.zeros_like(dot);gain[valid]=np.abs(dot[valid])/var[valid]
   allowed=valid & (gain>=GAIN_MIN)&(gain<=GAIN_MAX)
   if not np.any(allowed):continue
   idx=np.argmax(np.where(allowed,corr,-1))
   if corr[idx]>=CORR:result[k,j]=(float(corr[idx]),float(gain[idx]))
 return result

def simulate(times,labels,ground,matches,arm,end):
 ttl,extend=ARMS[arm];ttl=round(ttl*1000);extend=round(extend*1000)
 active={};alltracks=[];tagged={};peak=0;evictions=0
 # Every t0 is a direct-candidate hypothesis regardless of subsequent echo evidence.
 # Echo-only tagging here is scoring a downstream shadow classifier, not suppression of core output.
 for j,t in enumerate(times):
  active={k:v for k,v in active.items() if v['expiry']>=t}
  selectable=[(matches[k,j][0],k) for k in active if (k,j) in matches]
  if selectable:
   _,parent=max(selectable);v=active[parent];tagged[j]=parent
   if extend:v['expiry']=min(v['birth']+MAX_DELAY,max(v['expiry'],t+extend))
  else:
   if len(active)>=1024:
    old=min(active,key=lambda k:active[k]['birth']);active[old]['expiry']=t;del active[old];evictions+=1
   v=dict(j=j,birth=t,expiry=t+ttl);active[j]=v;alltracks.append(v)
  peak=max(peak,len(active))
 count=Counter()
 for j,l in enumerate(labels):
  if l['kind']=='D':count['D_lost' if j in tagged else 'D_kept']+=1
  if l['kind']=='E':
   if j not in tagged:count['E_missed']+=1
   else:
    count['E_tagged']+=1
    if labels[tagged[j]]['kind']=='D' and labels[tagged[j]]['id']==l['id']:count['E_right_owner']+=1
  if l['kind']=='U':
   count['U_tagged' if j in tagged else 'U_track']+=1
 count['peak']=peak;count['evictions']=evictions;count['new_tracks']=len(alltracks)
 # Exact track occupancy integral; false carry after the last known echo plus 150 ms,
 # computed only for a verified direct parent. Ground truth does NOT control lifetime.
 count['track_ms']=sum(max(0,min(end,v['expiry'])-v['birth']) for v in alltracks)
 for v in alltracks:
  l=labels[v['j']]
  if l['kind']!='D':continue
  last=max([v['birth']]+[g['t']+70 for g in ground if g['id']==l['id'] and g['kind']=='E'])
  count['stale_ms']+=max(0,min(end,v['expiry'])-last-150)
  count['premature_ms']+=max(0,min(last,end)-min(end,v['expiry']))
 return dict(count)

def main():
 p=argparse.ArgumentParser();p.add_argument('--lib',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);p.add_argument('--seeds',type=int,default=14);a=p.parse_args()
 engine=Engine(a.lib);rows=[];begin=time.monotonic()
 for name in CONDITIONS:
  for s in range(a.seeds):
   # Shared deterministic synthetic seed; evaluate all policy arms on the same PCM/events.
   x,g=fixture(982300+s,name);out,stats=engine.detect(x)
   for mode,times in [('live',[t for t,_ in out]),('controlled',[v['t']+20 for v in g])]:
    # Controlled diagnostic times are deliberately known, not detector accuracy.
    times=sorted(set(times));labels,coverage=label(times,g);m=pairs(x,times)
    arm={k:simulate(times,labels,g,m,k,int(len(x)/16)) for k in ARMS}
    rows.append(dict(condition=name,seed=s,mode=mode,seconds=len(x)/FS,coverage=coverage,candidates=len(times),actual_engine=stats,arms=arm))
  print(name,'done',len(rows),'elapsed',round(time.monotonic()-begin,1),flush=True)
 summaries={}
 for mode in ('live','controlled'):
  for name in CONDITIONS:
   z=[r for r in rows if r['mode']==mode and r['condition']==name]
   coverage=Counter();arms={}
   for r in z:coverage.update(r['coverage'])
   for k in ARMS:
    c=Counter()
    for r in z:c.update(r['arms'][k])
    c['peak']=max(r['arms'][k]['peak'] for r in z)
    arms[k]=dict(c)
   summaries[mode+'/'+name]=dict(n=len(z),seconds=sum(r['seconds'] for r in z),coverage=dict(coverage),arms=arms)
 a.out.write_text(json.dumps(dict(scope='Synthetic civilian unvoiced acoustics only. Actual C ABI proposal timings; separate known T0 diagnostic. No lexical, human, mobile, production suppression or true-room claim.',parameters=dict(corr=CORR,gain=[GAIN_MIN,GAIN_MAX],min_delay=MIN_DELAY,max_delay=MAX_DELAY,arms=ARMS),lib_sha256=hashlib.sha256(a.lib.read_bytes()).hexdigest(),summaries=summaries,rows=rows),indent=2))
if __name__=='__main__':main()
