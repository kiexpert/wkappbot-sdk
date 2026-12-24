from challenge import *
from selector import PROMPTS
from curriculum import STAGES
m=manifest()
assert len(m)==16 and len({x['source_id'] for x in m})==16
assert sum(len(x['mode_slots']) for x in m)==48
assert all(set(x['mode_slots'].values())=={'UNVERIFIED'} and x['actual_observations']==0 and not x['eligible_for_training'] for x in m)
train={key(t) for _,t in PROMPTS}|{key(t) for _,items in STAGES for t in items}
assert not {key(x['text']) for x in m}&train
assert all('잡음' not in x['text'] for x in m)
t=TextChallengeMetrics();text=m[0]['text']
assert t.evaluate('H01','normal',text)[1]['edit_count']==0
assert t.evaluate('H01','whisper',text.replace('빨간','파란',1))[1]['edit_count']>0
assert t.evaluate('H01','fast1.5_pitch_preserved',text.replace('따로','',1))[1]['edit_count']>0
for _ in range(100):assert t.evaluate('H01','normal',text)[0]=='REPLAY'
assert t.summary()==dict(condition_rows=3,distinct_source_count=1,independent_human_count=0,actual_audio_count=0)
assert all(not x['actual_audio'] and not x['actual_human_confirmation'] and not x['train'] for x in t.metric.values())
assert t.evaluate('not-holdout','normal','테스트')[0]=='REJECT_SCOPE'
assert t.evaluate('H01','unknown',text)[0]=='REJECT_SCOPE'
print('PASS 16 original unique high-difficulty text holdouts, 48 unverified condition slots; three variants one source, synthetic metrics only, 100 replays dedup')
