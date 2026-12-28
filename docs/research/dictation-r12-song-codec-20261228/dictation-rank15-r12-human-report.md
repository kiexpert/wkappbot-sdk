# 🎧 Rank15 12차 — 실제 사람 human→human 표현 비교 + VTLN 14병렬 가설 (한·영·속삭임)

> **English summary.** Real human speech, human-to-human syllable retrieval (Korean and English) with three candidate features and VTLN warping. **Held-out result: no significant gain** (Korean MFCC candidate B: p=0.18 top-1, p=0.48 top-5 against the baseline), and B was not the candidate the tuning split picked. Larger figures and smaller p-values in the text include the tuning queries and are tuning numbers. The headline and Axis 1 figures were recomputed from `experiments/rank15-round12/results/summary.json`; the VTLN and eSpeak sections are quoted as written and were not recomputed. The raw inputs (speech database, segments, `work/*.npz`) are not in this repository, so the scripts cannot be rerun from it.

작성: 2026-12-28 KST
(확장 요구: VTLN 가설을 12갈래 이상, 한국어·영어 두 트랙에서 병렬로) → VTLN **14갈래** × **한국어 FLEURS ko_kr / 영어 FLEURS en_us / 가능하면 Hebrish 실제 사람 속삭임**
실험 디렉터리: `experiments/rank15-round12/` · 원자료: `results/*.json` (`work/*.npz`와 아래 원본 입력은 **저장소에 없음: 로컬, 미공개**)
원천 데이터: `experiments/real-human-smoke/data/real_human.sqlite` (FLEURS ko_kr 226클립, FLEURS en_us 80클립, Hebrish Whispered-Sentences 99클립; 모두 CC-BY-4.0/공개, **원음 재배포 0**).
**원본 불변**: `wkappbot-sdk` HEAD `020e9d5`, worktree clean; `rank15_core.py b3ce35dc…`, `rank15_round4.py 71ac7964…`, `axis2_human_human.py 4f20914e…`, `remix_lib.py e7e0f967…` 재확인. 프로덕션 코드·`rank15-public-syllables-v2.bin`·`WK15OBS2` 무변경, `git push` 없음. (이 커밋 해시와 확인 대상 파일은 로컬 기록이며 저장소에서 확인할 수 없음)

---

## 0. 완료 요약 (한눈에)

| 축 | 한국어 FLEURS ko_kr (451라벨/1,012질의) | 영어 FLEURS en_us (266라벨/420질의, 신규 고정패스) | Hebrish Whisper (192라벨/406질의, 선택 트랙) |
|---|---:|---:|---:|
| **기준선 Rank15 2B top-1 / top-5** | **0.69% / 1.48%** (7/15) | **0.71% / 1.43%** (3/6) | **2.22% / 5.42%** (9/22) |
| 후보 A: 24-band log-mel+CMVN+DTW | 0.59% / 2.77% | 0.95% / 2.62% | 0.74% / 5.17% |
| 후보 B: MFCC13+Δ+CMVN+DTW | **1.58% / 2.77%** | **0.95% / 3.57%** | 0.99% / 4.68% |
| 후보 C: 3-segment summary vector | 0.89% / 2.27% | 0.95% / 2.86% | 0.74% / 4.43% |
| **human→human: held-out(test) 결과** | **B: top-1 1.48% / top-5 2.37%** (n=675), 기준선 0.74% / 1.78% 대비 McNemar **p=.18 / .48, 유의하지 않음**. B는 dev가 고른 후보가 아님(dev 선택은 A: test 0.74% / 2.07%, p=1.0 / .82) | **dev 선택 C: test 0.76% / 1.89%**, 기준선 0.76% / 1.89%와 동일(p=1.0 / 1.0). B(사후 선택): 1.14% / 3.41%, p=1.0 / .42 | 기준선 test 1.84% / 5.88%가 A/B/C보다 높음 |
| 참고: 튜닝(dev) 질의를 포함한 전체 집합 (**튜닝 수치**, B는 사후 선택) | B: 1.58% / 2.77% (p=.022 / .024) | B: 0.95% / 3.57% (p=1.0 / .078) | 기준선 top-1 2.22% 우세, A/B/C top-5 4.4–5.2% |
| **VTLN 14병렬 (α=0.82…1.21)** | A raw-min: **0.69%/3.06%**, cross-gender top-5 2.03→**2.63%** (+0.60pp, p=.0625). B dev-selected(minmax) top-5 **3.36%** (+0.59pp vs α=1, p=.263), cross top-5 **1.43%** (+1.19pp, p=.00635) but top-1 0.40%로 하락 | A dev-selected(minmax) **1.43%/2.86%** (α=1 대비 +0.48/+0.24pp, p=.5/1.0); B raw-min top-5 하락(3.57→2.38%) | B raw-min top-1 0.99→**1.48%** (+0.49pp, p=.6875), test top-1 1.10→2.21%; B dev-selected top-5 4.68→**5.42%** (+0.74pp, p=.549) |
| **VTLN 오라클 α 상한 진단** | B 기준 **2.77% / 7.51%** | B 기준 **2.14% / 7.14%** | B 기준 **4.43% / 14.53%** |
| **eSpeak → human (한국어, 3,256 갤러리)** | A: **0.40% / 0.59%** (4/1012, 6/1012) vs 기준 0.10%/0.49%; B: 0.00%/0.30% | — | — |
| **단일 패스 지연/RTF (호스트)** | B **4.64 ms/q, RTF 0.0183**; A 2.54ms, 0.0100; C 0.256ms, 0.0010 | B **1.43ms, 0.00358**; A 1.37ms, 0.00342; C 0.272ms, 0.00068 | B **0.59ms, 0.00338**; A 2.22ms, 0.0126; C 0.148ms, 0.00084 |
| **14가설 총 지연(순차 합, 호스트)** | B **68.83 ms/q, RTF 0.2708**; A 30.38ms, 0.1195 | B **20.34ms, 0.0508**; A 19.44ms, 0.0485 | B **8.62ms, 0.0490**; A 30.92ms, 0.1759 |
| **갤러리 저장량 (float16 템플릿)** | 기준선 17.3KB · A 338.2KB · B 549.7KB · C **68.7KB** | 기준선 10.6KB · A 199.5KB · B 216.1KB · C 62.3KB | 기준선 6.7KB · A 216.0KB · B 58.5KB · C 27.0KB |

