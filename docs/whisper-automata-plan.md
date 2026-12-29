# Whisper Key SoundCode -- 구현 플래닝
> 삼두협의 Round 2 + Claude 취합 2026-03-11

## Phase 1 -- Quick Wins (1-2일)

### 1-A. Gray Coding (1시간, 즉시 효과)
**무엇**: 3-bit 밴드 인덱스를 `gray = n ^ (n >> 1)` 변환 후 SoundCode 패킹
**왜**: 인접 밴드 드리프트 -> 1비트 차이만 발생, 오판 폭발 방지
**스킵**: 디코더 테이블도 같이 추가 (역변환 `while(n>>=1) g^=n`)

### 1-B. 음절 토큰화 (2시간)
**무엇**: confirmed 프레임 연속 -> `{code, frames}` 토큰으로 압축
**왜**: 100fps 슬라이딩이 만드는 jitter 즉시 제거
**구현**: 동일 코드 연속 N프레임 -> 하나의 토큰으로 병합

### 1-C. 발화 게이트 (Gemini 추가, 2시간)
**무엇**: FFT 전체 에너지 상승 + 최소 음성 프레임 수 + 침묵 꼬리 감지
**왜**: 배경 소음이 아닌 실제 발화 구간만 매처에 전달
**구현**: 에너지 임계값 상승 -> onset, 임계값 하락 200ms -> offset

### 1-D. 거리 함수 교체 (3시간)
**무엇**: Hamming -> 순위 인식 비용함수
```
cost(A, B) = Σ position_weight[i] × band_dist[Ai][Bi]
band_dist = 밴드 인덱스 0..7 순환거리 (Gray 코딩 후 1비트 차이면 비용 낮음)
```
**왜**: 순열 코드에 Hamming은 부적절 -- 순서 차이가 의미 있음

**Phase 1 스킵**: Trie, DTW, 복잡한 메트릭, 음소 매핑

---

## Phase 2 -- Core Pipeline (1주)

### 2-A. Weighted Edit Distance (1일)
**무엇**: DTW 대신 토큰 시퀀스에 가중 편집 거리 적용
```
비용: insert/delete = len_penalty, substitute = rank_distance(A, B)
```
**왜**: 1-3음절 명령어엔 DTW 오버스펙. WED가 더 빠르고 충분
**Gemini 추가**: 모음 핵(anchor) 코드에 가중치 높임, 자음 전환부 가중치 낮춤

### 2-B. 명령 템플릿 (반나절)
**무엇**: 명령어당 3-10개 실발화 토큰 시퀀스 저장 (변형 포함)
**구현**: JSON/JSONL 파일 per-command, 수동 녹음으로 시작

### 2-C. 스트리밍 Prefix Beam Search (2일)
**무엇**: 슬라이딩 최근 12토큰 -> 활성 명령 후보 WED 점수 -> threshold 이하 시 발화
**GPT**: 50개 명령 미만이면 Trie 불필요 -> 단순 후보 리스트로 충분

**Phase 2 스킵**: Trie (명령어 많아질 때까지 보류), 멀티유저 모델링, 클라우드

---

## Phase 3 -- Adaptive Learning (1-2주)

### 3-A. 고신뢰 토큰 수집 (1일)
**무엇**: WED 점수 상위 10% 확인 발화만 저장 (실수 학습 방지)

### 3-B. Template Centroid 업데이트 (GPT: medoid, Gemini: average) (2-3일)
**무엇**: 기존 템플릿 + 새 발화 -> 중심값 갱신
```
GPT 방식: k-medoids (실제 존재하는 대표 시퀀스)
Gemini 방식: 이동 평균 (구현 더 쉬움)
추천: medoid가 더 안전 (평균이면 drift 위험)
```

### 3-C. 동적 임계값 (1일)
**무엇**: 명령어별 성공 이력 분산으로 accept threshold 자동 조정
**왜**: 아침/저녁, 피로도에 따라 같은 사람도 발음 변함

**Phase 3 스킵**: 딥러닝/신경망, 음소 anchoring (연구 과제)

---

