from selector import *
import hashlib,hmac
KEY=b'synthetic-fixture-only'
def sig(e):
    return hmac.new(KEY,json.dumps({k:v for k,v in e.items() if k!='receipt'},sort_keys=True).encode(),hashlib.sha256).hexdigest()
def valid(e):return hmac.compare_digest(e.get('receipt',''),sig(e))
def event(session,sample,mode,target,actual,kind='OWNER_CONFIRMED',align='a1'):
    e=dict(session=session,sample=sample,mode=mode,target=target,actual=actual,kind=kind,alignment_id=align,
      actual_transcript_id='transcript-'+sample,displayed_prompt_id='prompt-id')
    e['receipt']=sig(e);return e
s=Selector()
assert s.select('normal')[0]['score']==0
assert len({r['rank'] for r in s.select('normal')})==1
e=event('s1','sample1','normal','꽃','꼿')
assert s.confirm(e,valid)=='ADDED'
for _ in range(100):assert s.confirm(e,valid)=='REPLAY'
assert s.select('normal')[0]['score']==0
assert s.confirm(event('s2','sample1','normal','꽃','꼿'),valid)=='REJECT_SAMPLE_REBIND'
assert s.confirm(event('s1','sample1','fast','꽃','꼿'),valid)=='REJECT_SAMPLE_REBIND'
# More alignments in same capture session cannot inflate evidence.
assert s.confirm(event('s1','sample2','normal','꽃','꼿'),valid)=='ADDED'
assert s.select('normal')[0]['score']==0
assert s.confirm(event('s2','sample3','normal','꽃','꼿','INDEPENDENT_VERIFIED_ALIGNMENT'),valid)=='ADDED'
assert s.select('normal')[0]['id']=='p02'
assert s.select('whisper')[0]['score']==s.select('fast')[0]['score']==0
# Different mode retains independent targeting.
assert s.confirm(event('w1','sample4','whisper','밖','박'),valid)=='ADDED'
assert s.confirm(event('w2','sample5','whisper','밖','박'),valid)=='ADDED'
assert any(r['score']>0 for r in s.select('whisper'))
assert s.select('fast')[0]['score']==0
# Same alignment with conflicting independently-confirmed answer invalidates all of its votes.
assert s.confirm(event('s2','sample3','normal','꽃','꽃','INDEPENDENT_VERIFIED_ALIGNMENT'),valid)=='CONFLICT_ABSTAIN'
assert s.select('normal')[0]['score']==0
# Prompt alone, unconfirmed ASR, tampering, identical prompt/transcript ID rejected.
assert s.confirm(event('x','bad','normal','꽃','꼿','ASR_FINAL_ONLY'),valid)=='REJECT_UNVERIFIED'
bad=event('x','bad','normal','꽃','꼿');bad['actual']='꽂'
assert s.confirm(bad,valid)=='REJECT_RECEIPT'
bad=event('x','bad','normal','꽃','꼿');bad['actual_transcript_id']=bad['displayed_prompt_id'];bad['receipt']=sig(bad)
assert s.confirm(bad,valid)=='REJECT_IDENTITY'
assert all('잡음' not in p[1] for p in PROMPTS)
assert any('GitOps' in p[1] for p in PROMPTS)
print(json.dumps({'status':'PASS','empty_evidence_general_equal_rank':True,'100_replays_ignored':True,'same_session_no_inflation':True,'same_sample_rebind_rejected':True,
  'distinct_mode_isolation':True,'conflicting_alignment_abstains':True,'unverified_and_prompt_self_training_rejected':True,
  'no_noise_prompt':True,'whisper_top_synthetic':s.select('whisper')[:3]},ensure_ascii=False,indent=2))

review_selector=Selector();review=RepeatReview(review_selector)
# Fixture registry contains actual existing candidate/selected text by original revision.
known_sources={
 ('original-1',1,'candidate-1'):('불확실 후보','UNCERTAIN_EXISTING_CANDIDATE'),
 ('original-2',1,'selected-2'):('확인 문장','OWNER_CONFIRMED_TEXT'),
 ('original-3',1,'selected-3'):('새 확인 문장','OWNER_CONFIRMED_TEXT')}
def source_valid(original,rev,id,text,kind):return known_sources.get((original,rev,id))==(text,kind)
assert review.suggest(review_id='fake',original_id='original-1',revision=1,mode='normal',
 original_text='기존 원문',chosen_text='새로 발명한 문장',kind='UNCERTAIN_EXISTING_CANDIDATE',low_confidence=True,
 source_id='candidate-1',source_validator=source_valid)=='REJECT_TEXT_PROVENANCE'