**한 줄 정직 판정**
- **held-out(test)에서는 유의한 개선이 확인되지 않음**: 한국어 B top-1 0.74→1.48% (p=.18), top-5 1.78→2.37% (p=.48). 아래 약 2.3배 수치(top-1 0.69→1.58%, top-5 1.48→2.77~3.36%, 영어 top-5 1.43→3.57%)는 **dev(튜닝) 질의를 포함한 전체 집합**의 것이며 B는 결과를 본 뒤의 선택이다. 절대 수치는 우연(top-1 0.22~0.52%, top-5 1.1~2.6%) 수준에 가깝고 실용 문턱이 아니다.
- **가장 큰 새 발견 — MFCC B의 전체 이득은 동성(same-gender) 타임브레이트 매칭에 집중**됐다. 한국어 B full top-5 2.77% 중 같은 성별 14.86%(26/175) vs **교차성별 0.24%(2/837, 우연 1.11%보다 낮음)**. 즉 B는 "음절"보다 "화자/성도 성별"을 맞히고 있다. log-mel A는 교차성별 top-5 2.03%로 덜 편향적이다.
- **VTLN 14병렬은 "최소거리 채택(raw min)"만으로는 대체로 무이득~소폭 이득**이었고, 정규화 조합(minmax/z/rank)은 경우에 따라 top-5·교차성별을 올리지만 top-1을 깨뜨린다. **오라클 α 진단은 큰 여지**(한국어 2.77%/7.51%, 영어 2.14%/7.14%, 속삭임 4.43%/14.53%)를 보여주지만, **라벨 없이 α를 고르는 것이 진짜 병목**이다.
- **eSpeak → human 브리지**는 A에서 top-1 0.10→0.40%(4/1012)로 4배지만 top-5 0.49→0.59%(5→6)로 사실상 그대로, B는 오히려 0.00%/0.30%로 악화 — **"의미 있게 끌어올렸다"고 하기 어렵다**.

---

## 1. 재사용 기준본 · 분할 검증 · 고정 패스

### 1.1 재사용 코드/데이터 (재발명 금지)
| 역할 | 파일 | 확인 |
|---|---|---|
| 사람 데이터 | `experiments/real-human-smoke/data/real_human.sqlite` | 405클립: ko 226, en FLEURS 80, Hebrish whisper 99 |
| 한국어 θ 세그먼트 | `experiments/real-human-smoke/results/syllable_segments.jsonl` (`base` 7,693 유효) | 기존 그대로 로드; sha256 `991c6b95…` |
| 사람→사람 분할 로직 | `experiments/real-human-stream-remix/axis2_human_human.py` (`build_split`) | 동일 규칙 재구현: 라벨별 가장 이른 클립 1개 = 갤러리, 다른 클립 최대 3개 = 질의, 상대 성별 우선 |
| Rank15 기준선 | `wkappbot-sdk/experiments/rank15-expansion/rank15_core.py` + `rank15_round4.py` (`cmvn48_huber_hyb_setrank0.5_b8`) | `r12_lib.baseline_rank15_eval`로 재평가; 한국어 **0.69%/1.48%(7/15) 정확히 재현** |
| eSpeak 3,256 갤러리 PCM | `experiments/rank15-round8/work/r8_base.sqlite` (`mode='normal', speed=160`) | 축 3에서만 읽기 전용 사용 |
| eSpeak IPA | `espeak-ng` WASM (`en-us`, `--ipa`) → `work/en_ipa_words.json` (1,191 단어) | 영어 신규 고정패스 라벨 생성용 |

### 1.2 분할 — 누수 0 · dev 하이퍼파라미터 선택 → test 채점
- **ko**: 451라벨 / 1,012질의 (기존과 동일), 교차성별 837(82.7%). 라벨 정렬 인덱스 `i % 3 == 0`을 **dev(151라벨/337질의)**, 나머지를 **test(300라벨/675질의)**로 라벨 단위 분리(라벨 비겹침, 갤러리/질의 클립 비겹침).
- **en_fleurs**: FLEURS en_us 80클립 → θ-PLL 세그먼트 + 단어별 eSpeak IPA 음절청크 라벨(초성/핵/종성 휴리스틱) → 1,737 유효 세그먼트(빈 Rank15 코드 38개 제거, 한국어 base와 동일 유효성 규칙) → 최소 2클립 등장 라벨 **266개 / 질의 420개**, 교차성별 319. dev 89라벨/156질의, test 177라벨/264질의.
  - **한/영 별도 고정 패스**: 한국어 Hangul 음절·한국어 θ 세그먼트와 영어 IPA 청크·영어 θ 세그먼트를 섞지 않음. 갤러리·질의·하이퍼파라미터·VTLN 모두 언어별 독립.
  - 영어 라벨은 완벽한 음운 음절화가 아니라 **eSpeak IPA를 모음 핵 기준으로 휴리스틱 분할**한 것. FLEURS en_us가 같은 문장을 여러 화자가 읽은 클립을 포함해 라벨 반복이 생김 — 절대 수치는 한국어와 직접 비교 금지(파일럿).
