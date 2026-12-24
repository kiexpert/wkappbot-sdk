import sys as _sys
from pathlib import Path as _Path
if __name__ == '__main__':
    if len(_sys.argv) != 2 or _sys.argv[1] != '--run':
        print('Usage: python SCRIPT --run (isolated scratch copy; public fixtures only)')
        raise SystemExit(0 if len(_sys.argv) == 1 or _sys.argv[1] in ('-h', '--help') else 2)
    if any((parent / '.git').is_file() or (parent / '.git' / 'HEAD').is_file()
           for parent in _Path(__file__).resolve().parents):
        print('Refusing to run in a Git checkout; copy the experiment to scratch first.')
        raise SystemExit(2)

"""Synthetic TDOA candidate continuity proof: no device, user voices or ASR.
Simulated exact two-mic geometry; only unlabeled TDOA peaks, amplitude, yaw admitted to tracker.
"""
import math,random,json,statistics
C=343.;FS=16000;B=.15;D=B*FS/C;DT=.1
rng=random.Random(2442)
def wrap(x):return (x+math.pi)%(2*math.pi)-math.pi
def lag(pos,phone,yaw):
 dx,dy=B/2*math.cos(yaw),B/2*math.sin(yaw);x,y=pos[0]-phone[0],pos[1]-phone[1]
 return (math.hypot(x+dx,y+dy)-math.hypot(x-dx,y-dy))*FS/C
# Mics rotate by yaw in known synthetic world. Exact τ bound <= baseline / c.
def peaks_for(kind,seed):
 r=random.Random(seed);r0={'near':.22,'far':2.8,'cross':1.5,'fast':.35,'rotation':1.2,'occlusion':2.0,'echo':1.7}[kind]*(.85+.3*r.random()); phi=r.uniform(-1.2,1.2);v={'near':.8,'far':1.4,'cross':1.2,'fast':2.6,'rotation':.4,'occlusion':.8,'echo':.5}[kind]*r.choice([-1,1]);omega={'rotation':1.4,'fast':.9,'near':.45,'far':.4,'cross':.4,'occlusion':.6,'echo':.5}[kind];theta0=r.uniform(-1,1);out=[]
 for i in range(100):
  t=i*DT;phone=(.15*math.sin(t*.9),.10*math.cos(t*.7));yaw=theta0+omega*math.sin(t*.9)+.08*math.sin(t*8.1);p=(r0*math.cos(phi)+v*t*.19,r0*math.sin(phi)+v*t*.14+.18*math.sin(t*.6))
  # Other moving speaker and physically stationary reflector with different trajectories.
  other=(1.3*math.cos(-phi)-v*t*.16,1.3*math.sin(-phi)+.5-v*t*.1);reflect=(2.2,-1.6);water=(.9,1.3)
  true=lag(p,phone,yaw);otherlag=lag(other,phone,yaw);refl=lag(reflect,phone,yaw);waterlag=lag(water,phone,yaw)
  present=not(kind=='occlusion' and (24<=i<36 or 68<=i<77)) and (i==0 or r.random()>.035)
  candidates=[]
  if present:candidates.append((max(-D,min(D,true+r.gauss(0,.20))),r.uniform(.58,1.),'target'))
  if i>0:
   candidates.extend([(max(-D,min(D,otherlag+r.gauss(0,.25))),r.uniform(.40,.95),'other'),(max(-D,min(D,refl+r.gauss(0,.25))),r.uniform(.35,.99) if kind=='echo' else r.uniform(.1,.7),'echo'),(max(-D,min(D,waterlag+r.gauss(0,.25))),r.uniform(.12,.85),'water')]);
   if r.random()<.32:candidates.append((r.uniform(-D,D),r.uniform(.25,.95),'clutter'))
  # Synthetic ephemeral acoustic vector: source-dependent but deliberately overlapping,
  # random noisy per-frame observation; never use truth labels in tracker.
  centers={'target':(.10,-.10,.20),'other':(.42,.20,-.22),'echo':(.13,-.04,.13),'water':(-.7,.65,-.35),'clutter':(.0,.0,.0)}
  candidates=[(l,a,tag,tuple(mu+.10*math.sin(t*.8+j)+r.gauss(0,.19 if tag!='clutter' else .6) for j,mu in enumerate(centers[tag]))) for l,a,tag in candidates]
  r.shuffle(candidates);out.append((yaw+r.gauss(0,.025),true,present,candidates))
 return out