assert review.suggest(review_id='review-1',original_id='original-1',revision=1,mode='normal',
  original_text='기존 받아쓰기 원문',chosen_text='불확실 후보',kind='UNCERTAIN_EXISTING_CANDIDATE',
  low_confidence=True,source_id='candidate-1',source_validator=source_valid)=='DISPLAY_ONLY'
old=review.active.copy()
assert '정답 아님' in old['label'] and old['automatic_capture'] is False and old['asr_context'] is None
assert review_selector.counts('normal')=={}
e=event('repeat-s1','repeat-a','normal','꽃','꼿')
e.update(review_id='review-1',original_id='original-1',original_revision=1,alignment_verified=True,owner_confirmed_repeat=False)
e['receipt']=sig(e)
assert review.confirmed_repeat(e,valid,current_original_revision=1)=='REJECT_UNVERIFIED_REPEAT'
assert review.active==old and review_selector.counts('normal')=={}
e['owner_confirmed_repeat']=True;e['receipt']=sig(e)
assert review.confirmed_repeat(e,valid,current_original_revision=2)=='REJECT_STALE'
assert review.confirmed_repeat(e,valid,current_original_revision=1)=='ADDED'
assert review.active is None and old['original_text']=='기존 받아쓰기 원문'
assert review.confirmed_repeat(e,valid,current_original_revision=1)=='REJECT_STALE'
assert review_selector.select('normal')[0]['score']==0
assert review.suggest(review_id='review-2',original_id='original-2',revision=1,mode='normal',
  original_text='원문 유지',chosen_text='확인 문장',kind='OWNER_CONFIRMED_TEXT',owner_selected=False,
  low_confidence=True)=='REJECT_UNCONFIRMED'
assert review.suggest(review_id='review-2',original_id='original-2',revision=1,mode='normal',
  original_text='원문 유지',chosen_text='확인 문장',kind='OWNER_CONFIRMED_TEXT',owner_selected=True,
  low_confidence=True,source_id='selected-2',source_validator=source_valid)=='DISPLAY_ONLY'
assert review.dismiss('review-2')=='DISMISSED' and review.active is None
assert review_selector.counts('normal')=={'coda:\u11be':1,'syllable:꽃':1}
assert review_selector.select('normal')[0]['score']==0
assert review.suggest(review_id='review-2',original_id='original-2',revision=1,mode='normal',
  original_text='원문 유지',chosen_text='확인 문장',kind='OWNER_CONFIRMED_TEXT',owner_selected=True,
  low_confidence=True)=='REJECT_ACTIVE_OR_CLOSED'
assert review.suggest(review_id='review-3',original_id='original-3',revision=1,mode='normal',
  original_text='원문',chosen_text='새 확인 문장',kind='OWNER_CONFIRMED_TEXT',owner_selected=True,
  low_confidence=True,source_id='selected-3',source_validator=source_valid)=='DISPLAY_ONLY'
replay=dict(e,review_id='review-3',original_id='original-3');replay['receipt']=sig(replay)
assert review.confirmed_repeat(replay,valid,current_original_revision=1)=='REPLAY'
assert review_selector.select('normal')[0]['score']==0
print('PASS: low-confidence text-only reread, uncertain label, explicit verified repeat, stale/dismiss/replay, original retained, no ASR context or capture')

from uncertainty import priority,Span,CorrectionReview
good=dict(scope='synthetic-context',speech_evidence_verified=True,speech_likelihood=.92,
          recognition_confidence=.3,energy=1.8,context_speech_energy=1.)
assert priority(good)>0
assert priority(dict(good,energy=.8)) is None
assert priority(dict(good,speech_likelihood=.1)) is None # strong noise must not prompt
assert priority(dict(good,recognition_confidence=None)) is None
assert priority(dict(good,recognition_confidence=.8)) is None
assert priority(dict(good,context_speech_energy=None)) is None
assert priority(dict(good,speech_evidence_verified=False)) is None
# Scale both energies: relative priority unchanged; no absolute threshold.
assert abs(priority(good)-priority(dict(good,energy=18.,context_speech_energy=10.)))<1e-12
a=Span('original-A',1,'s1','laneA',True,'원문 A',(1,2,3,4,5),'route-x',True,True)
b=Span('original-B',1,'s1','laneB',True,'원문 B',(9,8,7,6,5),'route-x',True,True)
c=Span('original-C',1,'s2','laneC',True,'원문 C',(1,2,3,4,5),'route-x',True,True)
r=CorrectionReview()
q=dict(id='corr1',correction_sample_id='capture-c1',explicit_owner_intent=True,owner_confirmed_text=True,verified_alignment=True,
       source='SYNTHETIC_ACOUSTIC_FIXTURE_V1',tokens=(1,2,3,4,5),route='route-x',
       corrected_text='확인된 수정문',chosen_session='s1',bound_original_id='original-A',bound_original_revision=1,expected_lane='laneA')