- **en_hebrish**: Hebrish Whispered-Sentences 99클립(실제 사람 속삭임) → 같은 영어 IPA 고정패스, 별도 갤러리/질의 **192라벨 / 406질의**, dev 64/134, test 128/272. 이 코퍼스는 성별 메타데이터가 없어 cross-gender 측정 불가(`n=0`).
- 하이퍼파라미터(프레임 수·CMVN·trim·preemph·metric·summary split/content·VTLN 조합규칙)는 **dev에서만** 선택. test/full은 선택된 설정으로만 채점. 다만 하이퍼파라미터 그리드가 넓지 않고 dev 표본이 작아(특히 EN dev 156질의) 선택 분산이 큼 — §6 한계 참조.

### 1.3 후보 정의 (구현 `r12_lib.py`)
- **전처리 공통**: 16kHz int16, 25ms Hann(400샘플) / 10ms hop / 512-pt rFFT 파워, 24-band log-mel(70–7,600Hz), 에너지 기준 leading/trailing trim 옵션, CMVN(프레임 축 평균·분산 정규화), 선형 시간 보간으로 N프레임 리샘플.
- **A (log-mel)**: 24-band log-mel → CMVN → N프레임 → DTW(국소 L2 또는 cosine), 경로길이 정규화.
- **B (MFCC13+Δ)**: 24-band log-mel → DCT-II 13 → Δ(회귀창 2) → 26차원 → CMVN → N프레임 → DTW.
- **C (3-segment 요약)**: 프레임 시퀀스를 onset/vowel/coda 3구간(`count3`, `time3`, `dur25`)으로 나눠 구간별 평균(+구간 간 차이 또는 표준편차)을 이어붙인 고정 벡터 → cosine 또는 gallery 표준화 L2. DTW 없음.
- **VTLN 워핑**: 주파수축을 조각별 선형으로 사상(0→0, 4kHz 기준, Nyquist→Nyquist): `f' = αf (f≤4k)`, 상단은 Nyquist에 맞춰 압축/신장; 역사상으로 mel 투영 전 파워 스펙트럼을 보간. **갤러리는 α=1.0 정규 템플릿 1벌만 저장**, 질의만 14개 α로 워핑해 병렬 가설 생성.
- **VTLN α 14갈래**: `{0.82, 0.85, 0.88, 0.91, 0.94, 0.97, 1.00, 1.03, 1.06, 1.09, 1.12, 1.15, 1.18, 1.21}`.

---

## 2. Axis 1 — 기준선 vs 후보 A/B/C (dev 선택 → test/전체 채점)

### 2.1 한국어 FLEURS ko_kr (451라벨/1,012질의, 우연 top-1 0.22% / top-5 1.11%)

| 방법 | 갤러리 KB | 전체 top-1 / top-5 | test top-1 / top-5 (n=675) | 교차성별 top-1 / top-5 (n=837) | 기준선 대비 McNemar (top-1 p, Δ / top-5 p, Δ) |
|---|---:|---:|---:|---:|---|
| **기준선 Rank15 2B** | 17.3 | **0.69% / 1.48%** (7 / 15) | 0.74% / 1.78% | 0.12% / 0.84% | — |
| **A log-mel 24 + CMVN** (16f, trim, L2) | 338.2 | **0.59% / 2.77%** (6 / 28) | 0.74% / 2.07% | 0.12% / **2.03%** | top1 p=1.0 (−0.10pp) / top5 **p=.0351** (+1.28pp, 23↑/10↓) |
| **B MFCC13+Δ** (24f, CMVN, trim off, preemph, cos) | 549.7 | **1.58% / 2.77%** (16 / 28) | **1.48% / 2.37%** | 0.12% / 0.24% | top1 **p=.0225** (+0.89pp, 11↑/2↓) / top5 **p=.0241** (+1.28pp, 21↑/8↓) |
| **C 3-seg summary** (MFCC, dur25, mean, CMVN, L2) | **68.7** | 0.89% / 2.27% (9 / 23) | 0.74% / 1.78% | 0.12% / 1.08% | top1 p=.7539 / top5 p=.1686 |

- **B가 전체 top-1 1.58%로 최고**; A와 B가 top-5 2.77% 동률. B의 개선은 McNemar에서 top-1/top-5 모두 명목 p<.05 (다중비교 보정 전). **이는 dev 질의를 포함한 튜닝 수치이며, test에서는 p=.18/.48로 유의하지 않고 dev의 선택은 A였다.**
- **그러나 성별 내역**: B는 same-gender top-5 **14.86%(26/175)**, cross-gender **0.24%(2/837)**; A는 same 6.29%(11/175), cross **2.03%(17/837)**; C는 cross 1.08%. B의 전체 상승은 **동성 질의에서의 화자 타임브레이트 매칭**이 주도. 교차성별만 보면 A가 B보다 8배 이상 낫다.
- B의 cross-gender top-5 0.24%는 우연 1.11% **미만** — 질의와 같은 성별(같은 음색) 후보가 정답(반대 성별 갤러리)을 밀어낸다는 뜻.
- C는 저장량 68.7KB(기준선 17.3KB의 4배, A/B의 1/5~1/8)로 가장 작고 top-5 2.27%지만 B/A에 못 미침.

### 2.2 영어 FLEURS en_us (266라벨/420질의, 우연 top-1 0.38% / top-5 1.88%)

| 방법 | 갤러리 KB | 전체 top-1 / top-5 | test top-1 / top-5 (n=264) | 교차성별 top-1 / top-5 (n=319) | 기준선 대비 McNemar (top-1 p / top-5 p) |
|---|---:|---:|---:|---:|---|
| **기준선 Rank15 2B** | 10.6 | **0.71% / 1.43%** (3 / 6) | 0.76% / 1.89% | 0.63% / 1.25% | — |
| **A log-mel 24 + CMVN** (16f, trim off, cos) | 199.5 | 0.95% / 2.62% (4 / 11) | 0.76% / 2.27% | 0.63% / 2.51% | p=1.0 / p=.3323 |
| **B MFCC13+Δ** (16f, CMVN, trim, L2) | 216.1 | **0.95% / 3.57%** (4 / 15) | **1.14% / 3.41%** | 0.63% / 2.51% | p=1.0 / p=.0784 (+2.14pp, 15↑/6↓) |
| **C 3-seg summary** (log-mel, dur25, mean_delta, CMVN, L2) | 62.3 | 0.95% / 2.86% (4 / 12) | 0.76% / 1.89% | **0.94% / 2.82%** | p=1.0 / p=.2379 |

