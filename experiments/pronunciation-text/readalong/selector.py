"""Text-only calibration prompt selector; synthetic proof, no recording or ASR integration."""
import unicodedata, collections, json
MODES=('normal','whisper','fast')
PROMPTS=(
 ('p01','따뜻한 차를 준비하고 책을 천천히 읽어요.'),
 ('p02','값비싼 꽃병 옆에 맑은 물을 놓았어요.'),
 ('p03','밖에 비가 와서 우산을 꼭 챙겼어요.'),
 ('p04','회의에서 배포 일정과 변경 사항을 확인했어요.'),
 ('p05','깃허브에서 GitOps 배포 상태와 CI 결과를 확인해요.'),
 ('p06','쿠버네티스 노드와 MCP 연결 상태를 점검해요.'),
 ('p07','짧은 문장을 정확하게 읽고 잠깐 쉬어요.'),
 ('p08','새벽녘 바람이 불고 햇빛이 밝아졌어요.'),
 ('p09','오늘은 서울역에서 친구를 만나 함께 걸어요.'),
 ('p10','읽고 싶은 책과 익숙한 음악을 골랐어요.'),
)
def features(s):
    out=set()
    for c in unicodedata.normalize('NFC',s):
        if '\uac00'<=c<='\ud7a3':
            j=unicodedata.normalize('NFD',c)
            out.add('syllable:'+c)
            out.add('onset:'+j[0]);out.add('vowel:'+j[1])
            if len(j)==3:out.add('coda:'+j[2])
    return out
class Selector:
    def __init__(self):
        self.evidence={}
        self.sample_owner={}
    def confirm(self, event, receipt_validator):
        """An externally verified alignment atom, never generated from the shown prompt.
        Actual owner confirmation or independent verifier must bind sample + mode + target + actual + alignment.
        No raw audio, no self-confirmation. Fixture validator is synthetic only.
        """
        if event.get('mode') not in MODES or event.get('kind') not in ('OWNER_CONFIRMED','INDEPENDENT_VERIFIED_ALIGNMENT'):
            return 'REJECT_UNVERIFIED'
        if not event.get('session') or not event.get('sample') or not event.get('actual_transcript_id') or event.get('actual_transcript_id')==event.get('displayed_prompt_id'):
            return 'REJECT_IDENTITY'
        t=event.get('target','');a=event.get('actual','')
        # Explicit alignment must be supplied, not inferred from the shown prompt.
        if len(t)!=1 or not '\uac00'<=t<='\ud7a3' or not (len(a)==1 and '\uac00'<=a<='\ud7a3'):
            return 'REJECT_ALIGNMENT'
        if not receipt_validator(event):return 'REJECT_RECEIPT'
        previous=self.sample_owner.get(event['sample'])
        if previous is not None and previous!=(event['session'],event['mode'],event['actual_transcript_id']):
            return 'REJECT_SAMPLE_REBIND'
        self.sample_owner[event['sample']]=(event['session'],event['mode'],event['actual_transcript_id'])
        key=(event['session'],event['sample'],event.get('alignment_id'))
        if not key[2]:return 'REJECT_ALIGNMENT'
        value=(event['mode'],t,a,event['actual_transcript_id'])
        old=self.evidence.get(key)
        if old is None:self.evidence[key]={value};return 'ADDED'
        if value in old:return 'REPLAY'
        old.add(value);return 'CONFLICT_ABSTAIN'
    def counts(self,mode):
        if mode not in MODES:raise ValueError('mode')
        # Only distinct independent sessions per feature. Error is evidence of ASR mismatch,
        # not proof of the person's speech deficiency.
        sessions=collections.defaultdict(set)
        for (session,sample,align),vals in self.evidence.items():
            if len(vals)!=1:continue
            m,t,a,_=next(iter(vals))
            if m!=mode or t==a:continue
            # Include differing jamo slots only; actual supplied alignment.
            target=features(t); actual=features(a)
            for f in target-actual:sessions[f].add(session)
        return {f:len(ss) for f,ss in sessions.items()}
    def select(self,mode):
        counts=self.counts(mode)
        # Never infer individual weaknesses from one session. Equal frequency score = equal rank.
        reliable={f:n for f,n in counts.items() if n>=2}
        rows=[]
        for id,text in PROMPTS:
            coverage=features(text)
            hit=sorted(coverage & reliable.keys())
            rows.append(dict(id=id,displayed_prompt=text,score=sum(reliable[f] for f in hit),confirmed_ASR_features=hit,
                             status='TARGETED_ASR_PRACTICE' if hit else 'GENERAL_PRACTICE'))
        rows.sort(key=lambda x:(-x['score'],x['id']))
        ranks={s:i+1 for i,s in enumerate(sorted({x['score'] for x in rows},reverse=True))}
        for r in rows:r['rank']=ranks[r['score']]
        return rows

