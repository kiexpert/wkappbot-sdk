"""Original high-difficulty text holdout; not measured phonetics."""
import hashlib,unicodedata,re
from uncertainty import distance
STANDARD='https://korean.go.kr/kornorms/regltn/regltnView.do?regltn_code=0002'
MODES=('normal','whisper','fast1.5_pitch_preserved')
DATA=[
 ('H01','빨간 뿔 모양 풀 장식과 파란 불빛 장식을 따로 펼쳐 놓았어요.','plain_tense_aspirated_labial',None),
 ('H02','단단한 돌을 다듬던 딸이 톱을 들고 틀어진 틈을 맞췄어요.','plain_tense_aspirated_coronal',None),
 ('H03','쌀을 씻던 손으로 살짝 쌀통을 쓸지 말고 수건부터 써요.','similar_sibilant_onsets',None),
 ('H04','콩깍지 깎는 가게에서 깍둑 썬 감자와 갓 깐 콩을 골랐어요.','repeated_velar_onsets',None),
 ('H05','작은 자주색 잔과 짙은 청색 찻잔을 차례차례 정리했어요.','similar_affricates',None),
 ('H06','옆집 여덟 아이가 흙을 밟으며 닭을 돌보고 꽃을 꺾었어요.','complex_coda_linking','13,14'),
 ('H07','책상 밖 작은 책꽂이에 꽂아 둔 책을 꺼내 꼼꼼히 읽었어요.','coda_tensification','9,23'),
 ('H08','밭 앞 좁은 길목에서 맑게 갠 하늘 아래 낮빛을 바라봤어요.','coda_context_linking','9,13,14'),
 ('H09','낱낱이 살펴보니 낫을 든 사람과 낯선 사람은 낮에 만났어요.','isolated_homophones_context_disambiguation','8,9'),
 ('H10','끝까지 읽은 글과 읽지 못한 글을 곁에 놓고 뜻을 비교했어요.','complex_coda_following_consonant','10,23'),
 ('H11','강 건너 큰 길 끝 가게에서 귀에 꽂는 작은 기기를 구했어요.','repeated_similar_syllables',None),
 ('H12','들판의 들꽃을 들고 들른 식당에서 된장국과 돌솥밥을 골랐어요.','repetitions_coda_context','9,23'),
 ('H13','검수자는 GitOps, GitHub, Git CLI의 결과를 구별해 CI 로그를 확인했어요.','Korean_English_technical_near_terms',None),
 ('H14','MCP 토큰과 API 키를 혼동하지 말고 보호된 GPU 작업을 점검해요.','Korean_English_abbreviation_contrast',None),
 ('H15','빠른 배포보다 바른 배포가 낫지만 바쁜 팀은 버전 번호부터 확인해요.','similar_syllables_and_coda','8,9'),
 ('H16','작게 말한 작가와 짧게 말한 참가자의 문장을 차근차근 구분해 적어요.','similar_syllables_coda_linking','13,14')]
def key(s):return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if c.isalnum())
def units(s):return re.findall(r'[가-힣]|[a-z0-9]+',unicodedata.normalize('NFC',s).casefold())
def manifest():
 seen=set();result=[]
 for id,text,feature,article in DATA:
  k=key(text);assert k and k not in seen;seen.add(k)
  src=hashlib.sha256(k.encode()).hexdigest()
  result.append(dict(id=id,text=text,origin='ORIGINAL_TEXT_CHALLENGE',source_id=src,split='HOLDOUT_ONLY',feature=feature,
    standard_context_source=STANDARD if article else None,standard_articles=article,difficulty_label='DESIGNATED_TEXT_CHALLENGE_NOT_MEASURED',
    mode_slots={m:'UNVERIFIED' for m in MODES},actual_observations=0,eligible_for_training=False))
 return result
class TextChallengeMetrics:
 def __init__(self):self.metric={}
 def evaluate(self,id,mode,fixture_text):
  matches=[r for r in manifest() if r['id']==id]
  if len(matches)!=1 or mode not in MODES:return 'REJECT_SCOPE',None
  r=matches[0];k=(r['source_id'],mode)
  if k in self.metric:return 'REPLAY',self.metric[k]
  x,y=units(r['text']),units(fixture_text)
  edits=round(distance(x,y)*max(len(x),len(y)))
  m=dict(source_id=r['source_id'],mode=mode,reference_units=len(x),edit_count=edits,status='SYNTHETIC_TEXT_ONLY',actual_audio=False,actual_human_confirmation=False,train=False)
  self.metric[k]=m;return 'EVALUATED_SYNTHETIC',m
 def summary(self):return dict(condition_rows=len(self.metric),distinct_source_count=len({k[0] for k in self.metric}),independent_human_count=0,actual_audio_count=0)