- 영어는 E a/B 모두 top-1 0.95%(4/420)로 기준선 0.71%(3) 대비 소폭, **B의 top-5 3.57%가 최고**(단 p=.078로 명목 유의성 미달; test도 1.14/3.41).
- 영어 B의 same-gender top-5 6.93%(7/101) vs cross 2.51%(8/319) — 한국어만큼 극단적이진 않지만 여전히 동성 편향.
- C는 영어에서도 저장량 62.3KB로 작고 top-5 2.86%, cross-gender top-1 0.94%로 가장 균형적.

### 2.3 Hebrish 실제 사람 속삭임 (192라벨/406질의, 우연 top-1 0.52% / top-5 2.60%, 성별 메타 없음)

| 방법 | 갤러리 KB | 전체 top-1 / top-5 | test top-1 / top-5 (n=272) | 기준선 대비 McNemar (top-1 / top-5) |
|---|---:|---:|---:|---|
| **기준선 Rank15 2B** | 6.7 | **2.22% / 5.42%** (9 / 22) | 1.84% / 5.88% | — |
| A log-mel (24f, CMVN, trim, L2) | 216.0 | 0.74% / 5.17% (3 / 21) | 0.74% / 4.41% | p=.146 (−1.48pp) / p=1.0 (−0.25pp) |
| B MFCC13 (12f, CMVN, trim, preemph, **Δ off**, cos) | 58.5 | 0.99% / 4.68% (4 / 19) | 1.10% / 3.68% | p=.2266 (−1.23pp) / p=.7111 (−0.74pp) |
| C 3-seg summary (log-mel, count3, mean, cos) | 27.0 | 0.74% / 4.43% (3 / 18) | 0.74% / 4.41% | p=.1094 / p=.5716 |

- **속삭임에서는 Rank15 2B 기준선이 top-1에서 오히려 가장 강함**(2.22%). A/B/C는 top-5는 비슷하나 top-1 열위.
- B는 dev 선택에서 `delta=False`가 뽑혔음(브리프의 B 정의 "MFCC+Δ"와 다름) — dev에서 Δ가 속삭임에 해가 됐기 때문. Hebrish는 성별 정보가 없어 교차성별 측정 불가.

---

## 3. Axis 2 — VTLN 14병렬 가설 (α=0.82…1.21)

### 3.1 요약: α=1 대비 VTLN 이득과 McNemar

