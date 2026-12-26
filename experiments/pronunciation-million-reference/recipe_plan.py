"""Plan only; no TTS/upload/remote job. All slots are stable canonical/recipe IDs."""
import argparse,json,itertools
VOICES=('ko','ko+f3','ko+whisper','ko+whisperf')
SPEEDS=(140,160,180,220,260)
PITCHES=(35,45,55,65,75)
RECIPES=tuple(itertools.product(VOICES,SPEEDS,PITCHES))
LABELS=11172
N=LABELS*len(RECIPES)
FULL_SHARDS=256
QUALIFICATION_RESIDUES=(0,65,130,195)
def shard_slots(j,k=FULL_SHARDS):
 assert 1<=k<=N and 0<=j<k
 return range(j,N,k)
def qualification_slots(j):
 assert 0<=j<len(QUALIFICATION_RESIDUES)
 return shard_slots(QUALIFICATION_RESIDUES[j])
def rows(j,k):
 for i in shard_slots(j,k):
  label,recipe=divmod(i,len(RECIPES));v,s,p=RECIPES[recipe]
  yield {'slot_id':i,'canonical_codepoint':0xac00+label,'recipe_id':recipe,'voice':v,'requested_speed':s,'pitch':p,'phase':'train_research_only'}
def main():
 a=argparse.ArgumentParser();a.add_argument('--shards',type=int,default=FULL_SHARDS);a.add_argument('--shard',type=int);a.add_argument('--limit',type=int,default=0);q=a.parse_args();assert 1<=q.shards<=N
 if q.shard is None:
  sizes=[len(shard_slots(j,q.shards)) for j in range(q.shards)];assert sum(sizes)==N
  selected=[x for j in range(4) for x in qualification_slots(j)]
  print(json.dumps({'planned_slots':N,'canonical_labels':LABELS,'recipes':len(RECIPES),'shards':q.shards,'partition':'residue-v2','smallest_shard':min(sizes),'largest_shard':max(sizes),'qualification_residues':QUALIFICATION_RESIDUES,'qualification_slots':len(selected),'qualification_labels':len({x//100 for x in selected}),'qualification_recipes':len({x%100 for x in selected}),'actual_generated':0,'distinct_observations_verified':0,'auto_accept':False}))
 else:
  assert q.limit>=0
  for r in itertools.islice(rows(q.shard,q.shards),q.limit or None):print(json.dumps(r,separators=(',',':')))
if __name__=='__main__':main()
