#!/usr/bin/env python3
"""Build spelling-frequency coursework, not acoustic pronunciation or training evidence."""
import sys,json,csv,hashlib,unicodedata
from pathlib import Path
from collections import Counter
if len(sys.argv)!=3 or sys.argv[1]!="--run":
    print("Usage: python3 rank.py --run FLEURS_KO_TRAIN_TSV")
    raise SystemExit(0 if len(sys.argv)==1 else 2)
p=Path(sys.argv[2]);sha=hashlib.sha256(p.read_bytes()).hexdigest()
assert sha=="5a943f1fdbb8534c09ac8a81d94418c0f04b030d56a1485ec72f57a9a34d7a58"
rows=list(csv.reader(p.open(encoding='utf8'),delimiter="\t"))
def nfc(s):return unicodedata.normalize('NFC',s)
def hangul(s):return [x for x in nfc(s) if '가'<=x<='힣']
sentences={}
normalization_differences=set()
for r in rows:
    assert len(r) in (6,7) and r[0].isdigit() and r[1].endswith(".wav")
    raw,canonical=nfc(r[2]),nfc(r[3])
    if hangul(raw)!=hangul(canonical):normalization_differences.add(r[0])
    assert r[0] not in sentences or sentences[r[0]]==canonical
    sentences[r[0]]=canonical
assert len(set(sentences.values()))==len(sentences)==1347
counts=Counter();df=Counter()
for s in sentences.values():
    h=hangul(s);counts.update(h);df.update(set(h))
total=sum(counts.values())
observed=sorted(counts,key=lambda c:(-counts[c],-df[c],ord(c)))
course=[];cum=0
for rank,c in enumerate(observed,1):
    stage="core_to_80pct" if cum<.8*total else ("expanded_to_95pct" if cum<.95*total else ("coverage_to_99pct" if cum<.99*total else "observed_tail"))
    cum+=counts[c]
    course.append(dict(syllable=c,frequency_rank=rank,token_count=counts[c],sentence_count=df[c],course_stage=stage,cumulative_fraction=round(cum/total,9)))
for c in map(chr,range(0xAC00,0xD7A4)):
    if c not in counts:course.append(dict(syllable=c,frequency_rank=None,token_count=0,sentence_count=0,course_stage="not_in_this_fixture",cumulative_fraction=None))
assert len(course)==len({r["syllable"] for r in course})==11172
assert sum(r["token_count"] for r in course)==total
assert all(r["sentence_count"]<=len(sentences) and r["sentence_count"]<=r["token_count"] for r in course)
result=dict(schema="spelling_frequency_prior_v1",source=dict(repo="google/fleurs",revision="2d546280e325800761eaf4216e272944d4391320",path="data/ko_kr/train.tsv",license="CC-BY-4.0",sha256=sha,recording_rows=len(rows),independent_sentence_ids=len(sentences),unique_texts=len(set(sentences.values())),document_count=None,raw_vs_normalized_hangul_difference_ids=len(normalization_differences)),
   hangul_tokens=total,observed_syllables=len(observed),possible_modern_syllables=11172,
   conditions=["normal","fast","whisper"],conditions_note="shared written-spelling frequency prior only; no acoustic observations, confirmed samples or mistakes",
   acoustic_evidence=[],error_evidence=[],stage_counts=dict(Counter(r["course_stage"] for r in course)),course=course)
sys.stdout.buffer.write((json.dumps(result,ensure_ascii=False,separators=(',',':'))+'\n').encode('utf-8'))