| 트랙/표현 | α=1 top-1/5 (cross top-5) | raw-min(14) top-1/5 | dev-selected 조합 top-1/5 | α=1 대비 이득 (raw-min / 조합) | 오라클 α 상한 진단 | 14가설 합 ms/q · RTF |
|---|---:|---:|---:|---|---:|---:|
| **ko A** (log-mel) | 0.59 / 2.77 (2.03) | 0.69 / **3.06** | raw_min (동일) | +0.10/+0.29pp (p=1.0/.508); cross top5 **+0.60pp, p=.0625** | 1.19 / 3.66 | 30.38 · 0.1195 |
| **ko B** (MFCC+Δ) | **1.58 / 2.77** (0.24) | 1.38 / 2.96 | minmax_min **0.40 / 3.36** (cross5 1.43) | raw: −0.20/+0.20 (p=.688/.754), cross5 +0.36 (p=.375); 조합: **top1 −1.19pp, p=.00418**, top5 +0.59 (p=.263), cross5 **+1.19pp, p=.00635** | **2.77 / 7.51** | 68.83 · 0.2708 |
| **en A** (log-mel) | 0.95 / 2.62 (2.51) | 0.95 / 2.38 | minmax_min **1.43 / 2.86** (cross1 1.25) | raw: 0/−0.24; 조합: **+0.48/+0.24pp** (p=.5/1.0), cross top1 +0.63 (p=.5) | 1.19 / 4.52 | 19.44 · 0.0485 |
| **en B** (MFCC+Δ) | **0.95 / 3.57** (2.51) | 0.48 / 2.38 | avg_rank 0.71 / 2.62 | raw: −0.48/−1.19pp (p=.5/.180); 조합: −0.24/−0.95pp | 2.14 / 7.14 | 20.34 · 0.0508 |
| **hebrish A** (log-mel) | 0.74 / 5.17 (N/A) | 0.49 / 3.69 | top5_vote_then_z 0.25 / 5.17 | raw: −0.25/−1.48pp (p=1.0/.070); 조합: −0.49/0.0 | 1.23 / 6.16 | 30.92 · 0.1759 |
| **hebrish B** (MFCC) | 0.99 / 4.68 (N/A) | **1.48** / 4.43 | top5_vote_then_z 0.74 / **5.42** | raw: **+0.49**/−0.25pp (p=.688/1.0), test top1 1.10→**2.21%**; 조합: −0.25/**+0.74** (p=.549) | 4.43 / 14.53 | 8.62 · 0.0490 |

> `dev-selected 조합`은 dev에서 top-5→top-1→MRR 순으로 고른 규칙(ko B=minmax_min, en A=minmax_min, en B=avg_rank, hebrish=top5_vote_then_z). α=1 열은 고정 α=1.0. **오라클 α 상한**은 정답 라벨을 보고 질의별 최적 α를 고른 비배포 진단치(헤드룸).
- **raw-min(최소거리 채택)과 정규화 조합의 트레이드오프**: raw-min은 대체로 α=1보다 크게 손해 보지 않거나 소폭 이득이지만 통계적으로 유의한 이득은 거의 없음. 반면 `minmax_min`(ko B)처럼 top-5·cross-gender를 유의하게 올리는 규칙(top5 +0.59, cross5 +1.19, p=.006)은 top-1을 크게 깨뜨림(p=.004). **어느 한 규칙도 top-1과 top-5를 동시에 개선하지 못했다.**
- **vs 기준선 Rank15** (전체 집합, dev 질의 포함: 튜닝 수치): ko A raw-min top-5 3.06% vs 1.48% (+1.58pp, McNemar p=.0113), cross top-5 2.63% vs 0.84% (+1.79pp, p=.00813). ko B 조합 top-5 3.36% vs 1.48% (+1.88pp, p=.00188) but top-1 0.40% vs 0.69% (p=.5488). en A 조합 top-1 1.43% vs 0.71% (p=.508), top-5 2.86% vs 1.43% (p=.238).
- **오라클 α 진단이 보여주는 것**: ko B 2.77%/7.51%, en B 2.14%/7.14%, hebrish B 4.43%/14.53% — α를 질의마다 잘 고르면 큰 이득이 가능하지만, **비지도 최소거리/정규화 규칙은 그 α를 못 고른다**(그래서 실전 이득이 작다).

### 3.2 14개 병렬 트랙 전체 표 — 기본 후보 B (ko / en_fleurs / en_hebrish)

**한국어 B — MFCC13+Δ 24f, CMVN, trim off, preemph, cos (갤러리 549.7KB, 질의 평균 254.19ms)**

| α | top-1% (n) | top-5% (n) | cross top-1/5% | ms/q | RTF |
|---:|---:|---:|---:|---:|---:|
| 0.82 | 0.69 (7) | 2.08 (21) | 0.60 / 1.79 | 4.65 | 0.01829 |
| 0.85 | 0.49 (5) | 2.08 (21) | 0.36 / 1.43 | 4.86 | 0.01910 |
| 0.88 | 0.89 (9) | 2.57 (26) | 0.24 / 1.31 | 6.23 | 0.02453 |
| 0.91 | 1.28 (13) | 2.47 (25) | 0.24 / 0.84 | 4.72 | 0.01855 |
| 0.94 | 1.19 (12) | 1.88 (19) | 0.00 / 0.36 | 4.65 | 0.01830 |
| 0.97 | 1.38 (14) | 2.37 (24) | 0.12 / 0.12 | 4.98 | 0.01959 |
| **1.00** | **1.58 (16)** | **2.77 (28)** | 0.12 / 0.24 | 4.64 | 0.01826 |
| 1.03 | 1.48 (15) | 2.67 (27) | 0.00 / 0.24 | 4.69 | 0.01846 |
| 1.06 | 1.48 (15) | 2.67 (27) | 0.12 / 0.36 | 4.63 | 0.01821 |
| 1.09 | 1.09 (11) | 2.87 (29) | 0.12 / 0.48 | 5.42 | 0.02134 |
| 1.12 | 0.79 (8) | 2.47 (25) | 0.12 / 0.84 | 5.39 | 0.02122 |
| 1.15 | 0.69 (7) | 2.47 (25) | 0.12 / 1.43 | 4.62 | 0.01818 |
| 1.18 | 0.69 (7) | 2.08 (21) | 0.24 / 1.31 | 4.62 | 0.01816 |
| 1.21 | 0.49 (5) | 1.68 (17) | 0.24 / 1.31 | 4.73 | 0.01859 |

**영어 FLEURS en_us B — MFCC13+Δ 16f, CMVN, trim, L2 (갤러리 216.1KB, 질의 평균 400.57ms)**

| α | top-1% (n) | top-5% (n) | cross top-1/5% | ms/q | RTF |
|---:|---:|---:|---:|---:|---:|
| 0.82 | 0.95 (4) | 2.38 (10) | 0.63 / 1.88 | 1.49 | 0.00372 |
| 0.85 | 1.19 (5) | 2.14 (9) | 0.94 / 1.57 | 1.46 | 0.00365 |
| 0.88 | 1.19 (5) | 2.14 (9) | 0.94 / 1.57 | 1.45 | 0.00361 |
| 0.91 | 0.95 (4) | 1.90 (8) | 0.94 / 1.25 | 1.50 | 0.00374 |
| 0.94 | 0.48 (2) | 2.86 (12) | 0.63 / 1.88 | 1.45 | 0.00362 |
| 0.97 | 0.71 (3) | 2.86 (12) | 0.63 / 1.88 | 1.45 | 0.00361 |
| **1.00** | **0.95 (4)** | **3.57 (15)** | 0.63 / 2.51 | 1.43 | 0.00358 |
| 1.03 | 0.71 (3) | 3.10 (13) | 0.63 / 1.88 | 1.43 | 0.00358 |
| 1.06 | 0.48 (2) | 2.62 (11) | 0.31 / 0.94 | 1.46 | 0.00365 |
| 1.09 | 0.48 (2) | 2.14 (9) | 0.31 / 1.57 | 1.45 | 0.00363 |
| 1.12 | 0.24 (1) | 1.90 (8) | 0.31 / 1.88 | 1.45 | 0.00361 |
| 1.15 | 0.48 (2) | 1.90 (8) | 0.63 / 1.88 | 1.44 | 0.00359 |
| 1.18 | 0.71 (3) | 2.38 (10) | 0.63 / 2.51 | 1.44 | 0.00360 |
| 1.21 | 0.48 (2) | 2.62 (11) | 0.63 / 3.13 | 1.43 | 0.00358 |

**Hebrish Whisper B — MFCC13 (Δ off) 12f, CMVN, trim, preemph, cos (갤러리 58.5KB, 질의 평균 175.81ms, 성별 메타 없음)**

| α | top-1% (n) | top-5% (n) | ms/q | RTF |
|---:|---:|---:|---:|---:|
| 0.82 | 1.23 (5) | 3.69 (15) | 0.63 | 0.00357 |
| 0.85 | 0.99 (4) | 4.68 (19) | 0.61 | 0.00349 |
| 0.88 | 1.72 (7) | 4.68 (19) | 0.62 | 0.00350 |
| 0.91 | 2.22 (9) | 5.42 (22) | 0.62 | 0.00355 |
| 0.94 | 1.23 (5) | 5.67 (23) | 0.61 | 0.00347 |
| 0.97 | 0.74 (3) | 4.93 (20) | 0.61 | 0.00349 |
| **1.00** | **0.99 (4)** | **4.68 (19)** | 0.59 | 0.00337 |
| 1.03 | 0.74 (3) | 4.93 (20) | 0.62 | 0.00351 |
| 1.06 | 0.99 (4) | 4.43 (18) | 0.61 | 0.00346 |
| 1.09 | 0.25 (1) | 3.20 (13) | 0.61 | 0.00347 |
| 1.12 | 0.49 (2) | 3.20 (13) | 0.63 | 0.00356 |
| 1.15 | 0.25 (1) | 3.20 (13) | 0.63 | 0.00358 |
| 1.18 | 0.49 (2) | 2.71 (11) | 0.62 | 0.00350 |
| 1.21 | 0.74 (3) | 2.46 (10) | 0.62 | 0.00351 |

**보조 후보 A (log-mel)의 VTLN 요지** (전체 14 α 표는 `results/axis2_vtln_*_A.json`)
- ko A: 14 α 중 최고 단일 top-1은 1.15/1.18/1.21의 0.89%, top-5는 0.97의 2.87%; **raw-min이 top-5 3.06%, cross top-5 2.63%**로 A 단일 α=1.0(2.77/2.03) 대비 소폭 상승. 14가설 합 30.38ms/q(평균 트랙 2.17ms), RTF 0.1195. 저장 338.2KB.
- en A: 단일 α 중 0.82가 top-1 1.19%, 0.85도 1.19%; dev-selected minmax 조합이 **1.43%/2.86%**, cross top-1 1.25%로 가장 높음. raw-min은 0.95/2.38%. 14가설 합 19.44ms/q, RTF 0.0485. 저장 199.5KB.
- hebrish A: 단일 α 0.94/1.00/1.03/1.06의 top-5는 3.94/5.17/4.93/5.17%; top-1 최고 1.03의 1.23%. raw-min 0.49/3.69%, dev-selected 조합 0.25/5.17%. 14가설 합 30.92ms/q, RTF 0.1759. 저장 216.0KB.

### 3.3 "총 24+ 병렬 트랙" 집계
- **기본 후보 B 기준 3개 트랙 × 14α = 42개 병렬 트랙 실측** (한/영만 28개, 요구 24+ 충족; Hebrish 포함 42개). 추가로 A 후보 14α×3=42개도 측정 → **A+B 합계 84개 워핑 트랙 실행**.
- 42개 B 트랙의 순차 합 지연: **97.79 ms/q** (한/영 28트랙만 89.17 ms/q). 14가설을 4코어에 완전 병렬 배치하면 이론적 하한은 대략 /4(≈24.4ms/q)이나, **실제 병렬 스케줄러 실측은 하지 않음**(현재 구현은 14개 가설 순차 실행; `ms/q`는 batch=32 처리량 환산).
- 갤러리 저장은 α=1 템플릿 1벌만 저장하므로 **VTLN 14갈래로 저장량은 늘지 않음**(ko B 549.7KB, en B 216.1KB, hebrish B 58.5KB). 질의 특징/거리 계산만 14배.

---

## 4. Axis 3 — eSpeak → human 브리지 스모크 (한국어, 3,256 eSpeak 갤러리)

같은 한국어 human 질의 1,012개(그중 954개 라벨이 3,256 eSpeak 갤러리에 존재)를 eSpeak normal 3,256 갤러리와 대조. 기존 Rank15 기준선 참조값(prior report): **top-1 0.10% (1/1012) / top-5 0.49% (5/1012)**.

| 표현 | 3,256 갤러리 top-1 strict | top-5 strict | 954 존재 질의 기준 top-1/top-5 | 판정 |
|---|---:|---:|---:|---|
| 기존 Rank15 2B (참조) | 0.10% (1) | 0.49% (5) | — | 기준 |
| **A log-mel 24+CMVN** (16f, trim, L2) | **0.40% (4)** | **0.59% (6)** | 0.42% / 0.63% | top-1만 4배, top-5 사실상 동일(5→6) — 유의미한 브리지 회복 아님 |
| **B MFCC13+Δ** (24f, CMVN, trim off, preemph, cos) | **0.00% (0)** | **0.30% (3)** | 0% / 0.31% | 악화 |

- 질의별 human→human best(B)가 eSpeak→human에서 그대로 성공하지 않음. A가 겨우 top-1 4건. **합성→사람 도메인 갭은 표현 교체만으로 해소되지 않음**.
- eSpeak 갤러리 3,256 특징 추출 2.5–2.6s, 전체 DTW 채점 13.0s(A, batch14) / 30.7s(B, batch6) (호스트, 갤러리 3,256).
- 산출물: `results/axis3_espeak_ko_A.json`, `axis3_espeak_ko_B.json`.

---

## 5. 지연(ms/q) · RTF · 저장량 정리

### 5.1 단일 경로 (α=1.0, 갤러리 특징 사전계산 제외; 질의 특징+전체 후보 검색)
| 트랙 | 기준선 Rank15 (참고, 엔드투엔드*) | A log-mel | B MFCC+Δ | C summary | 질의 평균 길이 |
|---|---:|---:|---:|---:|---:|
| ko (451갤러리) | ~5.6ms/q / RTF~0.022 | 2.54ms / 0.0100 | **4.64ms / 0.0183** | 0.256ms / 0.0010 | 254.2ms |
| en_fleurs (266) | ~5.7ms/q / RTF~0.014 | 1.37ms / 0.00342 | **1.43ms / 0.00358** | 0.272ms / 0.00068 | 400.6ms |
| en_hebrish (192) | ~5.7ms/q / RTF~0.032 | 2.22ms / 0.0126 | **0.593ms / 0.00338** | 0.148ms / 0.00084 | 175.8ms |
\* 기준선은 `baseline_*` 스크립트 elapsed_s÷질의수(모듈 import·갤러리 sketch 포함)라 정밀 비교용 아님. A/B는 VTLN 스크립트 α=1 row, C는 별도 측정.
- 호스트 환경: CPython/NumPy(OpenBLAS 네이티브 스레드), 4코어 컨테이너, 배치=32(질의 단건 지연이 아니라 처리량 환산). **안드로이드 실기기 실측 아님.**

### 5.2 갤러리 저장량 (float16 템플릿; 코드/헤더 오버헤드 제외)
| 트랙 | Rank15 2B (실측 코드 2B/코드) | A (logmel×N×2B) | B (MFCC+Δ×N×2B) | C (3seg summary) |
|---|---:|---:|---:|---:|
| ko (451) | 17.3KB (평균 19.6코드) | 338.2KB | 549.7KB | **68.7KB** |
| en_fleurs (266) | 10.6KB (평균 20.5) | 199.5KB | 216.1KB | 62.3KB |
| en_hebrish (192) | 6.7KB (평균 17.9) | 216.0KB | 58.5KB | 27.0KB |
- A/B는 Rank15 2B 대비 8~30배 저장량. VTLN 갤러리는 α=1 한 벌만 저장하므로 14배 증가 없음.

---

## 6. 한계 (정직)

1. **절대 성능은 여전히 우연 근처**: 최고 ko B top-1 1.58%(16/1012, 우연 0.22%의 7배), top-5 2.77~3.36%(우연 1.11%의 2.5~3배). 영어 B top-5 3.57%(우연 1.88%의 1.9배). "음절 인식" 수준 아님.
2. **성별/화자 교락이 최대 변수**: ko B의 전체 이득은 same-gender top-5 14.86% vs cross-gender 0.24%에서 나옴. 교차성별에선 오히려 우연 미만. FLEURS DB의 `speaker` 필드는 39/129 ID에서 성별이 섞여 있어(진짜 화자 ID 아님) **진짜 같은 화자 제외(cross-speaker) 검증은 불가**; cross-gender가 유일한 화자 대리변수. VTLN도 교차성별 top-5를 크게 올리긴 했지만 최고 2.63%(A raw-min)로 여전히 낮음.
3. **VTLN α 선택 병목**: 오라클 α는 ko B 7.51%, en B 7.14%, hebrish B 14.53%까지 열지만, 비지도 raw-min/정규화 조합은 그 α를 안정적으로 고르지 못함. raw-min은 대체로 무이득, minmax 조합은 top-1을 깨뜨림(ko B p=.004). 14개 α 간 거리 스케일 차이·후보별 과적합이 원인으로 추정.
4. **다중 비교**: McNemar는 정확 양측검정이지만 비교 횟수가 많아(후보×트랙×지표×규칙) p=.02~.05 수준은 탐색적. Bonferroni/FDR 보정 없음.
5. **라벨 정렬 근사**: θ-PLL 세그먼트를 전사 음절(한국어)/IPA 청크(영어)에 시간비례 배정 → 세그먼트에 이웃 음절 조각이 섞일 수 있음. 한국어는 기존 분할 그대로, 영어는 IPA 휴리스틱 음절화(모음 핵 기준 절반 분할)라 라벨 품질이 더 거칠고, FLEURS en_us가 동일 문장 반복 클립을 포함해 난이도가 한국어와 다름(직접 비교 금지). dev 표본이 작아(EN 156질의, Hebrish 134질의) 선택 과적합 위험.
6. **Hebrish**: 실제 속삭임이라 유용한 별도 트랙이지만 성별 메타데이터 없음, 기준선 Rank15 2B가 top-1 2.22%로 A/B/C보다 우세. B의 dev 선택은 Δ를 끈 변형이 뽑힘(브리프의 "MFCC+Δ" 정의와 다름).
7. **타이밍**: 호스트 CPython/OpenBLAS 4코어, batch=32 처리량 환산 ms/q이며 안드로이드 실기기·단건 지연 아님. VTLN 14가설 총 지연은 **순차 실행 합**; 4코어 병렬 실행 실측 아님. 갤러리 저장량은 float16 원시 템플릿 기준으로 코덱/헤더/검색 인덱스 제외.
8. **eSpeak→human**: 3,256 전체 갤러리에서 A top-1 4건(0.40%)뿐; 통계적 유의성 없음·top-5 미개선. 도메인 갭 미해소.
9. **기준선 비교**: 영어/Hebrish는 새 분할에서 Rank15를 재평가; 한국어는 기존 451/1012와 정확히 동일 결과 재현. 기준선은 96 shortlist 방식이고 A/B/C는 전체 451/266/192 갤러리 전수 DTW/행렬 검색 — 공정성 위해 후보도 전체 갤러리 채점(shortlist 없음). 후보 검색 비용이 기준선보다 큼(위 ms/q 참조).
10. **원본 불변**: 모든 실험은 로컬 파일만 읽고 `experiments/rank15-round12/`와 `notes/`에만 기록. 프로덕션·원본 자산·git push 무변경.

---

## 7. 다음 스텝 (우선순위)

1. **화자 분리(speaker-invariant)가 진짜 1순위**: CMVN만으로 부족. F0/화자임베딩(CAM++) 기반 정규화, 화자별 화이트닝/적응, 또는 성별·화자 불변 특징(포먼트 비율·정규화 스펙트럼, formant-warped mel)을 넣고 **same-gender vs cross-gender 분리 리포트**를 기본으로. cross-gender에서 우연 이상으로 올라오기 전에는 "돌파" 아님.
2. **VTLN α 선택기 개발**: 오라클 헤드룸(7.5~14.5% top-5)을 활용해 (a) dev에서 α별 점수 분포 보정(z/minmax) + 질의별 신뢰도 기반 선택, (b) F0/포먼트/CAM++로 α를 먼저 추정, (c) α를 14개 대신 3~5개 coarse-to-fine 2단계로 줄여 지연 절감. raw-min 외에 top-k 투표/rank fusion을 dev에서 calibration.
3. **B+A+C 앙상블/경량화**: B(정확도) + A(cross-gender)·C(68.7KB, 0.256ms/q)를 점수 정규화 후 결합; on-device는 C 요약벡터 + top-k 후보에만 B DTW.
4. **표현 자체의 한계 돌파**: log-mel/MFCC+DTW는 사람 음절 변별력에 천장. 소형 metric-learning 임베딩(1D CNN/Conformer/Transformer, triplet/ArcFace), 또는 합성 eSpeak+실제 사람 세그먼트로 학습한 프레임/음절 분류기, self-supervised feature 도입 검토. 학습 데이터는 클립/화자 단위 누수 차단.
5. **영어 트랙 정비**: IPA 휴리스틱을 공식 G2P/강제정렬(phoneme-level alignment)로 교체, FLEURS en_us 외 화자 다양성 확보, uniform oracle segmentation 통제도 함께 리포트. Hebrish는 화자/성별 메타 확보 후 별도 whisper 전용 전처리(노이즈/무성음) 실험.
6. **eSpeak→human 브리지**: eSpeak 합성 갤러리를 실제 사람 갤러리로 증강/적응(domain adaptation), 또는 사람이 등록한 소수 템플릿+합성 보조로 재시도.
7. **실기기 검증**: Kotlin 이식 후 안드로이드 CPU에서 단건/배치 지연, 메모리, RTF 실측; 14가설 병렬은 4코어/빅코어 배치 및 전력 예산 포함.

---

## 8. 산출물 · 재현 · 파일 목록

**실험 디렉터리 `experiments/rank15-round12/`**
| 파일 | 내용 |
|---|---|
| `r12_lib.py` | 데이터 로드/분할, log-mel·MFCC·Δ·CMVN·VTLN 워프, summary vector, 배치 DTW/행렬 채점, 지표/McNemar, Rank15 기준선 재평가 |
| `r12_build_lang.py` → `work/en_fleurs_segments.json`, `work/en_hebrish_segments.json` | 영어 FLEURS/Hebrish θ-PLL 세그먼트 + IPA 음절청크 라벨 고정패스 구축 |
| `r12_ipa.mjs` → `work/en_ipa_words.json` | eSpeak WASM en-us IPA 배치 생성(1,191 단어) |
| `r12_axis1.py` → `results/axis1_{ko,en_fleurs,en_hebrish}.json`, `work/pred_*_{A,B,C}.npz` | 후보 A/B/C 그리드(dev 선택) + test/full/성별 지표 |
| `r12_baseline.py` → `results/baseline_*.json`, `work/pred_*_baseline.npz` | 동일 분할 Rank15 2B 기준선 재평가 |
| `r12_axis2_vtln.py` → `results/axis2_vtln_{track}_{A,B}.json`, `work/vtln_*.npz` | α14개 VTLN 병렬 가설, raw-min/정규화 조합/오라클/지연·RTF |
| `r12_axis3_espeak.py` → `results/axis3_espeak_ko_{A,B}.json`, `work/pred_espeak_ko_*.npz` | eSpeak 3,256→human 스모크 |
| `r12_summarize.py` → `results/summary.json`, `results/tables.md` | 전체 요약·McNemar·저장량·집계 |
| `results/summary.json` | 기계 판독용 전체 결과(모든 표·지표·McNemar 포함) |

**본 보고서**: `docs/research/dictation-r12-song-codec-20261228/dictation-rank15-r12-human-report.md`

**재현 명령**
```sh
cd experiments/rank15-round12
python3 r12_build_lang.py                 # 영어 FLEURS/Hebrish 세그먼트 (IPA 캐시 있으면 즉시)
python3 r12_axis1.py ko all               # ko A/B/C 그리드 (~100s)
python3 r12_axis1.py en_fleurs all        # en A/B/C
python3 r12_axis1.py en_hebrish all       # whisper A/B/C
python3 r12_baseline.py ko && python3 r12_baseline.py en_fleurs && python3 r12_baseline.py en_hebrish
python3 r12_axis2_vtln.py ko A && python3 r12_axis2_vtln.py ko B
python3 r12_axis2_vtln.py en_fleurs A && python3 r12_axis2_vtln.py en_fleurs B
python3 r12_axis2_vtln.py en_hebrish A && python3 r12_axis2_vtln.py en_hebrish B
python3 r12_axis3_espeak.py A && python3 r12_axis3_espeak.py B
python3 r12_summarize.py                  # results/summary.json + tables.md
```
- 의존: Python3 + NumPy만(외부 패키지 추가 없음), Node `espeak-ng` WASM은 IPA 생성용, ffmpeg 불필요.
- 데이터는 `real_human.sqlite`와 기존 `syllable_segments.jsonl`·`r8_base.sqlite`만 읽음; 풀 DB 적재·외부 전송·원음 재배포 없음.