## GPT vs Gemini 주요 차이점

| 항목 | GPT | Gemini | 채택 |
|------|-----|--------|------|
| Phase 1 완료 시간 | ~6시간 | 1-2일 | GPT (더 구체적) |
| 매처 방식 | Prefix Beam Search | WED + Windowing | 동일 본질 |
| 템플릿 업데이트 | k-medoids | Moving Average | GPT medoid (drift 안전) |
| Trie | >50개 명령에서만 | 언급 없음 | GPT |
| 발화 게이트 | Energy gate | Syllable Anchoring | Gemini (더 구체적) |

## 구현 우선순위 최종 정리

```
[즉시] Gray Coding -> 음절 토큰화 -> 발화 게이트
[1주]  WED 매처 -> 템플릿 파일 포맷 -> Beam Search
[2주+] Template Centroid 업데이트 -> 동적 임계값
[보류] Trie (50개^), DTW, Syllable Anchoring, 신경망
```

---

## 최신 실측 — 2026-12-28 밤 ~ 12-29 새벽 (`wkhush`)

> 범위 주의: 아래 `wk-shorthand-cpp`·파이프 수치는 **호스트 x86_64 Linux 컨테이너(4 vCPU) 실측**이며 **Android NDK/ART 실기기 수치는 미측정**이다. `r1738` 행만 실기(유튜브 재생 + 키보드 타건) `dictation_status` 관측이다. 원음·전사·파일명·PII 0.

