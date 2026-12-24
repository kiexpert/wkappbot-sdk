"""NEW reconstructed text-only Hangul progression, not exact old commit."""
from selector import MODES
import collections
STAGES=[
 ('basic_CV',('가 나 다 라','마 바 사 아','자 차 카 타','파 하 거 너','도 로 무 보','시 유 이 으')),
 ('coda_contrast',('밤 밥 반','산 살 삼','밖 박','낫 낮 낯 낱')),
 ('word_contrast',('불 풀 뿔','달 딸 탈','살 쌀')),
 ('natural_sentence',('오늘은 따뜻한 차를 마셔요.','회의에서 CI 결과를 확인해요.'))]
def units(t):return {c for c in t if '\uac00'<=c<='\ud7a3'}
class Curriculum:
 def __init__(self,selector):self.selector=selector;self.shown=set()
 def next(self,mode,practice_session):
  if mode not in MODES or not practice_session:return dict(status='ABSTAIN_CONTEXT')
  yes=collections.defaultdict(set);no=collections.defaultdict(set)
  for (session,sample,align),vs in self.selector.evidence.items():
   if len(vs)!=1:continue
   m,t,a,_=next(iter(vs))
   if m==mode:(yes if t==a else no)[t].add(session)
  def known(c):return len(yes[c])>=2 and len(yes[c])>len(no[c])
  for stage,items in STAGES:
   pending=[(i,w) for i,w in enumerate(items) if not all(known(c) for c in units(w))]
   if not pending:continue
   pending=[(i,w) for i,w in pending if (mode,practice_session,stage,i) not in self.shown]
   if not pending:return dict(status='PAUSE_UNRESOLVED',stage=stage)
   def score(w):return sum(len(no[c]) for c in units(w) if not known(c) and len(no[c])>=2)
   pending.sort(key=lambda p:(-score(p[1]),p[0]))
   i,w=pending[0];self.shown.add((mode,practice_session,stage,i))
   return dict(status='DISPLAY_ONLY',stage=stage,text=w,score=score(w),ties=sum(score(t)==score(w) for _,t in pending),
    asr_context=None,automatic_capture=False,homophone_warning='어말 / 낫 낮 낯 낱: 문맥 필요' if '낫' in w else None)
  return dict(status='COVERAGE_DEMONSTRATED',not_pronunciation_mastery=True)
