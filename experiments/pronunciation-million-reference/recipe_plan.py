"""Plan only; no TTS, upload or remote job. Stream a deterministic, resumable shard."""
import argparse,json,itertools,hashlib,math
VOICES=('ko','ko+f3','ko+whisper','ko+whisperf')
SPEEDS=(140,160,180,220,260)  # eSpeak requested rate, not measured x-speed
PITCHES=(35,45,55,65,75)
RECIPES=tuple(itertools.product(VOICES,SPEEDS,PITCHES))
LABELS=11172
N=LABELS*len(RECIPES)
def bounds(j,k):
 assert 1<=k<=N and 0<=j<k
 return N*j//k,N*(j+1)//k
def rows(j,k):
 lo,hi=bounds(j,k)
 for i in range(lo,hi):
  label,recipe=divmod(i,len(RECIPES));v,s,p=RECIPES[recipe]
  yield {'slot_id':i,'canonical_codepoint':0xac00+label,'recipe_id':recipe,'voice':v,'requested_speed':s,'pitch':p,'phase':'train_research_only'}
def main():
 a=argparse.ArgumentParser();a.add_argument('--shards',type=int,default=256);a.add_argument('--shard',type=int);a.add_argument('--limit',type=int,default=0);q=a.parse_args();assert 1<=q.shards<=N
 if q.shard is None:
  bs=[bounds(j,q.shards) for j in range(q.shards)]
  assert bs[0][0]==0 and bs[-1][-1]==N and all(a[1]==b[0] for a,b in zip(bs,bs[1:]))
  print(json.dumps({'planned_slots':N,'canonical_labels':LABELS,'recipes':len(RECIPES),'shards':q.shards,'smallest_shard':min(b-a for a,b in bs),'largest_shard':max(b-a for a,b in bs),'actual_generated':0,'distinct_observations_verified':0,'auto_accept':False}))
 else:
  assert q.limit>=0
  for r in itertools.islice(rows(q.shard,q.shards),q.limit or None):print(json.dumps(r,separators=(',',':')))
if __name__=='__main__':main()