class RepeatReview:
    """Separate text display for a requested re-read; never starts capture or changes transcript."""
    def __init__(self,selector):
        self.selector=selector
        self.active=None
        self.closed=set()
    def suggest(self,*,review_id,original_id,revision,mode,original_text,chosen_text,kind,
                low_confidence,owner_selected=False,source_id=None,source_validator=None):
        # No inference from ASR confidence alone. An existing text candidate only.
        if not low_confidence or mode not in MODES or not original_id or revision<1 or not review_id:
            return 'REJECT_CONTEXT'
        if review_id in self.closed or self.active is not None:return 'REJECT_ACTIVE_OR_CLOSED'
        if kind=='OWNER_CONFIRMED_TEXT' and not owner_selected:return 'REJECT_UNCONFIRMED'
        if kind not in ('OWNER_CONFIRMED_TEXT','UNCERTAIN_EXISTING_CANDIDATE') or not chosen_text.strip():
            return 'REJECT_TEXT_SOURCE'
        if not source_id or source_validator is None or not source_validator(original_id,revision,source_id,chosen_text,kind):
            return 'REJECT_TEXT_PROVENANCE'
        # An uncertain candidate stays visibly labeled, never promoted as gold.
        self.active=dict(review_id=review_id,original_id=original_id,revision=revision,mode=mode,
            original_text=original_text,displayed_prompt=chosen_text,
            label='다시 읽기 (확인된 문장)' if kind=='OWNER_CONFIRMED_TEXT' else '다시 읽기 (불확실한 후보, 정답 아님)',
            kind=kind,source_id=source_id,automatic_capture=False,asr_context=None)
        return 'DISPLAY_ONLY'
    def dismiss(self,review_id):
        if not self.active or self.active['review_id']!=review_id:return 'REJECT_STALE'
        self.closed.add(review_id);self.active=None;return 'DISMISSED'
    def confirmed_repeat(self,event,receipt_validator,*,current_original_revision):
        p=self.active
        if not p or p['review_id']!=event.get('review_id') or p['revision']!=current_original_revision:
            return 'REJECT_STALE'
        if (event.get('original_id')!=p['original_id'] or event.get('original_revision')!=p['revision']
            or event.get('mode')!=p['mode'] or event.get('kind')!='OWNER_CONFIRMED'
            or event.get('alignment_verified') is not True or event.get('owner_confirmed_repeat') is not True):
            return 'REJECT_UNVERIFIED_REPEAT'
        # The owner confirmation covers actual repeat alignment and expected target, not displayed text itself.
        if event.get('actual_transcript_id') in (p['original_id'],event.get('displayed_prompt_id'),p['review_id']):
            return 'REJECT_IDENTITY'
        result=self.selector.confirm(event,receipt_validator)
        if result in ('ADDED','REPLAY','CONFLICT_ABSTAIN'):
            self.closed.add(p['review_id']);self.active=None
        return result
