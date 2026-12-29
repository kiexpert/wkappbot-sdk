# 가변주기 사인파·다차원 베지어·대표점·pre-onset: 4축 딥다이브 논문 18편 + 위상(RPS/PD) 4편 + 인접 철학 5편 (2026-12-28~29)

작성: 2026-12-28 KST. 이 문서는 속삭속기(Rank15) 다음 실험 백로그의 네 축 — ① 가변주기 사인파 음절리듬(θ-PLL + 3차 베지어 주기 곡선), ② 다차원 베지어 궤적 지문 + 호장 불변 + 연속성 필터, ③ 100만+ 풀의 구간별 최대 커버리지·최소 오차 대표점(Weighted Medoid), ④ 한국어 3중 파열음 `pre-onset`/VOT/f0/속삭임 단서 — 에 대한 **검증된 문헌 참조 모음**이다. 수치는 각 논문의 실험이며 WKAppBot 성능이 아니다.

> **검증 방식(정직 규칙)**
> 모든 논문은 웹 검색과 원문 페이지로 찾고, **Crossref API(`api.crossref.org/works/{DOI}`)** 로 제목·저자·연도·권/호/페이지를 대조했다. NeurIPS 수록 논문은 공식 proceedings 페이지로 확인했다. 수록 18편(축1 4 + 축2 5 + 축3 4 + 축4 5) 전부 DOI 또는 공식 페이지에서 메타데이터를 확인했고, 기억으로 연도·DOI를 채운 항목은 **0건**이다(확인일 2026-12-28). 표 외 보조 문헌 4건은 본문과 참조 목록에서 별도 표기했다.
>
> Kaufman & Rousseeuw는 표 1행(3-2)이 1987·1990 두 문헌이므로 **BibTeX 항목은 19개(본문 18편) + 보조 4개 = 23개**다. 인용 키는 각 BibTeX 항목의 첫 필드(`ghitza2011linking` 등)를 쓰라.

> **2026-12-29 보강(모두 Crossref 재확인)**: ① **축 5 — 위상 일치도 검증 문헌 4편**(`RPS_k = φ_k − k·φ_1`, `PD = Δ_k RPS_k`) ② **인접 철학 문헌 5편**(비신경망·결정론 음성 프런트엔드, 슬라이딩 스트림 DTW, 템플릿(예시) 인식). 각 논문에 우리 `wkhush`(2026-12-28 밤 확정된 속삭속기 브랜드명: WK + Hush)와 **닮은 점 / 다른 점**을 1줄씩 붙였다. 보강 후 본문 **27편**(18 + 4 + 5), BibTeX **32항목**(본문 28항목 — Kaufman 2항목 포함 — + 보조 4항목). 새 인용 키는 각 BibTeX 첫 필드를 쓰라.