q['receipt']=sig(q)
revs={'original-A':1,'original-B':1,'original-C':1}
status,o=r.correct(q,[a,b,c],revs,valid)
assert status=='APPENDED_CORRECTION' and o['original']=='원문 A' and a.original=='원문 A'
assert r.correct(q,[a,b,c],revs,valid)[0]=='REJECT_REPLAY'
def request(**changes):
    z=dict(q,id='corr2',correction_sample_id='capture-c2') ;z.update(changes);z['receipt']=sig(z);return z
assert r.correct(request(correction_sample_id='capture-c1'),[a,b,c],revs,valid)[0]=='REJECT_REPLAY'
assert r.correct(request(),[a,b,c],dict(revs,**{'original-A':2}),valid)[0]!='APPENDED_CORRECTION'
assert r.correct(request(expected_lane='laneB'),[a,b,c],revs,valid)[0]=='ABSTAIN_LANE'
# An equally near competing lane in the same selected session must abstain.
from dataclasses import replace
b_tie=replace(b,tokens=a.tokens)
assert r.correct(request(),[a,b_tie,c],revs,valid)[0]=='ABSTAIN_AMBIGUOUS'
assert r.correct(request(bound_original_id='original-B'),[a,b,c],revs,valid)==('ABSTAIN_CONFIRM_CANDIDATE','original-A')
assert r.correct(request(tokens=(99,98)),[a,b,c],revs,valid)[0]=='ABSTAIN_WEAK'
assert r.correct(request(chosen_session=None),[a,b,c],revs,valid)[0]=='REJECT_SCOPE'
assert r.correct(request(explicit_owner_intent=False),[a,b,c],revs,valid)[0]=='REJECT_UNVERIFIED'
assert r.correct(request(source='WHISPER_TEXT_BPE'),[a,b,c],revs,valid)[0]=='REJECT_UNVERIFIED'
assert r.correct(request(verified_alignment=False),[a,b,c],revs,valid)[0]=='REJECT_UNVERIFIED'
assert r.correct(request(chosen_session=None,verified_lane='laneA',lane_verified=False),[a,b,c],revs,valid)[0]=='REJECT_SCOPE'
assert r.correct(request(chosen_session=None,verified_lane='laneA',lane_verified=True),[a,b,c],revs,valid)[0]=='APPENDED_CORRECTION'
assert len(r.overlays)==2 and a.original=='원문 A'
print('PASS: relative energy+verified speech+low confidence triage; scoped unique strong-match correction, tie/lane/stale/replay/no-evidence abstain, immutable original')

from synthetic_eval import SyntheticConsistency
sim=SyntheticConsistency()
# These are deliberately synthetic text responses, not actual TTS or ASR.
fixtures={
 'sim-ok':('회의를 시작합니다.','회의를 시작합니다.'),
 'sim-wrong':('회의를 시작합니다.','회이 시작합니다.'),
 'sim-norm':('GitOps 배포 확인.','gitops 배포 확인'),
 'sim-fast':('회의를 시작합니다.','회의 시작'),
}
def synth(i):
 r,h=fixtures[i]
 return dict(sample_id=i,source='SYNTHETIC_TEXT_FIXTURE',reference_text=r,hypothesis_text=h,
             producer='synthetic_fixture_v1',mode='TEXT_ONLY_SIMULATED',condition={'sim-ok':'normal','sim-wrong':'whisper_simulated','sim-norm':'normal','sim-fast':'fast1.5_pitch_preserved_simulated'}[i],generated_hypothesis_id='generated-2' if i=='sim-norm' else 'generated-1')
def valid_fixture(e):
 return e['sample_id'] in fixtures and e==synth(e['sample_id'])
existing_counts=review_selector.counts('normal').copy()
existing_overlays=list(r.overlays)
for i in fixtures:
 status,m=sim.evaluate(synth(i),valid_fixture)
 assert status=='EVALUATED_SIMULATED'
 assert not m['actual_human_confirmation'] and not m['eligible_for_real_learning']
 assert not m['actual_TTS_ASR'] and not m['real_transcript_modified']
 assert 'reference_text' not in m and 'hypothesis_text' not in m
