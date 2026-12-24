"""Text-only simulated round-trip evaluation. No actual TTS, ASR, audio, or playback."""
import re,unicodedata,hashlib,json
from uncertainty import distance
class SyntheticConsistency:
    """Isolated test-only records. Does not accept or hold real transcript references."""
    def __init__(self):self.results={};self._fingerprints={};self._conditions={}
    @staticmethod
    def units(text):
        return re.findall(r'[가-힣]|[a-z0-9]+',unicodedata.normalize('NFC',text).casefold())
    def evaluate(self,event,fixture_validator):
        # No owner transcript IDs, private text, audio path, live mic injection or human confirmation.
        exact_fields={'sample_id','source','reference_text','hypothesis_text','producer','mode','condition','generated_hypothesis_id'}
        if set(event)!=exact_fields or event['source']!='SYNTHETIC_TEXT_FIXTURE' or event['mode']!='TEXT_ONLY_SIMULATED':
            return 'REJECT_PROVENANCE',None
        if not event['sample_id'] or not event['generated_hypothesis_id'] or event['condition'] not in ('normal','whisper_simulated','fast1.5_pitch_preserved_simulated') or not fixture_validator(event):return 'REJECT_FIXTURE',None
        r=self.units(event['reference_text']);h=self.units(event['hypothesis_text'])
        if not r:return 'REJECT_EMPTY',None
        # Keep only metrics; fixture text itself is not persisted in result.
        prior=self.results.get(event['sample_id'])
        # Validator binds stable immutable fixture IDs to both exact text fields, so replay is same.
        fingerprint=hashlib.sha256(json.dumps(event,sort_keys=True,ensure_ascii=False).encode()).hexdigest()
        if prior is not None:
            if self._fingerprints[event['sample_id']]!=fingerprint:return 'REJECT_CONFLICT',None
            return 'REPLAY',prior
        group=(event['generated_hypothesis_id'],event['condition'])
        if group in self._conditions:return 'REJECT_DUPLICATE_CONDITION',None
        edits=round(distance(tuple(r),tuple(h))*max(len(r),len(h)))
        out=dict(source='SYNTHETIC_ONLY',mode='TEXT_ONLY_SIMULATED',condition=event['condition'],generated_hypothesis_id=event['generated_hypothesis_id'],reference_units=len(r),hypothesis_units=len(h),
          exact_text_match=event['reference_text']==event['hypothesis_text'],
          normalized_match=r==h,edit_count=edits,normalized_MER=edits/len(r),
          actual_human_confirmation=False,eligible_for_real_learning=False,
          actual_TTS_ASR=False,real_transcript_modified=False)
        self.results[event['sample_id']]=out;self._fingerprints[event['sample_id']]=fingerprint;self._conditions[group]=event['sample_id']
        return 'EVALUATED_SIMULATED',out
    def summary(self):
        per={}
        for r in self.results.values():
            m=per.setdefault(r['condition'],dict(samples=0,edits=0,reference_units=0))
            m['samples']+=1;m['edits']+=r['edit_count'];m['reference_units']+=r['reference_units']
        return {'per_condition':per,'unique_generated_hypotheses':len({r['generated_hypothesis_id'] for r in self.results.values()}),
                'independent_human_confirmations':0,'human_ground_truth_count':0}