def score_trace(frames,mode):
 prev=frames[0][3][0][0];anchor=frames[0][3][0][3];proto=anchor;vel=0.;lastyaw=frames[0][0];age=0;total=correct=wrong=miss=reject=occluded=occl_accept=0;err=[]
 # Multiple possible far-field bearing signs; no true source coordinates are admitted.
 phi=math.acos(max(-1,min(1,prev/D))); states=[(wrap(lastyaw+phi),0.,0.),(wrap(lastyaw-phi),0.,0.)]
 for i,(yaw,true,present,peaks) in enumerate(frames):
  if i==0:continue
  if present: total+=1
  else:occluded+=1
  selected=None
  if mode=='strongest': selected=max(peaks,key=lambda c:c[1]) if peaks else None
  elif mode in ('acoustic','acoustic_veto'):
   # No physical motion; cue only. Anchor the seed, adapt slowly only on a confident gap.
   ranked=sorted((math.dist(c[3],proto)+.30*math.dist(c[3],anchor)-.12*c[1],idx) for idx,c in enumerate(peaks))
   if ranked and ranked[0][0]<.70 and (len(ranked)==1 or ranked[1][0]-ranked[0][0]>.10):selected=peaks[ranked[0][1]]
   if mode=='acoustic_veto' and selected is not None:
    # Compare both front/back branches under measured rotation; veto only a large jump.
    # This is a heuristic review gate, not a universal physical limit. Enlarge with missed observations.
    lagerr=min(abs(selected[0]-D*math.cos(th+w*DT-yaw)) for th,w,_ in states)
    if lagerr>2.2+min(3.,age*.65):selected=None
    if selected is not None:
     q=math.acos(max(-1,min(1,selected[0]/D))); v=[]
     for th,w,acc in states:
      for phi in (wrap(yaw+q),wrap(yaw-q)):
       inn=wrap(phi-wrap(th+w*DT));v.append((abs(inn),phi,max(-6.,min(6.,.65*w+.35*inn/DT))))
     v.sort();states=[(x[1],x[2],0.) for x in v[:2]]
    else:states=[(wrap(th+w*DT),w,acc) for th,w,acc in states]
  elif mode=='nearest':
   q=min(peaks,key=lambda c:abs(c[0]-prev)) if peaks else None
   if q is not None and abs(q[0]-prev)<=2.0:selected=q
  elif mode in ('speed','speed_acoustic'):
   # Lag-rate state with broad uncertainty; stationary/near/fast hypotheses overlap.
   # Physical bound |dτ/dt| <= 2 v/c, plus b*omega/c when rotating the array.
   # In absence of known range, use conservative broad bound, not a hard speed label.
   step=wrap(yaw-lastyaw); predicted=[(wrap(th+w*DT),w,acc*.82) for th,w,acc in states]
   hypotheses=[]
   for idx,c in enumerate(peaks):
    q=max(-1,min(1,c[0]/D));a=math.acos(q)
    for th,w,acc in predicted:
     for phi in (wrap(yaw+a),wrap(yaw-a)):
      innovation=wrap(phi-th); lagerr=abs(c[0]-D*math.cos(th-yaw));
      # Angular innovation is ambiguous near broadside/endfire. Blend lag-space error with trajectory angular rate.
      rate=innovation/DT;cost=acc+lagerr/.65 + .18*abs(innovation)/(0.12+age*.07) + .10*min(3.,abs(rate)/(.9+abs(w))) -.35*c[1]
      if mode=='speed_acoustic':
       cost=.45*cost+2.4*math.dist(c[3],proto)+.70*math.dist(c[3],anchor)
      if lagerr>3.2+min(2.,age*.3):continue
      hypotheses.append((cost,idx,phi,max(-6.,min(6.,.65*w+.35*rate))))
   hypotheses.sort();
   if hypotheses:
    best=hypotheses[0];second=next((h for h in hypotheses if h[1]!=best[1]),None)
    # Ambiguous peaks are not labeled as a physical speaker. Hold rather than switch.
    if (mode!='speed_acoustic' or math.dist(peaks[best[1]][3],proto)<.65) and (second is None or second[0]-best[0]>.24):
     selected=peaks[best[1]]; states=[(h[2],h[3],h[0]-best[0]) for h in hypotheses if h[1]==best[1]][:2]
    else:states=predicted
   else:states=predicted
  if selected is None:
   age+=1
   if present:miss+=1
   else:reject+=1
  else:
   prev=selected[0];age=0
   if mode in ('acoustic','speed_acoustic','acoustic_veto') and math.dist(selected[3],proto)<.38:proto=tuple(.95*x+.05*y for x,y in zip(proto,selected[3]))
   if present and selected[2]=='target':correct+=1;err.append(abs(selected[0]-true))
   elif present:wrong+=1
   else:occl_accept+=1
  lastyaw=yaw
 return dict(present=total,correct=correct,wrong=wrong,miss=miss,occluded=occluded,occluded_accept=occl_accept,reject=reject,err_sum=sum(err))
