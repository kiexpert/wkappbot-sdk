"""Exact licensed test shard utterance archive; no word truth, no raw persistence."""
from pathlib import Path
import hashlib,json,subprocess,collections
import pyarrow.parquet as pq
import rank15_core as rank
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
K=D/'public-test-identities.parquet'
PIN='2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502'
TERMS='기술 컴퓨터 인터넷 소프트웨어 데이터 전자 통신 시스템 프로그램 네트워크 서버 정보 디지털 인공지능 반도체 스마트폰 보안 온라인 기기 기계 알고리즘 연구 과학 모바일 웹 전산'.split()
def decode(a):
 return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'],input=a,capture_output=True,check=True,timeout=30).stdout
def load():
 assert H(K.read_bytes())==PIN
 b=pq.read_table(K).to_pylist()
 assert len(b)==457 and len({r['id'] for r in b})==457 and len({r['speaker_id'] for r in b})==10
 for i,r in enumerate(b):
  terms=[t for t in TERMS if t in r['text']]
  if terms:yield i,r,terms
def main():
 out=[]
 for i,b,terms in load():
  src=b['audio']['bytes'];pcm=decode(src);codes=rank.sketch(pcm);blob=rank.pack_codes(codes)
  assert rank.valid_sequence(codes)
  out.append(dict(source_id=b['id'],speaker_source_group=str(b['speaker_id']),chapter_id=b['chapter_id'],mirror_row=i,source_sha=H(src),pcm_sha=H(pcm),sample_count=len(pcm)//2,sample_rate=16000,transcript_sha=H(b['text'].encode()),transcript_scope='FULL_READ_SENTENCE',terms_present_unaligned=terms,feature_scope='FULL_UTTERANCE_ONLY',rank15=codes,rank_sha=H(blob),role='PUBLIC_TEST_ARCHIVE_ONLY',licensed='CC BY 4.0',mode='HUMAN_NORMAL_READ',noise='UNMEASURED',human_word_verified=False,training=False,standard=False,autoaccept=False))
 assert len(out)==33
 assert len({r['source_sha'] for r in out})==len(out)
 res=dict(scope='Zeroth CC BY4 official test archive; 33 term-bearing sentence recordings, not word-aligned or YouTuber; actual utterance Rank15 only',source=dict(mirror='kresnik/zeroth_korean',revision='1fe937899f828af822293d05e086200946088bdf',sha=PIN),full_test_rows=457,full_test_speaker_groups=10,selected_rows=len(out),selected_speaker_groups=len({r['speaker_source_group']for r in out}),term_counts=dict(collections.Counter(t for r in out for t in r['terms_present_unaligned'])),rows=out)
 (D/'utterance-archive.json').write_text(json.dumps(res,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps({k:v for k,v in res.items() if k!='rows'},ensure_ascii=False))
if __name__=='__main__':main()
