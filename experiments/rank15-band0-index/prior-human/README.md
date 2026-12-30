# 실제 사람 Rank15 B2 음향 진단 (독립 리뷰)

**어휘 인식률이 아니다.** 기존 공개 권리 확인 자료의 실제 사람 토큰만 재사용한다.
독립적으로 정답과 정상↔속삭임이 정렬된 쌍은 이 자료에 없다. 신규 녹음, 원음 저장,
사전 삽입, 적중 증가 또는 프로덕션 변경은 전혀 없다.

- 비교: #1690 정확 head `11c99f9516561b0793f6b51db3b98259f4d09786`,
  `band0_index.py` Git blob `ed3e4b6ba656785af1ed50deb2a5e8cdaa9154ba`.
  저장된 5순위×3비트 Rank15의 full8 (15비트 Hamming) 대 B2 (밴드0 제거 후 남은 순위 위치 비용);
  실제 FFT 8개 전체 에너지 비교가 아니다. 두 비용 척도의 절대 수치 비교 금지.
- 입력은 `input-lock.json`에 지정한 #1641/#1679/#1682의 정확한 공개 영수증.
  원본 출처/라이선스 및 태그는 해당 영수증 유지, 중복 원자료는 이 디렉터리에 커밋하지 않는다.
- PCM 해시 중복 제외(실제0); 모든 원래 packed u16le 코드와 해시 및 유효성 검사.
  발음 레이블 대신 원본 녹음 해시 또는 정확한 원본 구간 키 사용. 각 구간 1배속을
  reference로, 같은 구간의 1.5/2/3배속을 dependent rate diagnostic으로 구분.
  자체 원본 제외 결과 및 영어 속삭임→정상(짝 없음)도 산출. 모든 경우
  기존 reference search의 24-shortlist/40-cap, top1 및 top5 경계 동률 보존.
- 실제 사람 296개 기존 관측(16,089 코드 위치), reference 구간/파일 74개.
  한국어 정상52(13: CC0 12개 파일 + CC BY3 TOPIK 한 파일), 영어 기술 정상144
  (CC BY4 단일 강연 36개 구간), 영어 속삭임100(25개 파일: Rosehill18,
  Hey-Lemon4, Freesound2, Commons1; 출처 기술상의 발성 상태). 독립 화자 74명이라는 뜻 아님.
  전부 과거 관측 재평가, 신규 토큰 0. 영어 속삭임 대부분 전체 발화/미정렬이므로 단어
  구간과 어휘 길이/의미를 맞추지 못한다.

| 같은 녹음의 속도 변형 acoustic top1 incl ties | full8 | B2 |
|---|---:|---:|
| 한국어 정상 1.5/2/3× 통합 | 38/39 | 39/39 |
| 영어 기술 정상 1.5/2/3× 통합 | 100/108 | 102/108 |
| 영어 속삭임 1.5× | 20/25 | 23/25 |
| 영어 속삭임 2× | 20/25 | 24/25 |
| 영어 속삭임 3× | 15/25 | 13/25 |
| 영어 속삭임 전체 | 55/75 | 60/75 |

각 모드별 전체 sequence 및 24-point sampled sequence의 새로운 정확 충돌 0.
그러나 프레임 단위 distinct 코드 감소: 한국어268→220, 영어 정상322→247, 영어
속삭임702→403. 따라서 모든 토큰 정보 보존이라고 해석하면 안 된다.
영어 속삭임→정상 unpaired query100 전부 candidate-only, top1 tie7→8,
nearest zero-distance0→0, overflow0→0. 단일 모드 reference 최대36이므로
40-cap 실효성을 시험할 수 없다. 별도 mixed language/phonation stress는
74개 reference에서 현재 원본 구간 제외: 296/296 후보 반환, overflow0 양쪽,
top1 ties12→12, nearest zero-distance0→0. 이는 크거나 실제 lexical bank
시험이 아니며 capacity 보장도 아니다. 결과는 정답 없는 pure acoustic
coverage 진단이다. **3× 속삭임 회귀와 프레임 합류 때문에 기본값 승격은 HOLD.**

## 재현
이 폴더에서 `input-lock.json` 각 항목의 exact commit/path 공개 blob을 기존 체크아웃
또는 명시된 URL에서 읽어서 `pinned/<입력 파일명>`에 둔다 (원음 취득 금지).
파일 전체 SHA256은 실행 시작 시 모두 재검사하며 불일치하면 실패한다.
`pinned/`는 커밋하지 않는다.
```sh
python -S measure_human.py             # 도움말만, 파일/네트워크 접근 없음
python -S measure_human.py --run       # 기존 영수증 오프라인, result.json 생성
python -O -S measure_human.py --run    # 같은 결과
```
Python 표준 라이브러리. 생산 DB, 원본 Rank15 키, tag/정답 상태, 네이티브 앱 무변경.