| 축 | 실측 (근거) | 상태·한계 |
|---|---|---|
| `wk-shorthand-cpp` 코어 (PR #1486, C++20 · 외부 의존 0) | `zig c++ -O3 -std=c++20 -pthread -ffp-contract=off`; Python 기준본 패리티 **36런 × 27필드 = 972 체크 · 불일치 0**; 706.32초 오디오 **198.9 ms** (**RTF 0.000282**, JS 1.93×, Py 7.56×); 3,600초 연속 스트림 **1.155초** (**3,116×**, 3.21 µs/hop, 힙 할당 0, 피크 RSS 3.89 MB); 100트랙(ko+en 50쌍) × 4스레드 **0.252초** (**11,907×** 집계, 힙 할당 0); `extern "C"` C ABI | 호스트 x86_64 실측 / Android NDK·실기기 미측정 |
| 앱봇 라이브 렌더링 파이프 (PR #1487, 옵트인 기본 OFF) | NDJSON 8스칼라 키(`seq, ts_ms, source, kind, track_id, echo_suppressed, tempo_delta, status`) · 최대 행 158 B · 원음·PII 0; `wk_pipe_contract_test` **105/105**, `wk_jni_contract_test` **42/42**, Kotlin `ShorthandPipeAdapterTest` **11/11** (실제 계약 소스 8파일 컴파일), 픽스처 3파일 **82행 errors 0** | 호스트 스텁 JNI 검증 / NDK 실 컴파일·앱 UI 연결 미측정 |
| `r1738` 라이브 실측 (실기, 유튜브 재생 + 키보드 타건) | `appbot-android` **7.14.679.1738**, `tools/list` 152개; 드롭 **0**, `capture_queue` 0~20 ms(peak 260), `vad RTF 0.022`, `feed` 평균 33 µs; `LiveWindowAsr` ≈**0.28 s** 단어 갱신 / **0.44 s** 행 변경 (`LiveWordPreviewCadence` 호출 0); 타건 18.1초 새 스트림 오트리거 **0**; `agy` `auto_approve` soft-deny 해소 **PASS**(단 폰 `$PATH`에 `bash` 부재); `media_list`가 `tools/list`에 없었음(이후 main에서 해결) | 체감 랙 주범 = `lexical_asr` 최종 디코드 RTF **1.362**(last 1.75, max 5.014 s) + CPU 경합 |
| `wkhush` 설계 상수·UX 원칙 (2026-12-28 밤 확정) | 이름 **`wkhush`** (WK + Hush); **2⁹ = 512 음절/초** 목표 상수; **TTL 2.0 s** · 상한 **100트랙** · **0.2 MB** 고정; "키보드로 쳐도 되고, 속삭여도 되는" — 입력창 플레이스홀더 **`입력하세요 (속삭임도 돼요 🤫)`** | 설계 목표/브랜드 원칙(측정치 아님); `max_ttl=2.00`·`max_tracks=100`은 PR #1486 코드 기본값 |
| 인식률 지표 정직 분리 (합성 vs 사람) | 합성 eSpeak 11차 k512 **91.34% / 99.80%** (equiv top-1 / top-5); 완곡(pitch-shift+vibrato) **2.80% / 8.41%**; eSpeak→human **0.19%**; human→human 12차 **1.58% / 2.77%** (동성 **14.86%** · 이성 **0.24%**) | 합성 기계 TTS 검색과 사람 음성 검색을 절대 합산하지 않는다 |
| 문헌 보강 (2026-12-29, Crossref 재확인) | [4축 18편 + 위상(RPS/PD) 4편 + 인접 철학 5편](../experiments/dictation-literature/oscillator-bezier-medoid-preonset.md): RPS_k = φ_k − k·φ_1 / PD (Degottex & Erro 2014; Wakabayashi et al. 2017; Koutsogiannaki et al. 2014; Mowlaee et al. 2014) + Hermes 1990, Villing et al. 2004, Rakthanmanon et al. 2012, De Wachter et al. 2007, Marković et al. 2018 | 위상 피처는 f0/조화 모델 전제 → 속삭임·8밴드에서는 보조 후보(가설) |

---

## 참고 문헌 (2026-12-28 추가)
- 4축 문헌 18편 + 위상(RPS/PD) 4편 + 인접 철학 5편 검증 참조(가변주기 사인파·베지어 궤적·대표점·pre-onset/속삭임·위상 일치도·비신경망 스트림 DTW/템플릿 인식): [oscillator-bezier-medoid-preonset.md](../experiments/dictation-literature/oscillator-bezier-medoid-preonset.md) · [받아쓰기 연구 백로그 목차](../experiments/dictation-literature/README.md)

## 후속 연구 — 무성 속삭임의 사람 악기 모델 (2026-12-29)

사람의 성대·호기와 성도 공명은 관악기의 음원/관 구조와 닮았지만, 입술·혀·턱 변화가 화자 성분과 음소 성분 모두에 관여한다. [Wolfe, Garnier & Smith (2009)](https://doi.org/10.2976/1.2998482)는 성도/악기 공명 관계를 설명한다. [Kinematics of Loud, Soft, and Whispered Speech (2024)](https://doi.org/10.1159/000536001)는 실제 20명의 속삭임에서 혀·턱 운동이 약한 정상 발성과 다를 수 있음을 보여준다. [Discriminative segmental cues (2023)](https://www.sciencedirect.com/science/article/pii/S0095447023000128)는 무성 모음·마찰음의 공명, 스펙트럼 및 지속시간 단서를 연구한다. [Anikin et al. (2024)](https://doi.org/10.3758/s13428-023-02288-x)의 공명 패턴 척도 정규화는 성도 크기와 발음 변이를 분리하는 기존 계보다. [Vestman et al. (2018)](https://doi.org/10.1016/j.specom.2018.02.009)은 속삭임 화자 변이와 시간가변 필터를 다룬다.

우리의 제안은 **음절 단기 변화 경로**와 **화자 장기 지속 힌트 경로**를 분리해 기존 속삭토큰·트랙 검색에 결합하는 것이다. 실제 무성 발음 4쌍의 탐색 실험에서 후보 수 19→52, 출렁이는 합성 공기 오검출 11/20→0/20; 새 일정한 공명 잡음 오검출 3/30 발생. 이는 중국어 탐색용 후보 개수이지 실제 음절 경계 정답률이나 화자 분리 성능이 아니다. 아직 운영 적용하지 않는다. 별도 한국어 실제 속삭임 경계 검증 및 일반음성 비회귀 필요. [관련 연구 및 실험](../experiments/wkhush-breath-review/LITERATURE.md) · [재현 보고서](../experiments/wkhush-breath-review/README.md).