# independent deterministic test seeds; do not tune thresholds using outcomes.
summary={}
for kind in ['near','far','cross','fast','rotation','occlusion','echo']:
 summary[kind]={}
 for mode in ['strongest','nearest','speed','acoustic','speed_acoustic','acoustic_veto']:
  res=[score_trace(peaks_for(kind,9000+seed),mode) for seed in range(30)];total={k:round(sum(x[k] for x in res),4) for k in res[0]};summary[kind][mode]=total
 print(kind,[(m,round(100*x['correct']/x['present'],1),round(100*x['wrong']/x['present'],1),round(100*x['miss']/x['present'],1),x['occluded_accept']) for m,x in summary[kind].items()])
# Universal physical geometry bound: no speaker range assumption, combined moving mic/source.
# If each microphone moves <= v_m * dt and the source <= v_s * dt, reverse triangle inequality yields
# |Δ(r_l-r_r)| <= 2*(v_s+v_m)*dt. Rotating mic endpoints speed <= (b/2)*|omega|.
checks=0;max_ratio=0.
for _ in range(10000):
 p=(rng.uniform(-3,3),rng.uniform(-3,3));ph=(rng.uniform(-.5,.5),rng.uniform(-.5,.5));yaw=rng.uniform(-math.pi,math.pi);sv=(rng.uniform(-3,3),rng.uniform(-3,3));pv=(rng.uniform(-2,2),rng.uniform(-2,2));om=rng.uniform(-4,4);dt=.02
 p2=(p[0]+sv[0]*dt,p[1]+sv[1]*dt);ph2=(ph[0]+pv[0]*dt,ph[1]+pv[1]*dt);l1=lag(p,ph,yaw);l2=lag(p2,ph2,yaw+om*dt);bound=2*(math.hypot(sv[0]-pv[0],sv[1]-pv[1])+B/2*abs(om))*dt*FS/C
 assert abs(l1)<=D+1e-9 and abs(l2)<=D+1e-9 and abs(l2-l1)<=bound+1e-9
 max_ratio=max(max_ratio,abs(l2-l1)/max(bound,1e-9));checks+=1
print('physical bounds',checks,'max ratio',max_ratio,'max TDOA samples',D)
open('aggregate.json','w').write(json.dumps(dict(geometry=dict(baseline_m=B,sample_rate=FS,speed_sound=C,dt=DT,checks=checks,max_ratio=max_ratio),results=summary),indent=2))
