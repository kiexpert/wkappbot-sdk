"""Synthetic-only energy/recognition triage and explicit correction candidate matching."""
from dataclasses import dataclass
def priority(e):
    # Synthetic policy constants; no fixed physical dB or production calibration.
    if e.get('scope') is None or e.get('speech_evidence_verified') is not True:return None
    if e.get('speech_likelihood') is None or e.get('recognition_confidence') is None:return None
    if not 0<=e['speech_likelihood']<=1 or not 0<=e['recognition_confidence']<=1:return None
    if e['speech_likelihood']<.8 or e['recognition_confidence']>=.55:return None
    energy,context=e.get('energy'),e.get('context_speech_energy')
    if energy is None or context is None or energy<0 or context<=0:return None
    # relative energy from same context, not acoustic speech/classification itself
    ratio=energy/context
    if ratio<1.25:return None
    return ratio*(1-e['recognition_confidence'])

def distance(a,b):
    if not a or not b:return 1.
    prev=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        row=[i]+[0]*len(b)
        for j,y in enumerate(b,1):row[j]=min(row[j-1]+1,prev[j]+1,prev[j-1]+(x!=y))
        prev=row
    return prev[-1]/max(len(a),len(b))

@dataclass(frozen=True)
class Span:
    id:str;revision:int;session:str;lane:str|None;lane_verified:bool
    original:str;tokens:tuple;route:str;uncertain:bool;verified_alignment:bool
    source:str='SYNTHETIC_ACOUSTIC_FIXTURE_V1'

class CorrectionReview:
    """Only supplied bounded owner-approved scope, no private global scan or actual token producer."""
    def __init__(self):
        self.overlays=[]
        self.done=set()
        self.done_samples=set()
    def correct(self,request,spans,current_revisions,verify_receipt):
        if not request.get('id') or not request.get('correction_sample_id') or request['id'] in self.done or request['correction_sample_id'] in self.done_samples:return 'REJECT_REPLAY',None
        if not (request.get('explicit_owner_intent') and request.get('owner_confirmed_text') and request.get('verified_alignment')
          and request.get('source')=='SYNTHETIC_ACOUSTIC_FIXTURE_V1' and request.get('tokens')
          and request.get('route') and request.get('corrected_text') and verify_receipt(request)):
            return 'REJECT_UNVERIFIED',None
        # Exactly one permitted local scope: owner-chosen session or pre-verified lane.
        chosen=request.get('chosen_session');lane=request.get('verified_lane')
        if bool(chosen)==bool(lane):return 'REJECT_SCOPE',None
        if lane and not request.get('lane_verified'):return 'REJECT_SCOPE',None
        scored=[]
        for s in spans:
            if s.source!='SYNTHETIC_ACOUSTIC_FIXTURE_V1' or s.route!=request['route'] or not s.verified_alignment or not s.uncertain:continue
            if chosen and s.session!=chosen:continue
            if lane and (not s.lane_verified or s.lane!=lane):continue
            # STALE rows cannot be used to override current original revision.
            if current_revisions.get(s.id)!=s.revision:continue
            d=distance(request['tokens'],s.tokens)
            scored.append((d,s))
        scored.sort(key=lambda x:(x[0],x[1].id))
        if not scored:return 'ABSTAIN_NO_EVIDENCE',None
        best,s=scored[0]
        if best>.10:return 'ABSTAIN_WEAK',None
        if len(scored)>1 and scored[1][0]-best<.20:return 'ABSTAIN_AMBIGUOUS',None
        if s.id!=request.get('bound_original_id') or s.revision!=request.get('bound_original_revision'):
            return 'ABSTAIN_CONFIRM_CANDIDATE',s.id
        # Same selected session can contain multiple lanes. A competing similarly matched lane
        # was already included in margin test. If an explicit expected lane is provided, verify it.
        expected=request.get('expected_lane')
        if expected and (not s.lane_verified or s.lane!=expected):return 'ABSTAIN_LANE',None
        # Append only; target original is immutable. This is a synthetic correction policy proof.
        overlay=dict(request_id=request['id'],original_id=s.id,revision=s.revision,original=s.original,
                     corrected=request['corrected_text'],status='REVISABLE_CORRECTION')
        self.overlays.append(overlay);self.done.add(request['id']);self.done_samples.add(request['correction_sample_id'])
        return 'APPENDED_CORRECTION',overlay