assert sim.results['sim-ok']['exact_text_match']
assert sim.results['sim-wrong']['edit_count']>0
assert not sim.results['sim-norm']['exact_text_match'] and sim.results['sim-norm']['normalized_match']
for _ in range(100):assert sim.evaluate(synth('sim-ok'),valid_fixture)[0]=='REPLAY'
assert len(sim.results)==4
summary=sim.summary()
assert summary['unique_generated_hypotheses']==2 and summary['independent_human_confirmations']==summary['human_ground_truth_count']==0
assert summary['per_condition']['normal']['edits']==0
assert summary['per_condition']['whisper_simulated']['edits']>0
assert summary['per_condition']['fast1.5_pitch_preserved_simulated']['edits']>0
assert sim.evaluate(dict(synth('sim-ok'),sample_id='duplicate-generated-mode'),lambda e:True)[0]=='REJECT_DUPLICATE_CONDITION'
assert sim.evaluate(dict(synth('sim-ok'),hypothesis_text='다른 응답'),valid_fixture)[0]=='REJECT_FIXTURE'
assert sim.evaluate(dict(synth('sim-ok'),actual_transcript_id='private-real'),valid_fixture)[0]=='REJECT_PROVENANCE'
assert sim.evaluate(dict(synth('sim-ok'),source='REAL_USER_ASR'),valid_fixture)[0]=='REJECT_PROVENANCE'
assert sim.evaluate(dict(synth('sim-ok'),reference_text='private-like unregistered text'),valid_fixture)[0]=='REJECT_FIXTURE'
assert review_selector.counts('normal')==existing_counts and r.overlays==existing_overlays
print('PASS: isolated text-only simulated roundtrip exact/normalized/edit, no human confirmation, replay or real learning, no audio')

# NEW reconstruction tests for lost later contrast/curriculum commit behaviors.
from contrast import select as contrast_select
from curriculum import Curriculum,STAGES,units
k=Selector()
assert contrast_select(k,'normal','낫')['status']=='ABSTAIN_NO_CONFIRMED_ERROR'
assert contrast_select(k,'normal','없는단어')['status']=='ABSTAIN_UNKNOWN'
for s in ('h1','h2'):assert k.confirm(event(s,'sample-'+s,'normal','낫','낮'),valid)=='ADDED'
z=contrast_select(k,'normal','낫')
assert z['status']=='AMBIGUOUS_HOMOPHONES' and z['margin']==0 and not z['automatic_correction']
assert {x['word'] for x in z['candidates']}=={'낮','낯','낱'}
assert all(x['rank']==1 and x['pronunciation']=='낟' for x in z['candidates'])
assert contrast_select(k,'normal','낫','connected')['status']=='ABSTAIN_CONTEXT'
assert contrast_select(k,'whisper','낫')['status']=='ABSTAIN_NO_CONFIRMED_ERROR'
for s in ('j1','j2'):assert k.confirm(event(s,'sample-'+s,'whisper','불','풀'),valid)=='ADDED'
z=contrast_select(k,'whisper','불')
assert z['status']=='CONTRAST_REVIEW_ONLY' and z['margin']==0 and all(x['rank']==1 and x['pronunciation'] is None for x in z['candidates'])
assert contrast_select(k,'normal','불')['status']=='ABSTAIN_NO_CONFIRMED_ERROR'
assert sim.summary()['human_ground_truth_count']==0
a=Selector();c=Curriculum(a)
assert c.next('normal','p1')['text']=='가 나 다 라'
assert c.next('invalid','p1')['status']=='ABSTAIN_CONTEXT'
def coverage(stage,sessions):
 for sess in sessions:
  for unit in sorted(set.union(*(units(t) for t in STAGES[stage][1]))):
   assert a.confirm(event(sess,f's-{stage}-{sess}-{unit}','normal',unit,unit),valid) in ('ADDED','REPLAY')
coverage(0,['s1']);assert c.next('normal','p2')['stage']=='basic_CV'
coverage(0,['s1']);assert c.next('normal','p3')['stage']=='basic_CV'
coverage(0,['s2']);assert c.next('normal','p4')['stage']=='coda_contrast'
assert c.next('whisper','p4')['text']=='가 나 다 라'
coverage(1,['s3','s4']);assert c.next('normal','p5')['stage']=='word_contrast'
coverage(2,['s5','s6']);assert c.next('normal','p6')['stage']=='natural_sentence'
for sess in ['w1','w2','w3']:assert a.confirm(event(sess,'err-'+sess,'normal','가','나'),valid)=='ADDED'
assert c.next('normal','repeat')['text']=='가 나 다 라'
assert c.next('normal','repeat')['status']=='PAUSE_UNRESOLVED'
assert c.next('fast','repeat')['text']=='가 나 다 라'
assert all('잡음' not in t for _,items in STAGES for t in items)
print('PASS: reconstructed contrast/curriculum, homophone ties, independent mode progression, error reopen and bounded practice session')