> **2026-12-29 실측 보강**: `음절 t₀`(Syllable T-zero, 티제로) 용어 정립 + 3단 물리 시그니처 v2 실측(`[3]` 모음성 지속, PR #1537) + 다음 확장 설계(Mixed Guard Band·Event-Triggered Onset FFT, 미측정)를 아래 "2026-12-29 실측" 절에 추가했다. 문헌 27편·BibTeX 32항목은 무변경이다.

---

## 한눈에 보는 4축 지도

| 축 | 우리 아이디어 | 대표 논문(검증됨) | 우리에게 주는 한 줄 |
|---|---|---|---|
| 1 | 가변주기 사인파 음절리듬 (θ-PLL + 베지어 주기 곡선) | Ghitza 2011; Räsänen et al. 2018; Hyafil et al. 2015; Large & Jones 1999 | **에너지 게이트로만 위상을 갱신하는 2–8 Hz 공진기/PLL**이 정확히 같은 계보. 락이 풀리면 인지율이 급락한다는 것이 모델의 핵심 주장 — 무음 구간에서 위상을 자유진동시키면 유령 음절이 생기는 것과 같은 이치. |
| 2 | 다차원 베지어/스플라인 궤적 + 호장 불변 지문 + 연속성 필터 | Jesus & Cawley 1997; Gubian et al. 2015; Keogh & Ratanamahatana 2005; Srivastava et al. 2011; Alt & Godau 1995 | 3차 베지어 4제어점으로 음절 곡선 압축은 선례 있음. 단 **파열음은 단일 3차 곡선이 실패**했다는 보고가 있어 코너 분할 필수. DTW 프리필터는 **LB_Keogh 하한**이 정석. |
| 3 | 100만+ 풀의 구간 최대 커버리지·최소 오차 대표점 (Weighted Medoid) | Nemhauser et al. 1978; Kaufman & Rousseeuw 1987/1990; Gonzalez 1985; Tiwari et al. 2020 (BanditPAM) | "커버리지 최대화"는 **facility location = monotone submodular**, greedy가 (1−1/e) 보장. "최소 오차 대표점"은 **k-medoids(PAM/CLARA)**, 100만 규모는 **샘플 기반 bandit PAM**으로 O(n log n). |
| 4 | 한국어 3중 파열음 `pre-onset`/VOT/f0/속삭임 단서 | Cho & Ladefoged 1999; Cho, Jun & Ladefoged 2002; Lee et al. 2013; Tartter 1989; Meynadier & Gaydina 2013 | 일반 발성은 VOT(포티스↔기식) + f0(레니스) 이중 단서. **속삭임에서 f0가 사라지면 폐쇄 길이(84 vs 59 ms)·버스트/기식 강도·F1 cutback이 남는다.** 단 속삭임 증거는 불어/영어 2-way라 한국어 3-way로의 외삽은 가설. |

---

## 축 1 — 가변주기 사인파 음절리듬 (θ-oscillator / neural entrainment / PLL)

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | Rank15/음절리듬 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 1-1 | *Linking Speech Perception and Neurophysiology: Speech Decoding Guided by Cascaded Oscillators Locked to the Input Rhythm* — Oded Ghitza (2011) | Frontiers in Psychology, 2:130 | DOI `10.3389/fpsyg.2011.00130` · https://www.frontiersin.org/journals/psychology/articles/10.3389/fpsyg.2011.00130/full | TEMPO 모델. **θ 오실레이터를 PLL의 VCO로 보고** 입력 리듬(변조 스펙트럼)에 위상 고정. θ는 **4–10 Hz(주기 100–250 ms)** 로 제한, β=4×θ(16–40 Hz), γ=4×β로 캐스케이드. **위상 고정이 유지되는 동안만 인지율이 높고, 락이 풀리면 급락**. | 우리 PLL의 주기 범위 클램프 근거: `f(t)∈[4,10] Hz`(또는 음절 2–8 Hz 넓게). θ 사이클 = 음절 윈도. **게이트 닫힘 구간에서 위상 오차(innovation)를 0으로** 두는 설계가 모델의 "락 유지"와 같은 발상. | 인지신경과학 모델(합성/심리물리 검증 중심), 잡음·실시간 검출기 벤치마크 없음. θ-음절 단위 논쟁 있음(같은 저자 2013 반박 대응). |
| 1-2 | *Pre-linguistic segmentation of speech into syllable-like units* — Okko Räsänen, Gabriel Doyle, Michael C. Frank (2018; 온라인 2017) | Cognition, 171:130–150 | DOI `10.1016/j.cognition.2017.11.003` · https://doi.org/10.1016/j.cognition.2017.11.003 (PDF: https://sites.socsci.uci.edu/~lpearl/colareadinggroup/readings/RasanenEtAl2018_ProsodicSeg.pdf, 코드: https://github.com/orasanen/thetaOscillator) | **20개 감마톤 밴드(100–7500 Hz)** 엔벨로프를 **1000 Hz로 다운샘플** → 밴드별 **감쇠 조화 진동자(2차 공진기)** (예: `f0=5 Hz, Δf=6 Hz → 2–8 Hz`; 개발셋 최적은 `f0=8 Hz, Q=0.8, δ=0.01`) → 상위 N개 밴드 진폭의 곱을 **sonority envelope**으로 → **최대=음절 핵, 최소=경계**. 언어별 튜닝 없이 영어·핀란드어·에스토니아어에서 **F≥0.74**(수동 주석), **F=0.71**(Brent IDS). | **가장 직접적인 구현 청사진**: 우리 8밴드 엔벨로프에 2차 공진기 1개(또는 밴드별)를 얹고, 상위 밴드 진폭 곱(또는 가중합)으로 sonority envelope을 만든 뒤 극값으로 경계. 1000 Hz는 과하므로 200–500 Hz로 데시메이트해도 프레임당 곱셈 몇 회. **우리 8밴드가 이미 있으니 새 프런트엔드 불필요.** | 과분할/과소분할 균형은 좋지만 언어학적 음절과는 다름(F 0.74 한계). 조용한 낭독 코퍼스 중심, 잡음·속삭임 미평가. 최소점이 분절음 중간에 떨어질 수 있음(폐쇄/기식 경계와 불일치 가능). |
| 1-3 | *Speech encoding by coupled cortical theta and gamma oscillations* — Alexandre Hyafil, Lorenzo Fontolan, Claire Kabdebon, Boris Gutkin, Anne-Lise Giraud (2015) | eLife, 4:e06213 | DOI `10.7554/eLife.06213` · https://elifesciences.org/articles/06213 | θ(6–8 Hz)–γ(25–45 Hz) 결합 스파이킹 회로. **θ가 음절 리듬을 유연하게 추적**하고 γ 스파이크를 음절 내부에서 시간 정렬. 경계 검출에서 선형 경계검출기·Mermelstein 알고리즘보다 우수(p<10⁻¹²). **2×·3× 시간압축에서도 우연 이상**, 성능 피크는 **음절 길이 100–300 ms**. | 2단(느린 템포→θ) 구조를 넣더라도 **"θ가 리듬을 추적"이 핵심**이라는 근거. 변속(2×–3×)에서 무너지지 않으려면 주기 적응이 필수. 100–300 ms를 유효 음절 길이 게이트(최소 불응기 ~100 ms)로. | 스파이킹 미세회로 모델(연산 무거움) — 우리 경량 구현과는 거리. "결합"이 성능에 필요하다는 결과는 2단 FM을 정당화하지만, 우리 백로그의 1단 PLL 우선 원칙은 유지하는 게 안전. |
| 1-4 | *The dynamics of attending: How people track time-varying events* — Edward W. Large, Mari Riess Jones (1999) | Psychological Review, 106(1):119–159 | DOI `10.1037/0033-295X.106.1.119` · https://doi.org/10.1037/0033-295X.106.1.119 | 주의(attending)를 **내재적 진동자(attentional oscillator)** 로 설명. 진동자는 사건 주기에 **entrain**되고, **위상/주기 재설정(phase/period resetting)** 으로 **템포 변조(tempo modulation)를 추적**. 두 진동자 2:1 결합으로 리듬 형태를 지각. | 우리 PLL의 **주기 학습(period adaptation)** 항의 이론적 뿌리. 경계가 들어올 때마다 `T(t)`를 조금씩 당기는 "phase/period resetting" → 그 변화량을 **3차 베지어 제어점**에 반영하면 계단 점프 없는 가변 주기 곡선. | 음악·톤 지각 심리 모델(음성 아님). 잡음/순음 구간 파라미터 없음. 수치 그대로 이식할 구현체는 아님. |

**축 1 적용 메모**
- **이미 우리 백로그와 거의 같은 구조**: 2–8 Hz 공진기 + 에너지 게이트 PLL + 베지어 주기 곡선은 Ghitza(2011)·Räsänen(2018)·Large & Jones(1999)의 세 요소를 한 몸으로 합친 것. 새로 고칠 점은 **"위상 갱신을 게이트 안에서만"** 하고 **최소 불응기(θ 100–250 ms)** 를 명시하는 것.
- Räsänen의 **"상위 N 밴드 진폭 곱 = sonority"** 는 우리 8밴드 랭크 프로파일의 연속값 버전으로, `상위 밴드 수`가 아니라 **연속 진폭**을 쓴다는 차이가 있음. 8밴드에서 초성(고역 버스트)과 모음(저역 포먼트)의 에너지 분산을 자연스럽게 살림.
- 속삭임은 포먼트 에너지가 약하고 마찰/기식 고역이 상대적으로 강하므로, sonority 가중을 **고역 밴드(4~7)** 에 조금 더 주는 변형을 페어드로 1개만 시험할 가치 있음(과적합 방지).

---

## 축 2 — 다차원 베지어/스플라인 궤적 & 호장 불변 지문 + 연속성 필터

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | Rank15/베지어 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 2-1 | *Speech coding and synthesis using parametric curves* — Luís M. T. Jesus, Gavin C. Cawley (1997) | Eurospeech 1997, pp. 597–600 | DOI `10.21437/Eurospeech.1997-218` · https://doi.org/10.21437/eurospeech.1997-218 | 239문장(남성 화자, 16 kHz)에서 12차 LSP를 뽑아 **다이폰 전이 곡선 하나를 단일 3차 베지어 세그먼트**로 Levenberg–Marquardt 피팅. 끝점 접선 0 제약으로 LSP당 **4개 파라미터**만 남김(C¹ 연결). 대부분 전이는 잘 맞지만 **파열음 같은 급격한 전이는 더 복잡한 모델(폐쇄·방출·방출후 단계의 다중 세그먼트)이 필요**하다고 명시. | 우리 48점 랭크 프로파일(또는 시간+에너지 2D 곡선)을 **제어점 4개 3차 베지어**로 압축하는 선례. **파열음은 한 세그먼트로 무리** → 코너(버스트/폐쇄)에서 분할해 2세그먼트로 피팅. 인접 세그먼트는 G¹(접선 방향 일치)로 이어 "연속성 필터"에 사용. | LSP 스펙트럴 포락선 전이 모델(합성 목적), clean·단일 남성 화자, 속삭임/잡음 없음. 에너지 포락선 자체의 베지어 피팅 결과는 아님. |
| 2-2 | *Using Functional Data Analysis for investigating multidimensional dynamic phonetic contrasts* — Michele Gubian, Francisco Torreira, Lou Boves (2015) | Journal of Phonetics, 49:16–40 | DOI `10.1016/j.wocn.2014.10.001` · https://doi.org/10.1016/j.wocn.2014.10.001 | FDA 방법론: f0/포먼트 궤적을 **B-스플라인 기저 + 거칠기 페널티(roughness penalty)로 평활**해 연속 함수로 만들고, **시간 등록(time registration: 모든 궤적을 같은 길이로 스케일)** 후 다차원(F1·F2·f0)을 함께 주성분 분석. 마이크로프로소디/트래커 오류를 제거하려 평활도를 조절. **시간 정규화는 지속시간 정보를 별도로 다뤄야 한다**고 명시. | 48점을 B-스플라인(3차, 6–8매듭) 계수 몇 개로 압축하고, 1차 미분(접선)을 해석적으로 얻어 **연속성 필터**(접선 급변 = 충격음/박수)에 사용. 곡선을 [0,1]로 시간 등록하면 1×–4× 변속에 거의 불변. PCA 상위 계수(3–5개)가 지문. | 음성학적 대비 분석용 도구(오프라인), 실시간 지연 없음. 평활이 미세 정보(버스트)를 지울 수 있음 → **폐쇄/버스트는 평활 전 피처로 별도 보존**. |
| 2-3 | *Exact indexing of dynamic time warping* — Eamonn Keogh, Chotirat Ann Ratanamahatana (2005) | Knowledge and Information Systems, 7(3):358–386 | DOI `10.1007/s10115-004-0154-9` · https://doi.org/10.1007/s10115-004-0154-9 | DTW의 정확 인덱싱을 위한 **하한(lower bound) LB_Keogh**: 질의 Q의 Sakoe–Chiba 밴드 반경 r로 상·하 포락선 `U_i=max(q_{i−r..i+r})`, `L_i=min(...)`을 만들고, 후보 C의 밴드 밖 값만 포락선까지의 비용으로 합산 → `LB_Keogh(Q,C) ≤ DTW(Q,C)` **거짓 제거(false dismissal) 없음**을 증명. 32개 데이터셋에서 LB_Yi보다 3.95배, LB_Kim보다 6.06배 많이 프루닝. PAA 축소 버전도 제시. | **k192/256 후보를 DTW 전에 거르는 하한**으로 바로 사용: 48점×8밴드 랭크 프로파일에서 포락선 U/L을 질의마다 한 번 계산(밴드 폭 r=8) → 후보별 O(48×8) 비교만으로 현재 최고점 이상이면 DTW 생략. 우리 fine DTW 비용의 대부분이 후보당 0.039 ms인 점을 생각하면 저장 효과가 좋음. | 우리 비용은 Huber(δ=1)+0.5×setrank 하이브리드라 **표준 L2 LB_Keogh를 그대로 쓰면 하한 보장이 깨질 수 있음**. 같은(또는 더 작은) 단계 비용으로 포락선 하한을 만들어 **경험적으로** 검증해야 함. 비대칭(sym2) DTW도 별도 확인. |
| 2-4 | *Shape Analysis of Elastic Curves in Euclidean Spaces* — Anuj Srivastava, Eric Klassen, Shantanu H. Joshi, Ian H. Jermyn (2011; 온라인 2010) | IEEE TPAMI, 33(7):1415–1428 | DOI `10.1109/TPAMI.2010.184` · https://doi.org/10.1109/TPAMI.2010.184 | 곡선 β(t)를 **SRV(square-root velocity) `q(t)=β′(t)/√‖β′(t)‖`** 로 표현하면 탄성 메트릭이 L² 메트릭으로 단순화되고, **재매개변수화(속도 변화) 군이 등거리변환으로 작용** → 곡선 모양 거리가 속도·매개변수화에 불변. 단위 길이 곡선은 L² 구 위의 점. | **호장(arc-length) 재매개변수화의 이론적 근거**: (시간, 에너지, 밴드 벡터) 곡선을 SRV 또는 누적 호장으로 리샘플하면 속도 1×–4×·비균일 변속에서 같은 모양이 같은 지문이 됨. 구현은 가벼움: 누적 호장으로 48점 재샘플(베지어 곡선 위에서 analytically). | SRV는 미분 기반 → 잡음에 민감(평활 필요), 특징 스케일(에너지 vs 시간)에 따라 호장이 달라짐 → 정규화 필수. 폐쇄/버스트의 급한 코너는 호장이 한 점에 몰림. |
| 2-5 | *Computing the Fréchet Distance Between Two Polygonal Curves* — Helmut Alt, Michael Godau (1995) | International Journal of Computational Geometry & Applications, 5(1–2):75–91 | DOI `10.1142/S0218195995000064` · https://doi.org/10.1142/S0218195995000064 | **Fréchet 거리**("개와 산책자"): 두 곡선을 **단조(뒤로 가지 않는) 재매개변수화**로 대응시킬 때 최대 거리의 최솟값. 단순 하우스도르프와 달리 **곡선의 진행(course)을 반영**하고 매개변수화에 호환. 다각형 곡선 p·q변에 대해 결정 문제 O(pq log pq). | 베지어 4제어점으로 만든 **작은 다각형(제어 다각형)** 사이의 이산/연속 Fréchet을 k192/256 **1차 프리필터** 또는 보조비용으로. 속도 변화에 불변(단조 재매개변수화)이고, Hausdorff와 달리 다른 코스를 벌점. 제어점 4개면 비용 아주 작음. | 하우스도르프와 마찬가지로 **이상치(outlier) 한 점에 민감**(최대값). 랭크/허버 비용과 스케일 다름 → 보조비용 가중치 β 튜닝 필요. 우리 DTW와 동치 아님. |

> **표 외 구현 참고(실제 문헌 확인됨)**: Philip J. Schneider, *An Algorithm for Automatically Fitting Digitized Curves*, Graphics Gems (Academic Press, 1990), pp. 612–626 — 코드-길이(chord-length) 매개변수화 → 3차 베지어 최소제곱 피팅 → Newton–Raphson 재매개변수화 → 최대 오차 지점에서 재귀 분할, **G¹ 연속** 보장. 우리 베지어 피팅 구현 시 이 알고리즘이 사실상 표준(ACM DL: https://dl.acm.org/doi/10.5555/90767.90941, 저자 C 코드 `FitCurves.c` 공개).

**축 2 적용 메모**
- "다차원 베지어"는 (a) 곡선 **압축**(제어점 4개×차원), (b) **호장 불변** 거리(SRV/호장 재샘플), (c) **연속성 필터**(G¹ 접선 급변 = 충격/박수) 세 가지로 나눠서 각각 독립 실험하는 게 안전.
- 파열음(폐쇄→버스트→기식)은 **평활·단일 베지어의 사각지대**. Jesus & Cawley 1997이 정확히 이 한계를 보고함 → 폐쇄/방출/방출후를 **분할점(corner)** 으로 두고 세그먼트별 베지어.
- DTW 프리필터로는 **LB_Keogh(정확 하한, 거짓 제거 없음)** 이 먼저고, Fréchet/베지어 거리는 그 다음 보조 점수. 우리 하이브리드 비용에 맞춘 하한은 반드시 페어드 검증.

---

## 축 3 — 대규모(100만+) 풀의 구간별 최대 커버리지 · 최소 오차 대표점 (Weighted Medoid)

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | 100만 풀 대표 선발 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 3-1 | *An analysis of approximations for maximizing submodular set functions—I* — G. L. Nemhauser, L. A. Wolsey, M. L. Fisher (1978) | Mathematical Programming, 14(1):265–294 | DOI `10.1007/BF01588971` · https://doi.org/10.1007/BF01588971 | **submodular 함수** `z(S)+z(T) ≥ z(S∪T)+z(S∩T)` 의 K개 원소 최대화. **greedy가 `(1 − ((K−1)/K)^K)` ≥ `1−1/e`(≈0.632) 근사**를 보장. **비용무지 설비입지(uncapacitated location) `z(S)=Σ_i max_{j∈S} c_ij` 가 특수 사례**이며 submodular. | 커버리지 함수 `F(S)=Σ_i w_i max_{j∈S} sim(i,j)`(facility location)를 그대로 greedy로 최대화 → 대표 k개 선발의 이론적 보장. lazy greedy/표본 평가로 100만 후보 비용 절감. | NP-hard; 보장은 최악 63.2%이고 실측 품질은 데이터 의존. greedy는 희귀 구간(tail)을 놓칠 수 있어 k-center/페어드 검증 보완 필요. |
| 3-2 | *Clustering by means of medoids* — Leonard Kaufman, Peter J. Rousseeuw (1987); *Finding Groups in Data* ch.3 CLARA (1990) | 1987 L1-norm conf. pp.405–416; Wiley 1990 ch.3 pp.126–163 | DOI `10.1002/9780470316801.ch3` (CLARA) · https://doi.org/10.1002/9780470316801.ch3 · 1987 PDF: https://wis.kuleuven.be/stat/robust/papers/publications-1987/kaufmanrousseeuw-clusteringbymedoids-l1norm-1987.pdf | **k-medoids**: 실제 관측치 중 대표(medoid) k개를 골라 **`Σ_j min_m d(j,m)` 최소화**. PAM = **BUILD**(하나씩 최대 감소점 추가) + **SWAP**(medoid-비medoid 교환). **CLARA**: `n′=40+2k` 서브샘플에 PAM 반복 → 전체는 O(k³+n)로 선형, 최적 샘플 반환. | 버킷별 최소 오차 대표점을 BUILD+SWAP으로 다듬고, 1M 규모는 CLARA식 서브샘플·반복 샘플로 후보 평가. | PAM은 O(n²) 메모리·시간. CLARA는 무작위 샘플링이라 작은/희귀 클러스터를 놓칠 수 있음. |
| 3-3 | *Clustering to minimize the maximum intercluster distance* — Teofilo F. Gonzalez (1985) | Theoretical Computer Science, 38:293–306 | DOI `10.1016/0304-3975(85)90224-5` · https://doi.org/10.1016/0304-3975(85)90224-5 | **farthest-first traversal**: 임의의 점 → 매번 현재 중심들에서 가장 먼 점을 새 중심으로. 삼각부등식을 만족하면 **min-max(클러스터 최대 직경) 문제에 2-근사**, O(kn), P≠NP면 이보다 나은 근사 불가. | farthest-first로 "가장 안 덮인 꼬리 구간"의 최악 오차를 2-근사 보장 — 평균 커버리지 greedy의 약점 보완, 초기 시드로도. | 삼각부등식 필요 → DTW 거리(비메트릭 가능)에는 직접 적용 금지. 이상치에 민감. |
| 3-4 | *BanditPAM: Almost Linear Time k-Medoids Clustering via Multi-Armed Bandits* — Mo Tiwari, Martin J. Zhang, James Mayclin, Sebastian Thrun, Chris Piech, Ilan Shomorony (2020) | NeurIPS 2020, 33:10211–10222 | https://proceedings.neurips.cc/paper_files/paper/2020/hash/73b817090081cef1bca77232f4532c5d-Abstract.html · arXiv:2006.06856 | PAM의 각 BUILD/SWAP 반복을 **best-arm identification(UCB/연속제거)** 로 바꿔 반복당 O(n²)→**O(n log n)**. 가정(보상 sub-Gaussian 등) 하에 **높은 확률로 PAM과 동일 결과**. 최대 **4× 빠르고 최대 200× 적은 거리 계산**, 68k PBMC·MNIST·Code.org 검증. | 1M 풀에서 medoid 후보 점수를 표본 참조점으로 추정(best-arm/UCB) → n² 거리행렬 없이 BUILD/SWAP; 해밍32 거리로 초기 스크리닝. | sub-Gaussian 보상·O(1) 거리 가정. "PAM과 동일 결과"는 높은 확률. 1M×k log n도 여전히 큼 → 후속 BanditPAM++/CLARA 병행. |
| 3-5 | *(표 외 후속)* BanditPAM++ — M. Tiwari et al. (2023) | NeurIPS 2023 | arXiv:2310.18844 · https://arxiv.org/abs/2310.18844 | BanditPAM의 반복 내/반복 간 정보 재사용으로 O(k)배 추가 가속, 동일 결과. CIFAR10에서 10× 이상. | 100만 규모에서 BanditPAM류 구현 시 우선 검토(같은 아이디어의 후속). | BanditPAM과 동일 가정. |

**축 3 적용 메모 (100만 돌파 전에는 설계·합성 검증만, 실제 prune 금지)**
- **"구간별 커버리지 최대" = facility location 함수** `F(S)=Σ_{i∈pool} w_i · max_{j∈S} sim(i,j)` (또는 `−min_j d(i,j)`). 가중치 w_i ≥ 0이면 monotone submodular 유지 → **lazy greedy**가 (1−1/e) 보장. "구간"은 대표점이 커버하는 관측 집합(버킷: 모드×속도×잡음×초성계열×음절길이)으로 정의하면 우리 규칙과 정확히 맞음.
- **"그 구간 안에서 최소 오차 대표점" = k-medoids/PAM의 medoid**. Greedy로 버킷별 대표를 대충 고른 뒤 PAM SWAP으로 `Σ min d(i,m)`을 다듬고, 100만 규모에서는 **CLARA식 서브샘플** 또는 **BanditPAM식 표본 평가**로 후보 점수를 추정.
- **꼬리(tail) 커버**: 평균 커버리지 greedy는 희귀 구간을 놓치기 쉬움 → **Gonzalez farthest-first**로 "가장 안 덮인 구간의 최악 오차점"을 무리 없이 2-근사로 보장. 단 **삼각부등식 필요** → DTW 거리(우리 fine 비용)는 삼각부등식이 깨질 수 있으므로, **해밍32 코드/특징 공간 유클리드** 같은 메트릭에서 farthest-first를 돌리고 fine DTW는 검증용으로만.
- **주의**: Nemhauser 보장은 "최적 대비 63.2%"라는 최악 보장일 뿐, 실측은 그보다 좋을 수도/달라질 수도 있음. 우리 지표는 "커버리지"뿐 아니라 **인식률 하락 없음**이므로, 대표 선발 후 **G{1}/G{1,2} 페어드 인식률**로 반드시 확인.

---

## 축 4 — 한국어 3중 파열음 `pre-onset` / VOT / f0 / 속삭임(whisper) 단서

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 단서 (확인된 내용) | 우리 Rank15 pre-onset/파열음 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 4-1 | *Variation and universals in VOT: evidence from 18 languages* — Taehong Cho, Peter Ladefoged (1999) | Journal of Phonetics, 27(2):207–229 | DOI `10.1006/jpho.1999.0094` · https://doi.org/10.1006/jpho.1999.0094 | 18개 언어의 VOT 실측으로 **보편성과 언어별 변이**를 정리. 한국어 무성 3중 파열음의 VOT 범위를 비교 데이터로 제시. | VOT 하드 임계값을 언어 보편 상수로 박지 말고, **한국어 화자·모드별 분포**로 정규화하는 근거. | 모달 발성·읽기 자료 위주. VOT만으로는 서울 레니스↔기식이 겹쳐(4-3) 단독 결정 불가. |
| 4-2 | *Acoustic and aerodynamic correlates of Korean stops and fricatives* — Taehong Cho, Sun-Ah Jun, Peter Ladefoged (2002) | Journal of Phonetics, 30(2):193–228 | DOI `10.1006/jpho.2001.0153` · https://doi.org/10.1006/jpho.2001.0153 | 12명(서울 4, 제주 8). **VOT: 기식 > 레니스 > 포티스**; **버스트 에너지: 기식이 더 큼**; **f0: 레니스가 포티스·기식보다 낮음**; **H1–H2(발성 유형): 레니스 > 기식 > 포티스(포티스는 음수)** — 차이는 모음 중점까지 이어짐. | 일반 발성에서 우리 8밴드 랭크 프로파일이 놓치는 **f0 onset·H1–H2(스펙트럴 틸트)** 를 보조 피처로. 속삭임에서 H1–H2는 불가능하지만 **버스트 에너지(고역)** 는 Cho의 단서와 일치. | 모달 발성·제주 방언 혼합·통제된 음절. H1–H2는 화자/모음 영향이 커 정규화 필요. |
| 4-3 | *Speakers of tonal and non-tonal Korean dialects use different cue weightings in the perception of the three-way laryngeal stop contrast* — Hyunjung Lee, Stephen Politzer-Ahles, Allard Jongman (2013) | Journal of Phonetics, 41(2):117–132 | DOI `10.1016/j.wocn.2012.12.002` · https://doi.org/10.1016/j.wocn.2012.12.002 (PMC: https://pmc.ncbi.nlm.nih.gov/articles/PMC4188348/) | 42명(서울/경상) VOT·F0 조작 지각. VOT와 F0는 **trade-off**. 서울: **F0가 레니스 판단의 주 단서**, 기식은 VOT+F0. **짧은 VOT(10–22 ms) → 포티스 >90%**, **긴 VOT(≥106 ms) → 기식**, **VOT는 레니스에는 약한 단서**(VOT 중간 구간은 F0가 갈라 줌). 경상은 VOT 주 단서·F0 보조. | normal 모드 결정 구조: 짧은 VOT→포티스, 긴 VOT→기식, 중간 VOT→f0(낮음=레니스, 높음=기식); whisper에서 f0 제거 시 남는 단서는 4-4·4-5. | 조작 자극·/p/ 음절 지각 실험으로 자연 속삭임 아님. 방언·연령 차이 큼. |
| 4-4 | *What's in a whisper?* — Vivien C. Tartter (1989) | JASA, 86(5):1678–1683 | DOI `10.1121/1.398598` · https://doi.org/10.1121/1.398598 | 속삭임 초성 18종 식별 실험. 장소·방법(place/manner)은 보존, 유성성(voicing)은 덜. **버스트·기식/마찰 지속시간과 강도, F1 cutback** 이 유성성 단서로 제안됨. | whisper에서 버스트/기식 지속시간·강도, F1 cutback을 보조 피처로 — pre-onset/방출 직후 창에 직접 대응. | 영어 무의미 음절, 훈련 없는 청자, 한국어 3-way 아님. 소수 피험자. |
| 4-5 | *Aerodynamic and durational cues of phonological voicing in whisper* — Yohann Meynadier, Yulia Gaydina (2013) | Interspeech 2013, pp. 335–339 | DOI `10.21437/Interspeech.2013-95` · https://doi.org/10.21437/interspeech.2013-95 | 불어 4화자, 속삭임 vs 일반. 무성 파열음 **폐쇄 지속시간 84 vs 유성 59 ms**(총 108 vs 82 ms). **속삭임에서는 방출(release) 지속시간이 변별에 무역할**(24 vs 23 ms; 일반은 30 vs 20 ms). 폐쇄 전 모음 길이·구강내압 차이도 유지(압력 차는 절반). | whisper에서 폐쇄 길이(84 vs 59 ms)를 pre-onset 피처로 복원; 방출 지속시간(VOT 유사)만 의존하지 말 것. | 불어 2-way(유성/무성), 화자 4명, 한국어 3-way·기식 대립 아님 → 외삽은 가설. |

> **표 외 보조 문헌(검증됨)**: Higashikawa, Green, Moore & Minifie (2003), *Lip Kinematics for /p/ and /b/ Production during Whispered and Voiced Speech*, Folia Phoniatrica et Logopaedica 55(1):17–27, DOI `10.1159/000068059` — "속삭임에서는 VOT와 f0 단서가 사라져 **버스트 지속시간·진폭, 포먼트 전이**에 의존"(초록), 입술 운동학 차이 실측. · Ghitza (2013) *The theta-syllable…* Frontiers in Psychology 4:138, DOI `10.3389/fpsyg.2013.00138`.

**축 4 적용 메모 (우리 데이터에 바로)**
- **일반 발성**은 Lee et al. 2013의 결정 구조를 그대로: 짧은 VOT → 포티스, 긴 VOT → 기식, 중간 VOT → f0(낮으면 레니스, 높이면 기식). Cho et al. 2002의 **f0 onset + H1–H2/틸트**가 레니스↔(포티스·기식)을 가르는 핵심.
- **속삭임**은 f0·H1–H2가 없음(우리 5차 실측: eSpeak whisper F0 검출 0/52 프레임). 남는 단서: (a) **폐쇄 길이**(Meynadier: 84 vs 59 ms — 정확히 우리 `POWER_FLOOR`가 잘라내는 pre-onset 구간!), (b) **버스트/기식 강도·지속시간**(Tartter; Cho의 burst energy), (c) **F1 cutback/포먼트 전이 기울기**. → **pre-onset/폐쇄·첫 상승 전 고역 에너지**는 속삭임 파열음 구별에 이론적으로 가장 값싼 미개척 구간.
- **주의**: 한국어 3-way를 속삭임으로 직접 조작한 논문은 이번 검색에서 확인되지 않음(영어/불어 2-way voiced-voiceless 속삭임 연구가 대부분). 따라서 Korean 3-way whisper로의 외삽은 **가설**이며, 최종 판정은 우리 합성/eSpeak 데이터 실측과 사람 속삭임 패널로 해야 함. 또한 eSpeak `ko+whisper` 합성음의 폐쇄/기식 표현이 실제 사람과 다를 수 있음(7차 실험의 한계와 동일).

---

## 축 5 — 위상 일치도 검증: RPS(Relative Phase Shift) · PD(Phase Distortion) (2026-12-29 보강, 4편)

`wkhush`가 스펙트럼 **크기**만 쓰는 8밴드 랭크 프로파일에서 한 걸음 더 나갈지 판단하기 위한 위상 문헌이다. 두 양의 정의는 적응 조화 모델(adaptive harmonic model)에서 고조파 k의 순간 위상 `φ_k`로
**`RPS_k = φ_k − k·φ_1`** (기준 고조파 1의 위상만큼 선형 위상을 제거), **`PD_k = Δ_k RPS_k = RPS_{k+1} − RPS_k = θ_{k+1} − θ_k − θ_1`** 이다. RPS·PD는 고조파 위상의 **일관성(매끄러움)**을 재는 닫힌 식 스칼라이고, 신경망·학습이 필요 없다.

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | 우리 wkhush 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 5-1 | *A uniform phase representation for the harmonic model in speech synthesis applications* — Gilles Degottex, Daniel Erro (2014) | EURASIP Journal on Audio, Speech, and Music Processing, 2014(1):38 | DOI `10.1186/s13636-014-0038-1` · https://doi.org/10.1186/s13636-014-0038-1 | 적응 조화 모델의 순간 위상에서 최소위상 성분을 빼고 **국소 PD(Phase Distortion)**를 계산한 뒤, 프레임 이웃에서 **PD의 단기 평균과 표준편차**를 특징으로 쓴다. 유성/무성 이진 판정 없이(uniform) 최대위상 성분(평균)과 잡음도(표준편차)를 연속값으로 표현 → HMPD 보코더가 리스닝 테스트에서 STRAIGHT 급(남성 음성은 더 선호). 고 f0에서 조화 모델 자체의 한계도 명시. | 닮은 점: 위상 정보를 **결정론적 닫힌 식**으로 계산해 스칼라 몇 개(PD 평균·표준편차)로 요약하는 태도. 다른 점: f0·조화 모델이 전제인 합성/보코더용 표현이라, f0가 사라지는 속삭임과 우리 8밴드(조화 아님)에는 그대로 쓸 수 없고 **유성 프레임 검증·보조 피처 후보**로만 검토. | 합성·리스닝 테스트 중심, 음성 인식·잡음·속삭임 미평가, 고 f0 한계를 저자들이 명시. |
| 5-2 | *Phase reconstruction method based on time-frequency domain harmonic structure for speech enhancement* — Yukoh Wakabayashi, Takahiro Fukumori, Masato Nakayama, Takanobu Nishiura, Yoichi Yamashita (2017) | ICASSP 2017, pp. 5560–5564 | DOI `10.1109/ICASSP.2017.7953220` · https://doi.org/10.1109/ICASSP.2017.7953220 | 시간-주파수 영역의 고조파 구조에서 **phase distortion(PD)**를 이용해 인공적이지 않은(자연스러운) 위상 스펙트럼을 재구성하고, 그 위상으로 음성 향상을 수행. 객관 실험에서 음성 품질과 효율이 개선됨을 보고. | 닮은 점: PD로 프레임의 고조파 위상 일관성을 재는 절차(이웃 고조파·인접 프레임 사이 위상차의 매끄러움)가 우리 θ-PLL 위상 락과 경계 프레임 검증의 보조 신호가 될 수 있음. 다른 점: 목적이 위상 재구성(보코더)이고 f0 추정·고조파 모델이 필요해 인식용 피처가 아님. | 음성 향상 단일 과제, 속삭임·인식 없음. |
| 5-3 | *The importance of phase on voice quality assessment* — Maria Koutsogiannaki, Olympia Simantiraki, Gilles Degottex, Yannis Stylianou (2014) | Interspeech 2014, pp. 1653–1657 | DOI `10.21437/Interspeech.2014-391` · https://doi.org/10.21437/Interspeech.2014-391 | 적응 조화 모델에서 **RPS_k = φ_k − k·φ_1**(선형 위상 제거)을 정의하고, 고조파 인덱스 의존을 없애기 위해 **PD_k = Δ_k RPS_k = (φ_{k+1} − (k+1)φ_1) − (φ_k − kφ_1)** 를 계산. 시간 창에서 원형 평균(center of gravity)으로 **Phase Distortion Deviation(PDD)**를 정의해 글롯 펄스 불규칙성(음성질) 지표로 사용 — 경련성 발성장애 순위가 의사 순위와 상관(전체 중증도 r_S = −0.82). | **우리가 말하는 `RPS_k = φ_k − k·φ_1` / `PD` 정의의 1차 출처**. 위상 일치도 스칼라를 만들 때 이 정의를 그대로 쓴다(고조파 k 위상을 기준 고조파 1의 k배에 맞춘 뒤 이웃 고조파 차분). 다른 점: 목적은 음성질(병리) 평가이고 지속 모음 + STRAIGHT f0 기반이라, 한국어 자음·속삭임의 프레임 검증은 미검증. | 속삭임은 f0·고조파가 없어 RPS/PD가 정의부터 곤란(무성·잡음 프레임은 위상 일관성 자체가 낮다 — 이 낮음을 구분 신호로 쓸 수 있는지는 가설). 소수 화자·병리 코호트. |
| 5-4 | *Phase importance in speech processing applications* — Pejman Mowlaee, Rahim Saeidi, Yannis Stylianou (2014) | Interspeech 2014, pp. 1623–1627 (phase importance 특별세션 개요) | DOI `10.21437/Interspeech.2014-385` · https://doi.org/10.21437/Interspeech.2014-385 | 위상 표현들을 한 자리에 정리: **RPS_k(n) = θ_k(n) − kθ_1(n)** (eq. 1), group delay τ_k = θ_{k+1} − θ_k, instantaneous frequency, phase dispersion, phase distortion. 음성 향상·분리·인식·합성에서 위상 스펙트럼이 미치는 영향과 연구 진척을 개괄. | RPS 정의를 비교·검증하는 레퍼런스. 위상 특징이 진폭 특징과 **독립적인 추가 정보**를 주는지부터 확인해야 한다는 관점 — 우리도 핵심 피처가 아니라 보조 피처로만 먼저 시험한다. 다른 점: 개요 논문(새 실험 없음), 고조파 모델 표현 중심. | 특별세션 소개 논문(튜토리얼 성격), 실험 수치 없음. |

**축 5 적용 메모**
- 위상 일치도는 **프레임 품질/유성 검증용 보조 스칼라** 후보로만 둔다: 고조파 k 위상에서 `RPS_k = φ_k − k·φ_1` → 이웃 차분 `PD_k = Δ_k RPS_k` → 시간 창 원형 평균의 편차(PDD, Koutsogiannaki 2014 정의를 그대로).
- **전제 조건이 크다**: f0 추적과 고조파 피크가 필요하다(Degottex & Erro 2014; Wakabayashi 2017). 우리 `wkhush`의 8밴드 랭크 프로파일에는 f0가 없고, 속삭임은 고조파 자체가 없다. 따라서 (a) 일반 발성의 유성 프레임 검증, (b) 속삭임/잡음 구분의 보조 단서 정도로만 **가설** 단계이고, 스펙트럼 크기 특징과 독립된 정보를 주는지 페어드로 먼저 확인해야 한다(Mowlaee et al. 2014의 경고와 같은 순서).
- 새 피처는 배포 기본값이 아니라 실험 스위치(옵트인) 뒤에 두고, 추가 비용 없이 닫힌 식 몇 줄(atan2·차분·원형 평균)로 끝나야 한다.

---

## 인접 철학 문헌 — 비신경망 결정론·슬라이딩 스트림 DTW·템플릿(예시) 인식 5편 (2026-12-29 보강)

`wkhush`의 철학 — **신경망·LLM 0, 결정론적 닫힌 식, 10 ms hop 8밴드 프런트엔드, 슬라이딩 창/TTL, 템플릿(예시) DTW, 고정 메모리** — 에 가장 가까운 문헌 5편. 기존 18편과 중복 없는 새 항목이다.

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | 우리 wkhush와 닮은 점 | 우리 wkhush와 다른 점 |
|---|---|---|---|---|---|---|
| 6-1 | *Vowel-onset detection* — Dik J. Hermes (1990) | JASA, 87(2):866–873 | DOI `10.1121/1.398896` · https://doi.org/10.1121/1.398896 | **10 ms 간격**으로 2500 Hz 이하 스펙트럼 피크의 결합 강도("vowel strength")를 측정(유성은 피치 주기 길이 창)하고, 이중상(biphasic) 적응 필터(τ1=15 ms, d1=20 ms, τ2=25 ms, d2=5 ms)로 **빠른 상승 순간**을 검출. 80 ms 안에 음의 영역 없이 더 큰 최대가 있으면 기각. 청취자 인지 순간 대비 시간 정확도 **<20 ms**. | **닮은 점**: 10 ms hop·밴드 에너지 상승(onset)·고정 임계·결정론만으로 모음 개시를 찾는 초경량 프런트엔드 — `wkhush`의 10 ms hop, 8밴드 엔벨로프 상승, pre-onset/onset 검출과 같은 계보. | **다른 점**: 피치 주기 동기 스펙트럼 피크(고 f0 추정) 전제라 f0가 없는 속삭임에는 그대로 못 씀; θ-PLL·베지어 주기 곡선·랙/에코 없음; <20 ms는 우리 10 ms hop보다 거친 목표이고 네덜란드어 낭독 위주. |
| 6-2 | *Automatic blind syllable segmentation for continuous speech* — Rudi Villing, Joseph Timoney, Tomas Ward, John Costello (2004) | Irish Signals and Systems Conference 2004 (ISSC 2004), pp. 41–46 | DOI `10.1049/cp:20040515` · https://doi.org/10.1049/cp:20040515 | 70 dB 등청감 필터 → 3채널(≈1000 Hz F1, ≈3000 Hz F2, 전대역 8000 Hz) → 전파 정류 + **12 Hz 저역통과 엔벨로프 + 100 Hz 다운샘플** + 0.3 제곱 → 온셋 속도(엔벨로프 1차 차분 반파 정류)와 거친 스펙트럼 구성으로 경계 점수 계산; 100 ms 이내 더 큰 모음 점수가 작은 점수를 억제. 12문장 74음절(50 ms 허용): **93.1% 정답 / 5.6% 삽입 / 6.9% 삭제** (Mermelstein 76.1%, Howitt 78.9%). | **닮은 점**: 100 Hz(10 ms hop)·12 Hz 저역통과 엔벨로프 = 우리 10 ms hop·θ 대역 엔벨로프와 같은 설계; 학습 0, 온셋 속도 + 거친 대역 비율로 음절 경계; 100 ms 억제 창 ≈ 우리 최소 불응기. | **다른 점**: 3채널(우리 8밴드), θ-PLL/3차 베지어 주기 곡선 없음, 겹침 랙·에코 섀도 없음, MATLAB 오프라인·영어 깨끗한 낭독 12문장뿐(속삭임 없음). |
| 6-3 | *Searching and mining trillions of time series subsequences under dynamic time warping* — Thanawin Rakthanmanon, Bilson Campana, Abdullah Mueen, Gustavo Batista, Brandon Westover, Qiang Zhu, Jesin Zakaria, Eamonn Keogh (2012) | KDD 2012, pp. 262–270 (UCR Suite) | DOI `10.1145/2339530.2339576` · https://doi.org/10.1145/2339530.2339576 | z-정규화 + **하한 캐스케이드(LB_KimFL O(1) → LB_KeoghEQ → LB_KeoghEC)와 early abandoning**(ED·LB_Keogh·DTW·z-정규화까지)으로 DTW 계산의 **99.9999% 이상을 프루닝**. 대규모 오프라인 검색뿐 아니라 **실시간 스트림 모니터링·더 싼 저전력 기기**에 유용하다고 명시. | **닮은 점**: 결정론적 exact DTW + 하한/조기 포기 프루닝 = 우리 shortlist → fine DTW(그리고 LB_Keogh 하한 프루닝 백로그)와 같은 발상; 고정 자원·저전력 임베디드 지향. | **다른 점**: 일반 수치 시계열(UCR archive)의 z-정규화 유클리드/DTW, 고정 길이 서브시퀀스 질의이며 음성이 아님; 우리 48점×8밴드 랭크·Huber+setrank 비용과 무관 — 우리 비용에 하한이 성립하는지는 별도 검증 필요. |
| 6-4 | *Template-Based Continuous Speech Recognition* — Mathias De Wachter, Mike Matton, Kris Demuynck, Patrick Wambacq, Ronald Cools, Dirk Van Compernolle (2007) | IEEE Transactions on Audio, Speech, and Language Processing, 15(4):1377–1390 | DOI `10.1109/TASL.2007.894524` · https://doi.org/10.1109/TASL.2007.894524 | HMM 없이 **템플릿 매칭 + DTW**만으로 연속 음성 인식; top-down 검색 폭발을 **data-driven 후보 선택**으로 줄임; 하위단어 단위 가변성·클래스 민감 거리; Resource Management에서 HMM에 근접하고 HMM과 결합 시 WER 17% 감소. | **닮은 점**: 훈련된 음향모델 없이 예시(템플릿) 뱅크 + DTW, 저비용 후보 선택 후 정밀 DTW = Rank15/`wkhush` 템플릿 검색(해밍 shortlist → fine DTW)과 같은 철학. | **다른 점**: 대어휘 연속 음성(RM)용 복잡한 연결 탐색·하위단어 템플릿; 우리는 0.2 MB 고정·100트랙 상한의 초소형 음절/단어 템플릿 검색(한국어/영어 속삭임)이며 속삭임·저지연 스트림은 다루지 않음. |
| 6-5 | *Application of Teager Energy Operator on Linear and Mel Scales for Whispered Speech Recognition* — Branko R. Marković, Jovan Galić, Miomir Mijić (2018) | Archives of Acoustics, 43(1):3–9 | DOI `10.24425/118075` · https://doi.org/10.24425/118075 | 세르비아어 **Whi-Spe**(50단어, 10,000 토큰, 남5·여5) 속삭임 인식. DTW와 HMM 양쪽에 LFCC/MFCC + **Teager Energy Operator(TEO)** + cepstral mean subtraction(CMS); 정합(normal/normal, whisper/whisper) 최고 99.2–99.4%, 불일치(normal↔whisper) 최고 ~77%; CMS가 불일치에서 결정적, HMM이 DTW보다 대체로 우세. | **닮은 점**: 신경망 없이 **속삭임**을 DTW/템플릿과 고전 특징(TEO=값싼 비선형 에너지)으로 처리 — `wkhush`의 비신경망 속삭임 템플릿 방향과 같은 뿌리. | **다른 점**: 닫힌 50단어·화자별 녹음·세르비아어 단어 단위(연속 스트림 아님), 켑스트럴 특징+HMM; 한국어 3중 파열음·8밴드 랭크·겹침 랙/에코 없음. |

**인접 철학 5편이 주는 실무 시사**
- **프런트엔드**: 10 ms 프레임·12 Hz 저역통과 엔벨로프·온셋 속도·100 ms 억제 창(Hermes 1990; Villing et al. 2004)은 `wkhush`의 θ-PLL/최소 불응기와 같은 값대다. 새로 배울 점은 Hermes의 **이중상 적응 필터**(상승 순간 강조)와 Villing의 **온셋 속도(1차 차분 반파 정류)** 를 이미 있는 8밴드 엔벨로프에 한 줄로 얹는 정도.
- **검색**: UCR Suite(Rakthanmanon et al. 2012)의 **하한 캐스케이드 + DTW early abandoning**은 Keogh & Ratanamahatana(2005) LB_Keogh의 실전판이다. 우리도 후보별 DTW 풀 계산 전에 O(1) 하한 → 밴드 하한 → 부분 DTW 순으로 중단하는 계층을 페어드로 검증할 가치가 있다.
- **템플릿 인식**: De Wachter et al. 2007은 "HMM 없이 DTW 템플릿만으로도 대어휘 연속 음성이 HMM에 근접"을 보였고, Marković et al. 2018은 **속삭임**에서 DTW/HMM 비신경망 인식이 성립함을 보였다. 둘 다 우리 `wkhush` 방향(예시 템플릿·무학습·결정론)의 문헌 근거이지만, 소어휘·통제된 녹음 조건이라는 한계를 그대로 함께 적어야 한다.

## 우리 다음 실험 적용 제안 (4줄)

1. **음절리듬(θ-PLL)**: 8밴드 엔벨로프에 2차 공진기(예 `f0=5–8 Hz, Q≈0.8`, 2–8 Hz 클램프) 1개 + **에너지 게이트 ON일 때만 위상 오차 갱신**하는 PLL을 얹고, 최소 불응기 100 ms(θ 4–10 Hz)와 3차 베지어 `f(t)` 보간을 넣어 `normal/whisper × 1–4× × 비균일 변속` 페어드로 경계 지터·유령 음절 0건을 측정한다.
2. **베지어(궤적 지문)**: 48점 랭크 프로파일을 음절별 **제어점 4개 3차 베지어(G¹, chord-length 피팅, 버스트/폐쇄 코너에서 분할)** 로 압축 → **누적 호장(또는 SRV) 재매개변수화**로 속도 불변 지문을 만들고, k192/256 후보의 1차 프리필터/보조비용 β로 페어드 비교한다(플로시브는 2세그먼트, 평활은 버스트 전 단계에서만).
3. **대표점(100만 풀)**: 100만 돌파 전에는 합성 풀에서만 설계·검증 — `F(S)=Σ_i w_i max_j sim(i,j)` **weighted facility-location lazy greedy** + **Gonzalez farthest-first**(메트릭 공간)로 커버리지·꼬리 최악오차 보장 → **PAM SWAP / CLARA·BanditPAM식 표본 평가**로 최소오차 medoid 다듬기, 지표는 커버리지·최대오차·대표 수·페어드 인식률. 실제 prune은 1M 돌파 후.
4. **파열음(pre-onset)**: `POWER_FLOOR`로 잘리던 **첫 상승 전 구간(폐쇄+버스트+기식)** 을 별도 세그먼트로 보존해 (a) 폐쇄 길이, (b) 버스트 고역(밴드 5–7) 에너지·상승 슬로프, (c) 방출 후 20–40 ms 고역/저역 비율(틸트 대용)을 보조 피처로 추가; normal은 f0 onset(가능 시)만 보조, whisper는 f0 제외 — 3계열 혼동행렬 변화를 McNemar로.

## 가장 값싼 고효율 팁 3개 (바로 반영)

1. **에너지 게이트 PLL + 100 ms 불응기** — 위상 오차에 게이트(0/1 또는 연속 가중)를 곱하고, 게이트 닫힘(무음·폐쇄) 동안 주파수를 얼리지 말고 **위상만 동결**(자유진동 금지). 코드 2~3줄, 유령 음절·멈춤 구간 오발동을 원천 차단. (Ghitza 2011: 락 유지가 인지율의 전제; Hyafil 2015/Räsänen 2018: 100–300 ms·2–8 Hz.)
2. **pre-onset 폐쇄/버스트 창 복원** — `POWER_FLOOR` 아래 첫 상승 전 구간을 버리지 말고 **폐쇄 길이 + 방출 직후 고역(밴드 5–7) 에너지·상승 슬로프**를 2~3개 스칼라 피처로 추가. 속삭임에서 f0가 없을 때 남는 단서가 정확히 이 구간이고(속삭임 폐쇄 84 vs 59 ms, 버스트 강도/F1 cutback), 현재 Rank15가 구조적으로 버리는 정보임.
3. **LB_Keogh 포락선 하한 프루닝** — 질의당 밴드 폭 8 포락선 U/L을 한 번 계산해 k192/256 후보별 48×8 비교로 "현재 최고점 이상" 후보는 fine DTW 생략. (Keogh & Ratanamahatana 2005: 거짓 제거 0 보장, LB_Yi 대비 3.95× 프루닝. 단 우리 Huber+setrank 비용에 맞는 하한인지 페어드로 먼저 검증.)

> **정직한 한계**: 위 4축 제안은 모두 가설/설계이며 4축 제안 자체의 새 실측은 아직 없다(7차 pre-onset 실험 진행 중, 결과 없음). 인용 논문 수치는 제품 실측이 아니다. 실험 기능은 배포본에서 기본 OFF 스위치(옵트인)로만 두고, 문서 공개는 완성 후에 진행한다.

---

## 2026-12-29 실측 — `음절 t₀`(Syllable T-zero, 티제로) · 3단 물리 시그니처 v2 · 다음 확장 설계

> 위 절까지가 **문헌·제안**이고, 이 절은 **우리 실측·용어·다음 확장 설계**다(문헌 27편·BibTeX 32항목은 무변경). 원자료·전체 표는 [impulse-phase-lock-report.md](../../docs/research/dictation-impulse-phase-lock-20261229/impulse-phase-lock-report.md)와 `experiments/impulse-phase-lock/`(PR #1537, `results-impulse-phase-lock.json` schema `impulse-phase-lock-v2`).

### 용어 정립 — `음절 t₀` (Syllable T-zero, 티제로)

- **`위상`(phase)은 관찰 현상이다**: 타격음·파열음의 어택은 모든 주파수 대역이 한 위상으로 정렬돼 퍼지므로, 10 ms 프레임의 복소 스펙트럼에서 고에너지 빈 사이 인접 빈 위상차 `Δφ_k = φ[k+D]−φ[k]`가 일치한다(`IPC` = 그 phasor 평균의 크기, 0..1). 우리가 STFT에서 **관측**하는 것은 이 위상 정렬 현상이다.
- **`음절 t₀`(Syllable T-zero, 티제로)는 역추정하려는 물리적 시작 원점**(시각, ms)이다: 선형 위상 어택이면 `φ[k] ≈ φ₀ − 2π·k·t₀/N`이므로, 첫 상승음(onset) 프레임의 전대역 위상에서 공통 시작 원점 `t₀`를 되짚어 구한다(IPC phasor 평균 각도·대역 위상 기울기).
- 축 5의 위상 문헌(RPS/PD)은 이 **현상**을 닫힌 식으로 재는 선례이고, `음절 t₀`는 그 위상으로부터 구하려는 **목표 원점**이다. 아래 두 확장 설계가 모두 `음절 t₀`를 쓴다.

### 실측 — 3단 물리 시그니처 v2 (`[3]` 모음성 지속 강화, PR #1537)

`[1]` closure(온셋 20–80 ms 전 저에너지) → `[2]` IPC burst(온셋 구간 `[t0−3, t0+5]`에 `IPC ≥ 0.9`) → **`[3]` 모음성 지속**: 뒤 40–100 ms(`[t0+4, t0+10]`) 안에 `dB10 ≥ −45 dBFS`이면서 **포먼트(312–3375 Hz) / 저역(31–281 Hz) 에너지비 ≥ 1.0**인 10 ms 프레임이 하나 이상. 비율은 IPC와 같은 512/160 Hann 스펙트럼의 bin 제곱합이라 **추가 FFT 0**. 문턱(`rho = 1.0`, `any`)은 dev에서만 고정하고 test는 1회 평가.

| 대상 (test) | n | all3 구 `[3]`(단순 에너지) | **all3 v2 `[3]`(모음성)** |
|---|---:|---:|---:|
| 파열 음절 normal (고립) | 60 | 83.3% | **81.7%** |
| 파열 음절 whisper | 60 | 83.3% | **73.3%** |
| 타격 고립 — 비트(킥·스네어·하이햇) | 114 | 60.5% | **0.0%** |
| ↳ 킥 고립 | 33 | 81.8% | **0.0%** |
| 타격 고립 — 타건 | 62 | 27.4% | **16.1%** |
| 타격 고립 — 클릭 임펄스 | 61 | 0.0% | **0.0%** |
| 타격 in 믹스(0 dB) — 비트 | 547 | 24.7% | **1.8%** |
| ↳ 킥 in 믹스(0 dB) | 158 | 31.6% | **1.9%** |
| 타격 in 믹스(0 dB) — 타건 | 291 | 20.6% | **13.7%** |
| 타격 in 믹스(0 dB) — 클릭 | 296 | 25.0% | **15.5%** |

- **분리율(파열 normal : 믹스 타격) 3.3–4× → 5.3–45×** — 비트 45×·타건 6.0×·클릭 5.3×. 고립 비트 all3 60.5%→0.0%(킥 `[3]` 단독 100%→0.0%, all3 81.8%→0.0%). 구 코드·기존 실험 코드·`rank15-public-syllables-v2.bin`·`WK15OBS2`는 무변경(읽기·import만).
- **`R0` 자기상관 기각**: dev 중앙값이 52–62 Hz 감쇠 사인인 킥 꼬리 **0.648** > 모음 normal 0.513 > whisper 0.486 — 킥 꼬리가 모음보다 더 주기적이라 "유성" 기준으로는 킥을 못 가른다(포먼트/저역 에너지비는 킥 꼬리 0.000(고립)·0.053(믹스 중앙) vs 모음 2.6–7.8).
- **정직한 한계**: ① 타건·클릭의 믹스 잔여분(13.7%·15.5%)은 40–100 ms 창에 뒤따르는 **화자 모음** 때문이다. ② whisper 파열은 73.3%로 구 83.3% 대비 −10.0 pp(normal 81.7% 대비 −8.4 pp). ③ 합성·고립 클립 중심 검증(실사람 속삭임 0건)이며 A/B/C 마스크 조건은 바꾸지 않았다 — **시그니처(진단) 수준 검증**이고, 보호 마스크를 같은 모음성 기준으로 바꾼 벤치는 미측정이다. ④ 호스트 CPython 3.12 추가 연산 ~13–14 µs/프레임(기존 스펙트럼 재사용, 추가 FFT 0), 폰·ART 미측정.

### 다음 확장 설계 (미측정 · 구현 진행 중으로 표기)

1. **혼합 보호 구간 — Mixed Guard Band (`음절 t₀` 위상 잔차)** — *미측정(설계·계획 단계)*: 첫 상승음 프레임의 복소 스펙트럼에서 전대역 공통 시작 원점 `음절 t₀`를 역추정(`φ[k] ≈ φ₀ − 2π·k·t₀/N`, IPC phasor 평균 각도·대역 위상 기울기)하고, 그 `t₀` 예측 위상과의 잔차 `r_k = wrap(φ[k] + 2π·k·t₀/N − φ₀)`가 크게 벗어난 대역을 잔향·타 화자·배경 간섭이 섞인 혼합 대역으로 플래그 → 가중치 감쇠(`w_k↓`) 또는 보류(hold). 추가 FFT 0. **아직 측정값 없음.**
2. **Event-Triggered Onset FFT** — *미측정(설계·계획 단계)*: 매 10 ms(초당 100회) 전대역 FFT 대신 `closure → burst` 음절 온셋 순간(초당 3–6회)에만 정밀 전대역 FFT 1회 + `음절 t₀`/혼합 보호 구간 검사 1회 → 전대역 FFT 실행 횟수 = 감지된 음절 수, ~20–30× 연산 절감.
- `wkhush`(C++20) 옵트인 `--phase0` 구현은 **진행 중(미머지)**이며 기본 경로·기존 `--jsonl` 스키마·패리티는 불변 설계다. 위 실측은 전부 Python 호스트 벤치(PR #1537)이고 C++/WASM·기기 실측이 아니다.

### 연결 (cross-ref)

- 실측 원자료·리포트: **PR #1537**(MERGED) — [`impulse-phase-lock-report.md`](../../docs/research/dictation-impulse-phase-lock-20261229/impulse-phase-lock-report.md), `experiments/impulse-phase-lock/`(schema `impulse-phase-lock-v2`; `[3]` 구 에너지 값 병기).
- `wkhush` CLI: **PR #1507**(MERGED) · `wkhush.wasm`(wasm32-wasi, 160.8 KiB): **PR #1518**(MERGED) · `--phase0`(음절 t₀·Mixed Guard Band·Event-Triggered Onset FFT 옵트인): **진행 중**.
- 일지: [`experiments/whisper-domain/RESEARCH_JOURNAL.md`](../whisper-domain/RESEARCH_JOURNAL.md).

---

## 참고 문헌 (검증된 링크만)

1. Ghitza, O. (2011). Linking Speech Perception and Neurophysiology: Speech Decoding Guided by Cascaded Oscillators Locked to the Input Rhythm. *Frontiers in Psychology*, 2:130. https://doi.org/10.3389/fpsyg.2011.00130
2. Räsänen, O., Doyle, G., & Frank, M. C. (2018). Pre-linguistic segmentation of speech into syllable-like units. *Cognition*, 171, 130–150. https://doi.org/10.1016/j.cognition.2017.11.003
3. Hyafil, A., Fontolan, L., Kabdebon, C., Gutkin, B., & Giraud, A.-L. (2015). Speech encoding by coupled cortical theta and gamma oscillations. *eLife*, 4:e06213. https://doi.org/10.7554/eLife.06213
4. Large, E. W., & Jones, M. R. (1999). The dynamics of attending: How people track time-varying events. *Psychological Review*, 106(1), 119–159. https://doi.org/10.1037/0033-295X.106.1.119
5. Jesus, L. M. T., & Cawley, G. C. (1997). Speech coding and synthesis using parametric curves. *Eurospeech 1997*, 597–600. https://doi.org/10.21437/Eurospeech.1997-218
6. Gubian, M., Torreira, F., & Boves, L. (2015). Using Functional Data Analysis for investigating multidimensional dynamic phonetic contrasts. *Journal of Phonetics*, 49, 16–40. https://doi.org/10.1016/j.wocn.2014.10.001
7. Keogh, E., & Ratanamahatana, C. A. (2005). Exact indexing of dynamic time warping. *Knowledge and Information Systems*, 7(3), 358–386. https://doi.org/10.1007/s10115-004-0154-9
8. Srivastava, A., Klassen, E., Joshi, S. H., & Jermyn, I. H. (2011). Shape Analysis of Elastic Curves in Euclidean Spaces. *IEEE TPAMI*, 33(7), 1415–1428. https://doi.org/10.1109/TPAMI.2010.184
9. Alt, H., & Godau, M. (1995). Computing the Fréchet Distance Between Two Polygonal Curves. *International Journal of Computational Geometry & Applications*, 5(1–2), 75–91. https://doi.org/10.1142/S0218195995000064
10. Nemhauser, G. L., Wolsey, L. A., & Fisher, M. L. (1978). An analysis of approximations for maximizing submodular set functions—I. *Mathematical Programming*, 14(1), 265–294. https://doi.org/10.1007/BF01588971
11. Kaufman, L., & Rousseeuw, P. J. (1987). Clustering by means of medoids. In *Statistical Data Analysis Based on the L1 Norm*, 405–416. https://wis.kuleuven.be/stat/robust/papers/publications-1987/kaufmanrousseeuw-clusteringbymedoids-l1norm-1987.pdf
12. Kaufman, L., & Rousseeuw, P. J. (1990). Clustering Large Applications (Program CLARA). In *Finding Groups in Data*, Wiley, 126–163. https://doi.org/10.1002/9780470316801.ch3
13. Gonzalez, T. F. (1985). Clustering to minimize the maximum intercluster distance. *Theoretical Computer Science*, 38, 293–306. https://doi.org/10.1016/0304-3975(85)90224-5
14. Tiwari, M., Zhang, M. J., Mayclin, J., Thrun, S., Piech, C., & Shomorony, I. (2020). BanditPAM: Almost Linear Time k-Medoids Clustering via Multi-Armed Bandits. *NeurIPS 33*, 10211–10222. https://proceedings.neurips.cc/paper_files/paper/2020/hash/73b817090081cef1bca77232f4532c5d-Abstract.html (arXiv:2006.06856)
15. Cho, T., & Ladefoged, P. (1999). Variation and universals in VOT: evidence from 18 languages. *Journal of Phonetics*, 27(2), 207–229. https://doi.org/10.1006/jpho.1999.0094
16. Cho, T., Jun, S.-A., & Ladefoged, P. (2002). Acoustic and aerodynamic correlates of Korean stops and fricatives. *Journal of Phonetics*, 30(2), 193–228. https://doi.org/10.1006/jpho.2001.0153
17. Lee, H., Politzer-Ahles, S., & Jongman, A. (2013). Speakers of tonal and non-tonal Korean dialects use different cue weightings in the perception of the three-way laryngeal stop contrast. *Journal of Phonetics*, 41(2), 117–132. https://doi.org/10.1016/j.wocn.2012.12.002
18. Tartter, V. C. (1989). What's in a whisper? *JASA*, 86(5), 1678–1683. https://doi.org/10.1121/1.398598
19. Meynadier, Y., & Gaydina, Y. (2013). Aerodynamic and durational cues of phonological voicing in whisper. *Interspeech 2013*, 335–339. https://doi.org/10.21437/Interspeech.2013-95

**보조 문헌 (18편에 포함하지 않음)**

20. Higashikawa, M., Green, J. R., Moore, C. A., & Minifie, F. D. (2003). Lip Kinematics for /p/ and /b/ Production during Whispered and Voiced Speech. *Folia Phoniatrica et Logopaedica*, 55(1), 17–27. https://doi.org/10.1159/000068059
21. Schneider, P. J. (1990). An Algorithm for Automatically Fitting Digitized Curves. *Graphics Gems*, 612–626. https://dl.acm.org/doi/10.5555/90767.90941
22. Ghitza, O. (2013). The theta-syllable: a unit of speech information defined by cortical function. *Frontiers in Psychology*, 4:138. https://doi.org/10.3389/fpsyg.2013.00138
23. Tiwari, M. et al. (2023). BanditPAM++: Faster k-medoids Clustering. *NeurIPS 2023*. https://arxiv.org/abs/2310.18844


**2026-12-29 보강 — 위상 일치도 검증 (RPS/PD) 4편**

24. Degottex, G., & Erro, D. (2014). A uniform phase representation for the harmonic model in speech synthesis applications. *EURASIP Journal on Audio, Speech, and Music Processing*, 2014(1):38. https://doi.org/10.1186/s13636-014-0038-1
25. Wakabayashi, Y., Fukumori, T., Nakayama, M., Nishiura, T., & Yamashita, Y. (2017). Phase reconstruction method based on time-frequency domain harmonic structure for speech enhancement. *ICASSP 2017*, 5560–5564. https://doi.org/10.1109/ICASSP.2017.7953220
26. Koutsogiannaki, M., Simantiraki, O., Degottex, G., & Stylianou, Y. (2014). The importance of phase on voice quality assessment. *Interspeech 2014*, 1653–1657. https://doi.org/10.21437/Interspeech.2014-391
27. Mowlaee, P., Saeidi, R., & Stylianou, Y. (2014). Phase importance in speech processing applications. *Interspeech 2014*, 1623–1627. https://doi.org/10.21437/Interspeech.2014-385

**2026-12-29 보강 — 인접 철학 문헌 5편**

28. Hermes, D. J. (1990). Vowel-onset detection. *JASA*, 87(2), 866–873. https://doi.org/10.1121/1.398896
29. Villing, R., Timoney, J., Ward, T., & Costello, J. (2004). Automatic blind syllable segmentation for continuous speech. *Irish Signals and Systems Conference 2004 (ISSC 2004)*, 41–46. https://doi.org/10.1049/cp:20040515
30. Rakthanmanon, T., Campana, B., Mueen, A., Batista, G., Westover, B., Zhu, Q., Zakaria, J., & Keogh, E. (2012). Searching and mining trillions of time series subsequences under dynamic time warping. *KDD 2012*, 262–270. https://doi.org/10.1145/2339530.2339576
31. De Wachter, M., Matton, M., Demuynck, K., Wambacq, P., Cools, R., & Van Compernolle, D. (2007). Template-based continuous speech recognition. *IEEE Transactions on Audio, Speech, and Language Processing*, 15(4), 1377–1390. https://doi.org/10.1109/TASL.2007.894524
32. Marković, B. R., Galić, J., & Mijić, M. (2018). Application of Teager Energy Operator on linear and mel scales for whispered speech recognition. *Archives of Acoustics*, 43(1), 3–9. https://doi.org/10.24425/118075

---

## BibTeX (19 + 보조 4 + 보강 9 = 32 항목)

```bibtex
@article{ghitza2011linking,
  author  = {Ghitza, Oded},
  title   = {Linking Speech Perception and Neurophysiology: Speech Decoding Guided by Cascaded Oscillators Locked to the Input Rhythm},
  journal = {Frontiers in Psychology},
  year    = {2011},
  volume  = {2},
  pages   = {130},
  doi     = {10.3389/fpsyg.2011.00130},
  url     = {https://www.frontiersin.org/journals/psychology/articles/10.3389/fpsyg.2011.00130/full}
}

@article{rasanen2018prelinguistic,
  author  = {R{\"a}s{\"a}nen, Okko and Doyle, Gabriel and Frank, Michael C.},
  title   = {Pre-linguistic segmentation of speech into syllable-like units},
  journal = {Cognition},
  year    = {2018},
  volume  = {171},
  pages   = {130--150},
  doi     = {10.1016/j.cognition.2017.11.003},
  url     = {https://doi.org/10.1016/j.cognition.2017.11.003}
}

@article{hyafil2015speech,
  author  = {Hyafil, Alexandre and Fontolan, Lorenzo and Kabdebon, Claire and Gutkin, Boris and Giraud, Anne-Lise},
  title   = {Speech encoding by coupled cortical theta and gamma oscillations},
  journal = {eLife},
  year    = {2015},
  volume  = {4},
  pages   = {e06213},
  doi     = {10.7554/eLife.06213},
  url     = {https://elifesciences.org/articles/06213}
}

@article{large1999dynamics,
  author  = {Large, Edward W. and Jones, Mari Riess},
  title   = {The dynamics of attending: How people track time-varying events},
  journal = {Psychological Review},
  year    = {1999},
  volume  = {106},
  number  = {1},
  pages   = {119--159},
  doi     = {10.1037/0033-295X.106.1.119},
  url     = {https://doi.org/10.1037/0033-295X.106.1.119}
}

@inproceedings{jesus1997speech,
  author    = {Jesus, Lu{\'i}s M. T. and Cawley, Gavin C.},
  title     = {Speech coding and synthesis using parametric curves},
  booktitle = {Proceedings of Eurospeech 1997},
  year      = {1997},
  pages     = {597--600},
  doi       = {10.21437/Eurospeech.1997-218},
  url       = {https://doi.org/10.21437/eurospeech.1997-218}
}

@article{gubian2015using,
  author  = {Gubian, Michele and Torreira, Francisco and Boves, Lou},
  title   = {Using Functional Data Analysis for investigating multidimensional dynamic phonetic contrasts},
  journal = {Journal of Phonetics},
  year    = {2015},
  volume  = {49},
  pages   = {16--40},
  doi     = {10.1016/j.wocn.2014.10.001},
  url     = {https://doi.org/10.1016/j.wocn.2014.10.001}
}

@article{keogh2005exact,
  author  = {Keogh, Eamonn and Ratanamahatana, Chotirat Ann},
  title   = {Exact indexing of dynamic time warping},
  journal = {Knowledge and Information Systems},
  year    = {2005},
  volume  = {7},
  number  = {3},
  pages   = {358--386},
  doi     = {10.1007/s10115-004-0154-9},
  url     = {https://doi.org/10.1007/s10115-004-0154-9}
}

@article{srivastava2011shape,
  author  = {Srivastava, Anuj and Klassen, Eric and Joshi, Shantanu H. and Jermyn, Ian H.},
  title   = {Shape Analysis of Elastic Curves in Euclidean Spaces},
  journal = {IEEE Transactions on Pattern Analysis and Machine Intelligence},
  year    = {2011},
  volume  = {33},
  number  = {7},
  pages   = {1415--1428},
  doi     = {10.1109/TPAMI.2010.184},
  url     = {https://doi.org/10.1109/TPAMI.2010.184}
}

@article{alt1995computing,
  author  = {Alt, Helmut and Godau, Michael},
  title   = {Computing the {Fr{\'e}chet} Distance Between Two Polygonal Curves},
  journal = {International Journal of Computational Geometry \& Applications},
  year    = {1995},
  volume  = {5},
  number  = {1--2},
  pages   = {75--91},
  doi     = {10.1142/S0218195995000064},
  url     = {https://doi.org/10.1142/S0218195995000064}
}

@article{nemhauser1978analysis,
  author  = {Nemhauser, G. L. and Wolsey, L. A. and Fisher, M. L.},
  title   = {An analysis of approximations for maximizing submodular set functions---{I}},
  journal = {Mathematical Programming},
  year    = {1978},
  volume  = {14},
  number  = {1},
  pages   = {265--294},
  doi     = {10.1007/BF01588971},
  url     = {https://doi.org/10.1007/BF01588971}
}

@incollection{kaufman1987clustering,
  author    = {Kaufman, Leonard and Rousseeuw, Peter J.},
  title     = {Clustering by means of medoids},
  booktitle = {Statistical Data Analysis Based on the L1 Norm},
  year      = {1987},
  pages     = {405--416},
  url       = {https://wis.kuleuven.be/stat/robust/papers/publications-1987/kaufmanrousseeuw-clusteringbymedoids-l1norm-1987.pdf}
}

@incollection{kaufman1990clara,
  author    = {Kaufman, Leonard and Rousseeuw, Peter J.},
  title     = {Clustering Large Applications (Program {CLARA})},
  booktitle = {Finding Groups in Data: An Introduction to Cluster Analysis},
  publisher = {Wiley},
  year      = {1990},
  chapter   = {3},
  pages     = {126--163},
  doi       = {10.1002/9780470316801.ch3},
  url       = {https://doi.org/10.1002/9780470316801.ch3}
}

@article{gonzalez1985clustering,
  author  = {Gonzalez, Teofilo F.},
  title   = {Clustering to minimize the maximum intercluster distance},
  journal = {Theoretical Computer Science},
  year    = {1985},
  volume  = {38},
  pages   = {293--306},
  doi     = {10.1016/0304-3975(85)90224-5},
  url     = {https://doi.org/10.1016/0304-3975(85)90224-5}
}

@inproceedings{tiwari2020banditpam,
  author    = {Tiwari, Mo and Zhang, Martin J. and Mayclin, James and Thrun, Sebastian and Piech, Chris and Shomorony, Ilan},
  title     = {{BanditPAM}: Almost Linear Time k-Medoids Clustering via Multi-Armed Bandits},
  booktitle = {Advances in Neural Information Processing Systems 33 (NeurIPS 2020)},
  year      = {2020},
  pages     = {10211--10222},
  url       = {https://proceedings.neurips.cc/paper_files/paper/2020/hash/73b817090081cef1bca77232f4532c5d-Abstract.html}
}

@article{cho1999variation,
  author  = {Cho, Taehong and Ladefoged, Peter},
  title   = {Variation and universals in {VOT}: evidence from 18 languages},
  journal = {Journal of Phonetics},
  year    = {1999},
  volume  = {27},
  number  = {2},
  pages   = {207--229},
  doi     = {10.1006/jpho.1999.0094},
  url     = {https://doi.org/10.1006/jpho.1999.0094}
}

@article{cho2002acoustic,
  author  = {Cho, Taehong and Jun, Sun-Ah and Ladefoged, Peter},
  title   = {Acoustic and aerodynamic correlates of {Korean} stops and fricatives},
  journal = {Journal of Phonetics},
  year    = {2002},
  volume  = {30},
  number  = {2},
  pages   = {193--228},
  doi     = {10.1006/jpho.2001.0153},
  url     = {https://doi.org/10.1006/jpho.2001.0153}
}

@article{lee2013speakers,
  author  = {Lee, Hyunjung and Politzer-Ahles, Stephen and Jongman, Allard},
  title   = {Speakers of tonal and non-tonal {Korean} dialects use different cue weightings in the perception of the three-way laryngeal stop contrast},
  journal = {Journal of Phonetics},
  year    = {2013},
  volume  = {41},
  number  = {2},
  pages   = {117--132},
  doi     = {10.1016/j.wocn.2012.12.002},
  url     = {https://doi.org/10.1016/j.wocn.2012.12.002}
}

@article{tartter1989whats,
  author  = {Tartter, Vivien C.},
  title   = {What's in a whisper?},
  journal = {The Journal of the Acoustical Society of America},
  year    = {1989},
  volume  = {86},
  number  = {5},
  pages   = {1678--1683},
  doi     = {10.1121/1.398598},
  url     = {https://doi.org/10.1121/1.398598}
}

@inproceedings{meynadier2013aerodynamic,
  author    = {Meynadier, Yohann and Gaydina, Yulia},
  title     = {Aerodynamic and durational cues of phonological voicing in whisper},
  booktitle = {Proceedings of Interspeech 2013},
  year      = {2013},
  pages     = {335--339},
  doi       = {10.21437/Interspeech.2013-95},
  url       = {https://doi.org/10.21437/interspeech.2013-95}
}

% ---- supplementary (not counted among the 18) ----

@article{higashikawa2003lip,
  author  = {Higashikawa, Masahiko and Green, Jordan R. and Moore, Christopher A. and Minifie, Fred D.},
  title   = {Lip Kinematics for /p/ and /b/ Production during Whispered and Voiced Speech},
  journal = {Folia Phoniatrica et Logopaedica},
  year    = {2003},
  volume  = {55},
  number  = {1},
  pages   = {17--27},
  doi     = {10.1159/000068059},
  url     = {https://doi.org/10.1159/000068059}
}

@incollection{schneider1990algorithm,
  author    = {Schneider, Philip J.},
  title     = {An Algorithm for Automatically Fitting Digitized Curves},
  booktitle = {Graphics Gems},
  publisher = {Academic Press},
  year      = {1990},
  pages     = {612--626},
  url       = {https://dl.acm.org/doi/10.5555/90767.90941}
}

@article{ghitza2013theta,
  author  = {Ghitza, Oded},
  title   = {The theta-syllable: a unit of speech information defined by cortical function},
  journal = {Frontiers in Psychology},
  year    = {2013},
  volume  = {4},
  pages   = {138},
  doi     = {10.3389/fpsyg.2013.00138},
  url     = {https://doi.org/10.3389/fpsyg.2013.00138}
}

@inproceedings{tiwari2023banditpampp,
  author    = {Tiwari, Mo and others},
  title     = {{BanditPAM++}: Faster k-medoids Clustering},
  booktitle = {Advances in Neural Information Processing Systems 36 (NeurIPS 2023)},
  year      = {2023},
  url       = {https://arxiv.org/abs/2310.18844}
}

% ---- 2026-12-29 supplement: phase consistency (RPS/PD), 4 entries ----

@article{degottex2014uniform,
  author  = {Degottex, Gilles and Erro, Daniel},
  title   = {A uniform phase representation for the harmonic model in speech synthesis applications},
  journal = {EURASIP Journal on Audio, Speech, and Music Processing},
  year    = {2014},
  volume  = {2014},
  number  = {1},
  pages   = {38},
  doi     = {10.1186/s13636-014-0038-1},
  url     = {https://doi.org/10.1186/s13636-014-0038-1}
}

@inproceedings{wakabayashi2017phase,
  author    = {Wakabayashi, Yukoh and Fukumori, Takahiro and Nakayama, Masato and Nishiura, Takanobu and Yamashita, Yoichi},
  title     = {Phase reconstruction method based on time-frequency domain harmonic structure for speech enhancement},
  booktitle = {2017 IEEE International Conference on Acoustics, Speech and Signal Processing (ICASSP)},
  year      = {2017},
  pages     = {5560--5564},
  doi       = {10.1109/ICASSP.2017.7953220},
  url       = {https://doi.org/10.1109/ICASSP.2017.7953220}
}

@inproceedings{koutsogiannaki2014importance,
  author    = {Koutsogiannaki, Maria and Simantiraki, Olympia and Degottex, Gilles and Stylianou, Yannis},
  title     = {The importance of phase on voice quality assessment},
  booktitle = {Proceedings of Interspeech 2014},
  year      = {2014},
  pages     = {1653--1657},
  doi       = {10.21437/Interspeech.2014-391},
  url       = {https://doi.org/10.21437/Interspeech.2014-391}
}

@inproceedings{mowlaee2014phase,
  author    = {Mowlaee, Pejman and Saeidi, Rahim and Stylianou, Yannis},
  title     = {Phase importance in speech processing applications},
  booktitle = {Proceedings of Interspeech 2014},
  year      = {2014},
  pages     = {1623--1627},
  doi       = {10.21437/Interspeech.2014-385},
  url       = {https://doi.org/10.21437/Interspeech.2014-385}
}

% ---- 2026-12-29 supplement: adjacent-philosophy papers, 5 entries ----

@article{hermes1990vowel,
  author  = {Hermes, Dik J.},
  title   = {Vowel-onset detection},
  journal = {The Journal of the Acoustical Society of America},
  year    = {1990},
  volume  = {87},
  number  = {2},
  pages   = {866--873},
  doi     = {10.1121/1.398896},
  url     = {https://doi.org/10.1121/1.398896}
}

@inproceedings{villing2004automatic,
  author    = {Villing, Rudi and Timoney, Joseph and Ward, Tomas and Costello, John},
  title     = {Automatic blind syllable segmentation for continuous speech},
  booktitle = {Irish Signals and Systems Conference 2004 (ISSC 2004)},
  year      = {2004},
  pages     = {41--46},
  doi       = {10.1049/cp:20040515},
  url       = {https://doi.org/10.1049/cp:20040515}
}

@inproceedings{rakthanmanon2012searching,
  author    = {Rakthanmanon, Thanawin and Campana, Bilson and Mueen, Abdullah and Batista, Gustavo and Westover, Brandon and Zhu, Qiang and Zakaria, Jesin and Keogh, Eamonn},
  title     = {Searching and mining trillions of time series subsequences under dynamic time warping},
  booktitle = {Proceedings of the 18th ACM SIGKDD International Conference on Knowledge Discovery and Data Mining (KDD 2012)},
  year      = {2012},
  pages     = {262--270},
  doi       = {10.1145/2339530.2339576},
  url       = {https://doi.org/10.1145/2339530.2339576}
}

@article{dewachter2007template,
  author  = {De Wachter, Mathias and Matton, Mike and Demuynck, Kris and Wambacq, Patrick and Cools, Ronald and Van Compernolle, Dirk},
  title   = {Template-Based Continuous Speech Recognition},
  journal = {IEEE Transactions on Audio, Speech, and Language Processing},
  year    = {2007},
  volume  = {15},
  number  = {4},
  pages   = {1377--1390},
  doi     = {10.1109/TASL.2007.894524},
  url     = {https://doi.org/10.1109/TASL.2007.894524}
}

@article{markovic2018application,
  author  = {Markovi{\'c}, Branko R. and Gali{\'c}, Jovan and Miji{\'c}, Miomir},
  title   = {Application of Teager Energy Operator on Linear and Mel Scales for Whispered Speech Recognition},
  journal = {Archives of Acoustics},
  year    = {2018},
  volume  = {43},
  number  = {1},
  pages   = {3--9},
  doi     = {10.24425/118075},
  url     = {https://doi.org/10.24425/118075}
}

```
