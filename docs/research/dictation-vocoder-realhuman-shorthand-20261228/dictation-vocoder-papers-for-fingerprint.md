# 🎙️ 보코더·발성합성 → 속삭임·음절·화자 지문탐지 미니 서베이 (검증 논문 9편)

> **English summary.** Survey of vocoder and speech-synthesis papers that may help whisper, syllable and speaker detection; the suggestions are unmeasured on our data. The checking scripts are local and not published.

작성: 2026-12-28 KST
대상: 속삭속기 **`Rank15` + `F3(C_onset01)` + `θ-PLL`** (LLM 0, 초경량 온디바이스 경로)
질문: **"발성합성/보코더(TTS/Vocoder) 논문의 고전·실용 기법 중, 속삭임(whisper)·음절·화자 지문 탐지에 바로 쓸 수 있는 게 있나?"**

> **검증 방식 (정직 규칙)**
> - 모든 논문은 Crossref API(`api.crossref.org/works/{DOI}`)로 제목·저자·연도·권/호·페이지를 대조하고, 초록·내용은 **OpenAlex 초록 / ISCA Archive 원문 페이지 / MDPI 전문 / UvA 원문 PDF(Boersma 1993, 1쪽 직접 확인) / 색인된 출판사 초록**으로 확인했다. 기억으로 DOI·연도를 채운 항목은 **0건**이다(확인일 2026-12-28).
> - 본문 표 **9편(축당 3편) + 표 외 보조 문헌**은 전부 DOI 또는 공식 원문 URL이 확인됐다.
> - `WORLD` 소스의 F0=0 동작(CheapTrick 500 Hz 대체, D4C aperiodicity=1.0)은 **GitHub `mmorise/World` 소스 코드**에서 직접 확인했다(아래 1-1·3-2 주의).
> - 수록한 "적용 포인트"는 **우리 시스템에 아직 미측정인 제안**이며, 논문이 우리 데이터에서 검증됐다는 뜻이 아니다. 우리 데이터는 전부 eSpeak 합성(`ko`/`ko+whisper`)이고 **사람 속삭임 0건**이다.

---

## 0. 먼저 우리 시스템 3줄 복습 (적용 지점 고정)

| 요소 | 지금 하는 일 | 보코더 논문이 메울 수 있는 빈 곳 |
|---|---|---|
| **Rank15** | 16 kHz, hop 160(10 ms)·512-sample Hann(32 ms 창)마다 8밴드(70–11197 Hz) 에너지 → 상위 5밴드 순위 15비트 코드 → **48점 × 8밴드 CMVN 랭크 프로파일**, DTW(Huber(1)+0.5·setrank). | **순서(order)만 남기고 크기·기울기·포락선 모양을 버림.** 연속 스펙트럴 엔벨로프(켑스트럼)가 정확히 그 손실분. |
| **F3 `C_onset01`** | 패딩 제거 후 **첫 2프레임(0–32 ms)**의 3 스칼라(`hb47`, `centroid_khz`, `tilt_db_oct`)를 모드별 z-L1로 표준화 → DTW 밖 `+β_z·z` 보조비용. gen2(독립실현) equiv 75.05→82.00(β128, +6.95pp, p=3.9e-166). | F3는 **초성 특화 + 첫 32 ms만** 봄. **토큰 전체(48프레임)의 스펙트럴 형태**·**모드(일반/속삭임/잡음) 판별**은 비어 있음. |
| **θ-PLL** | 에너지 게이트(2.5 s 최소 플로어 + 히스테리시스 + 80 ms 행오버) θ 위상동기 2–8 Hz, 3차 베지어 주기곡선, **2.54 µs/프레임**. `zcr≥0.03 && hf_ratio≥0.014` 바람 가드. | 이미 **활성 프레임 게이트**와 **잡음 가드**가 있어, 새 프레임 피처의 계산 범위를 공짜로 좁힐 수 있음. |

---

## 1. 한눈에 보는 3축 지도

| 축 | 우리 아이디어 | 대표 논문(검증됨) | 우리에게 주는 한 줄 |
|---|---|---|---|
| 1 | **소스–필터 분리 / WORLD / STRAIGHT** | Morise et al. 2016 (WORLD); Kawahara et al. 1999 (STRAIGHT); Morise 2015 (CheapTrick) | 속삭임에서 F0는 사라지지만 **성도 포락선(스펙트럴 엔벨로프)** 은 남는다. 단 WORLD/STRAIGHT/CheapTrick은 **F0-적응** 구조라 속삭임에서는 F0-의존 단계가 무력화(소스로 확인) → "F0 없는 포락선 경로(고정 창 + 켑스트럴 평활)"만 가져온다. |
| 2 | **저차 켑스트럼 / LPC / MCEP** | Oppenheim & Schafer 1968; Atal & Hanauer 1971; Fukada et al. 1992 | 켑스트럼·LPC·멜-켑스트럼은 **합성기가 목소리를 압축할 때 쓰는 숫자 몇 개** = Rank15의 순위 코드가 버리는 연속 스펙트럴 형태를 담는 초경량 보조 지문. 8밴드 에너지에서 DCT 한 번이면 거의 공짜. |
| 3 | **HNR / 비주기성 / 성문 여진 → modal vs whisper vs noise** | Yumoto et al. 1982; Morise 2016 (D4C); Phapatanaburi et al. 2022 | "잡음이 하모닉을 대체하는 정도"가 modal↔whisper↔noise의 정통 축이지만, **정통 HNR·D4C는 F0/피치주기를 전제** → 속삭임에서는 자기상관 최대피크 `r′max` 와 **LPC 잔차 플랫니스(F0-독립)** 로 대체. |

---

## 2. 축 1 — 소스–필터 분리 / WORLD / STRAIGHT (F0 vs 스펙트럴 엔벨로프 vs 비주기성)

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | Rank15 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 1-1 | *WORLD: A Vocoder-Based High-Quality Speech Synthesis System for Real-Time Applications* — Masanori Morise, Fumiya Yokomori, Kenji Ozawa (2016) | IEICE Trans. Inf. Syst., E99-D(7):1877–1884 | DOI `10.1587/transinf.2015EDP7457` · https://doi.org/10.1587/transinf.2015edp7457 · README https://github.com/mmorise/World | 보코더 기반 실시간 음성합성 시스템. **분석 3종(F0·스펙트럴 엔벨로프·비주기성 — 공식 README) + 합성 1종**. 자음 포함 자연음 대비 품질·처리속도를 비교, **기존 시스템보다 10배 이상 빠르고 RTF가 실시간 처리에 충분**(초록). | 프레임별 **F0 / 성도 필터(스펙트럴 엔벨로프) / 비주기성** 3분해가 "속삭임에서 F0만 사라지고 성도 포락선은 남는다"는 축의 표준 구현체. Rank15 8밴드 순위 옆에 **연속 스펙트럴 엔벨로프**를 저차원 보조로 얹는 근거. | CheapTrick/D4C는 F0 입력이 필요. **소스 확인**: `cheaptrick.cpp`는 `f0 ≤ f0_floor(71 Hz)`면 `kDefaultF0=500 Hz`로 대체하고, `d4c.cpp`는 `f0==0` 프레임을 건너뛰어 aperiodicity를 초기값(≈1.0, 완전 비주기)으로 둠 → 속삭임에 그대로 넣으면 F0-의존 부분이 무력화. WORLD 전체(FFT 다수·Dio/Harvest)는 Rank15보다 훨씬 무거움. |
| 1-2 | *Restructuring speech representations using a pitch-adaptive time–frequency smoothing and an instantaneous-frequency-based F0 extraction: Possible role of a repetitive structure in sounds* — Hideki Kawahara, Ikuyo Masuda-Katsuse, Alain de Cheveigné (1999) | Speech Communication, 27(3–4):187–207 | DOI `10.1016/S0167-6393(98)00085-5` · https://doi.org/10.1016/s0167-6393(98)00085-5 | **피치 적응형 시간-주파수 평활 + 시간-주파수 영역 표면 재구성**으로 주기 구조 간섭을 거의 제거한 스펙트럴 엔벨로프. **순간주파수 기반 F0 추출**, group delay 조작 기반 여기원 설계. 피치·성도길이·발화속도 **600% 이상 조작**에도 고품질 유지(초록). | "주기 미세구조를 지우고 남는 매끄러운 시간-주파수 표면 = 성도 필터"라는 발상 그 자체. 속삭임은 애초에 주기 미세구조가 없으므로 **고정 창 + 켑스트럴 평활**만으로 같은 표면을 얻자는 근거. group delay 기반 여기 분리는 비주기성 채널의 원형. | **F0-적응형이라 F0 추적이 틀리면 포락선이 무너짐** — 후속 Kawahara et al. 2005(Interspeech 2005, 537–540, DOI `10.21437/interspeech.2005-335`)이 "envelope extractor depends critically on accurate tracking of the fundamental frequency"라고 명시. 속삭임(F0 소실)에서는 적응 자체가 불가 → 고정 창 대체가 필요하며, 그 경우 STRAIGHT의 "600% 조작 품질" 주장은 적용 밖. |
| 1-3 | *CheapTrick, a spectral envelope estimator for high-quality speech synthesis* — Masanori Morise (2015) | Speech Communication, 67:1–7 | DOI `10.1016/j.specom.2014.09.003` · https://doi.org/10.1016/j.specom.2014.09.003 | 고품질 합성을 위한 **스펙트럴 엔벨로프 추정** 알고리즘. **F0-적응 창(window) → 파워스펙트럼 평활 → 켑스트럴 영역(quefrency)에서의 스펙트럴 복원(recovery)** 3단계. 객관·주관 평가에서 **시간적으로 안정된(temporally stable) 포락선**과 타 알고리즘보다 높은 합성 품질(초록). | 성도 포락선을 안정화하는 정확한 레시피("F0-적응 창 → 평활 → 켑스트럴 복원"). 우리 8밴드 로그에너지 → 저차 켑스트럼(평활 포락선) 보조 피처의 이론적 근거. | F0 의존. **소스 확인**: `current_f0 = f0[i] <= f0_floor ? world::kDefaultF0(500 Hz) : f0[i]` → 속삭임에서는 F0-적응 창이 사실상 **고정 500 Hz 창**으로 퇴화. 시간 안정성 이점은 유성음 기준 검증이라 속삭임에서 재검증 필요. |

**축 1 적용 메모**
- 속삭임에서 살아남는 것은 **성도 포락선(스펙트럴 엔벨로프)** 과 **비주기(노이즈) 성분**이고, F0·유성/무성 비트·피치 주기는 사라진다(우리 5차 실측: eSpeak `ko+whisper` F0 검출 0/52 프레임).
- WORLD/STRAIGHT/CheapTrick은 모두 **"F0를 먼저 추정해 그 위에 적응"하는 2단 구조**라, 속삭임에서 F0 추정 실패가 포락선 전체를 오염시킨다(소스로 확인). 따라서 이들을 그대로 이식하지 말고 **"F0 없는 경로"(고정 창 + 켑스트럴 평활)** 만 가져온다.
- 그 결과 축 1의 실질 산출물은 **연속 스펙트럴 포락선(저차 켑스트럼)** 이며, 축 2(켑스트럼/멜-켑스트럼)와 같은 물건이다. → 구현은 축 2의 "밴드-켑스트럼" 하나로 합친다.

---

## 3. 축 2 — 저차 켑스트럼 / LPC / MCEP (고정밀·초경량 보조 지문)

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | Rank15 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 2-1 | *Homomorphic analysis of speech* — Alan V. Oppenheim, Ronald W. Schafer (1968) | IEEE Trans. Audio Electroacoust., 16(2):221–226 | DOI `10.1109/TAU.1968.1161965` · https://doi.org/10.1109/tau.1968.1161965 | **homomorphic systems**(일반화된 중첩 원리)로 **합성곱(convolution)된 신호의 분해(deconvolution)** 를 다룸 → 음성의 여기원과 성도 필터를 로그 스펙트럼(켑스트럼)에서 합이 아닌 분리로 나눔. | 켑스트럼의 **저역 quefrency 계수 = 성도 포락선**, 고역 quefrency 피크 = 피치. 속삭임에서는 고역 피크가 사라지고 **저역 계수만 남는다** → "저차 켑스트럼"만 보조 지문으로 쓰는 정당성. | 1968년 개념·수학 논문(합성곱 분해)이라 **MFCC/멜 스케일·속삭임 검증은 없음**. 잡음 여기(속삭임)에서는 로그 스펙트럼 평활(liftering) 없이 고역 켑스트럼이 잡음으로 채워짐. |
| 2-2 | *Speech Analysis and Synthesis by Linear Prediction of the Speech Wave* — Bishnu S. Atal, Suzanne L. Hanauer (1971) | JASA, 50(2B):637–655 | DOI `10.1121/1.1912679` · https://doi.org/10.1121/1.1912679 | 10 kHz 샘플, **직전 12 샘플로 현재 샘플을 예측하는 12차 선형예측(LPC)**. **12 predictor + 피치주기 + 유성/무성 비트 + RMS = 15 파라미터**. 합성은 준주기 펄스 또는 **백색잡음**으로 여기되는 재귀 필터; 포먼스·대역폭·스펙트럴 엔벨로프·자기상관도 논의(초록). | 12개 LPC 계수 = **성도의 all-pole 전달함수**(초경량 포락선 지문). 속삭임에서는 여기가 백색잡음이므로 **필터 계수는 유효**하고 유성/무성 비트·피치만 무효. LPC 역필터 후 **잔차의 성질(펄스열 vs 잡음)** 이 모드 구분의 핵심(→ 축 3). | all-pole이라 비음·영점을 못 표현. 자기상관 안정성을 위해 에너지 게이트·대각 로딩 필요. 프레임당 12 float는 그대로 쓰기엔 커서 LSF/켑스트럼으로 압축해야 함. |
| 2-3 | *An adaptive algorithm for mel-cepstral analysis of speech* — Toshiaki Fukada, Keiichi Tokuda, Takao Kobayashi, Satoshi Imai (1992) | ICASSP 1992, 1:137–140 | DOI `10.1109/ICASSP.1992.225953` · https://doi.org/10.1109/icassp.1992.225953 | **멜-켑스트럴(MCEP) 분석 + 적응 알고리즘**. UELS(비편향 로그 스펙트럼 추정) 기준을 멜-켑스트럴 모델에 적용; **수렴 보장 반복 알고리즘**, 순간 기울기 추정으로 적응 알고리즘 유도; 지수전달함수 **IIR 적응 필터(안정성 보장)**; 고립단어 인식 실험(초록). | 멜 축 켑스트럼 = 저주파 고해상도·고주파 저해상도 → **8밴드 순위 코드가 버리는 스펙트럼 형태**를 저차원(예: 12차)으로 담는 초경량 보조 지문. 재귀(적응) 형태는 프레임당 O(차수) 갱신. | 적응형 IIR 유도·구현이 복잡하고 초기 수렴이 필요. 우리 8밴드에서 가장 싼 근사는 **프레임 로그에너지의 소형 DCT(밴드-켑스트럼)** 이고, MCEP 12차는 정밀 버전. |

**축 2 적용 메모**
- Rank15의 15비트 순위 코드는 "**어느 밴드가 센지**"만 남기고 "얼마나 센지 / 기울기 / 포락선 모양"을 버린다. **저차 켑스트럼은 정확히 그 손실분**을 보완하며, 이미 계산된 8밴드 에너지에서 `log → DCT` 한 번이면 거의 공짜로 나온다.
- **LPC 백본 하나를 공유**하면 ① LPC 켑스트럼(계수 재귀식), ② 예측이득/잔차 스펙트럴 플랫니스(→ 축 3), ③ 자기상관 lag(→ 주기성 `r′max`)을 한 번의 Levinson–Durbin으로 뽑을 수 있다 — 비용 공유가 핵심.
- 표 외 검증 문헌: Tokuda et al. 1994 (MGC — γ 하나로 all-pole LPC부터 켑스트럼까지 연속, 멜-일반화), Davis & Mermelstein 1980 (10 MFCC/6.4 ms가 최고: 96.5%/95.0%), Hermansky 1990 (PLP). 아래 §6.

---

## 4. 축 3 — HNR / 비주기성 / 성문 여진 → modal vs whisper vs noise

| # | 논문 (저자, 연도) | 학회/저널 | 검증 ID / URL | 핵심 원리 (확인된 내용) | Rank15 적용 포인트 | 한계·주의 |
|---|---|---|---|---|---|---|
| 3-1 | *Harmonics-to-noise ratio as an index of the degree of hoarseness* — Eiji Yumoto, Wilbur J. Gould, Thomas Baer (1982) | JASA, 71(6):1544–1550 | DOI `10.1121/1.387808` · https://doi.org/10.1121/1.387808 | **H/N비**. 지속 모음 /a/의 **연속 50 피치주기**를 평균; **H = 평균 파형의 에너지**, **N = 개별 주기와 평균 파형 차이의 평균 에너지**. 정상 42 + 쉰 목소리(hoarse) 41; 전문가 스펙트로그램 등급과 **rank correlation 0.849**; 치료 평가에도 유용(초록). | "**잡음이 하모닉 구조를 대체하는 정도**"라는 HNR 정의 → 일반 발성(높음) vs 속삭임/잡음(낮음/무의미). 속삭임은 피치 주기가 없어 이 정의로는 계산 불가 → 자기상관 기반 HNR(Boersma 1993)로 대체. | **피치주기 분할 전제(지속 모음용)** 라 속삭임·비주기음에는 HNR 자체가 정의되지 않음. 화자·모음·마이크 영향. |
| 3-2 | *D4C, a band-aperiodicity estimator for high-quality speech synthesis* — Masanori Morise (2016) | Speech Communication, 84:57–65 | DOI `10.1016/j.specom.2016.09.001` · https://doi.org/10.1016/j.specom.2016.09.001 | **밴드별 비주기성(aperiodicity = 스피치 신호 파워 대 비주기 성분 파워 비)** 추정. 주기신호의 시간정적 group delay 표현의 확장 기반. 객관·주관 평가에서 타 알고리즘보다 자연스러운 합성(초록). | 밴드별 비주기성 벡터 = "**주기 vs 잡음**"의 원리적 지표. 일반 유성 구간은 저역 비주기성 낮음, 속삭임은 전 대역 비주기 높음 — 8밴드와 같은 축이라 개념적으로 바로 대응. | **소스 확인**: `d4c.cpp`는 `f0==0` 프레임을 건너뛰고 초기값(1.0−ε, 완전 비주기)을 출력 → F0 없는 속삭임에 그대로 쓰면 "전부 1"이 되어 **속삭임 vs 잡음 구분 불가**. F0 강제 또는 다른 추정기 필요. |
| 3-3 | *Whispered Speech Detection Using Glottal Flow-Based Features* — Khomdet Phapatanaburi, Wongsathon Pathonsuwan, Longbiao Wang, Patikorn Anchuen, Talit Jumphoo, Prawit Buayai, Monthippa Uthansakul, Peerapong Uthansakul (2022) | Symmetry, 14(4):777 | DOI `10.3390/sym14040777` · https://doi.org/10.3390/sym14040777 | **성문유량(glottal flow, GF) 신호**에서 뽑은 `GF-MFCC`(크기) + `GF-RP`(상대위상) 특징. GF 신호는 **반복적(iterative) 적응 역필터링**으로 추정. CHAIN 코퍼스. GF-MFCC > MFCC, GF-RP > RP; 결합(MFCC&GF-MFCC + RP&GF-RP)으로 **frame-level 95.01%, utterance-level 100%**(초록·전문 확인). | **성문 여기(GF) 유래 특징이 normal vs whisper를 강하게 가른다**는 직접 증거 → 후보 검색 전 "모드 게이트"를 두거나, IAIF 대신 초경량 근사(잔차 플랫니스·자기상관 주기성)를 쓰자는 근거. | **IAIF + MFCC/RP + 분류기** → Rank15의 µs 예산보다 무거움. CHAIN **영어** 코퍼스(한국어·eSpeak 아님). 파이프라인 전체 이식보다 "성문 여기/잔차" 원리만 차용. |

표 외 보조(검증됨, §6): **Boersma 1993**(자기상관 lag-domain HNR, `HNR[dB]=10log10(r′max/(1−r′max))`, 피치 40 ms·HNR 80 ms 창, HNR엔 ≥6주기); **Parsa & Jamieson 2000**(LP 모델 기반 **F0-독립** 잡음 지표가 F0-의존 HNR보다 우수, **미모델 잔차의 스펙트럴 플랫니스로 96.5% 분류**); **Hillenbrand et al. 1994**(주기성 지표가 breathiness 분산 ~80% 설명, 스펙트럴 틸트는 약함); **Zhang & Hansen 2007**(whispered~shouted 5모드: 강도·길이·프레임 에너지 분포·스펙트럴 틸트, 모드 분류 44.5–98.5%); **Zhang & Hansen 2011**(whisper-island 검출, entropy 특징); **Meenakshi & Ghosh 2015**(서브밴드 장기 로그에너지 변동으로 whisper activity detection); **Sarria-Paja & Falk 2013**(0 dB 잡음에서도 whisper 검출, 청각영감 변조 스펙트럼); **Ito et al. 2005**(속삭임 분석·인식); **Alku 1992**(IAIF); **Hanson 1997**(H1–H2 등 성문 특성); **Murphy et al. 2008**(GHNR′·틸트).

**축 3 적용 메모**
- HNR·D4C의 공통 전제는 **F0/피치 주기** → 속삭임에서 F0가 사라지는 순간 정통 HNR/비주기성은 정의가 무너진다. 속삭임에서 쓸 수 있는 것은 (a) **자기상관 최대 피크 `r′max`**(피치를 몰라도 lag 최대값으로 측정), (b) **LP 잔차 스펙트럴 플랫니스**(F0-독립, Parsa & Jamieson 2000), (c) GF 특징의 초경량 근사다.
- "**modal vs whisper vs noise**" 3분류의 핵심은 두 축: **주기성**(`R0 = r′max`: modal 높음, whisper·noise ≈ 0) × **스펙트럴 모양**(속삭임은 포먼스 구조가 남아 Rank15 코드가 비슷, 바람/백색은 평탄). 즉 단일 지표가 아니라 **Rank15 코드 + `R0` + 잔차 플랫니스** 조합이어야 한다. θ-PLL의 기존 가드(`zcr≥0.03`, `hf_ratio≥0.014`)가 이미 바람을 따로 잡으므로, 새 지표는 거기에 **"주기성" 축**을 더하는 것으로 설계.

---

## 5. ⭐ 우리 `Rank15 + F3(C_onset01) + θ-PLL` 에 가장 값싸게 얹을 보조 피처 Top 3

> 공통 원칙: F3/`trans_all`처럼 **DTW 비용행렬은 건드리지 않고**, DTW 밖 `final = r4_best_DTW + β·z(aux)` 로만 가산한다(§0·r8 리포트 §0.2). β는 held-out에서 고정. 비용은 **호스트 CPython 기준 추정**이며 Android 실기기 미측정.

### Top 1 — **8밴드 로그에너지 저차 켑스트럼 `bc[1..6]` (토큰당 6 float)**
- **논문 근거**: Oppenheim & Schafer 1968 (저역 켑스트럼 = 성도 포락선); Davis & Mermelstein 1980 (10 MFCC가 최고 96.5%/95.0%); Fukada et al. 1992 (MCEP, 멜 축); Tokuda et al. 1994 (MGC).
- **정의/계산**: 각 10 ms 프레임(512-sample Hann)의 8밴드 에너지 `E_b(t)`(이미 sketch가 계산) → `l_b(t)=ln(E_b(t)+ε)` → **활성 프레임 평균 `L_b`** (또는 48점 그대로) → DCT-II `c_k = Σ_{b=0}^{7} L_b cos(πk(b+0.5)/8)`, **k=1..6** (`c0`=에너지 → 버리거나 밴드합=1 정규화로 제거). 선택: 프레임별 `l_b(t)`를 48점×6채널 DTW로 넣는 변형도 가능.
- **비용(추정)**: 로그 384회 + DCT 48 MAC×48프레임 ≈ 2.3k MAC/q → **수 µs~수십 µs/q**(호스트); 후보 250개 z-L1(6차원) ≈ 25–30 µs/q(F3 3차원 15.2 µs의 약 2배); 갤러리 저장 6 float×3,256 = **78 KB**.
- **붙이는 곳**: F3와 동일한 **aux cost** `+β_bc·z(bcCost)` (모드별 z-score). F3가 "첫 32 ms 초성"만 보는 것과 달리 **토큰 전체의 스펙트럴 형태**를 담아 상호보완(가설).
- **주의 1줄**: ⚠️ `c0`·채널 이득을 반드시 제거/정규화하고, 8밴드 해상도에서는 **c1(틸트)·c2–c4까지만 신뢰**; 속삭임은 틸트가 평탄하므로 **모드별 z-표준화** 없으면 normal 갤러리와 어긋난다.

### Top 2 — **LPC 잔차 스펙트럴 플랫니스 `LPF` (+ 예측이득 `G`) — 토큰 요약 1–2 float**
- **논문 근거**: Atal & Hanauer 1971 (LPC-12 = 성도 전달함수, 15 파라미터); **Parsa & Jamieson 2000** (LP 모델 기반 F0-독립 지표가 F0-의존 HNR보다 우수, **미모델 잔차 스펙트럴 플랫니스로 96.5% 분류**); Tokuda et al. 1994.
- **정의/계산**: 512샘플(32 ms) Hann 프레임(비용 절감 시 320샘플=20 ms도 가능)에서 자기상관 `r[0..10]` → Levinson–Durbin **p=10 LPC `a[1..10]`** → 예측오차 `σ²`, **예측이득 `G=r0/σ²`**; 잔차 파워스펙트럼 `|E(ω)|² = |A(e^{jω})|²·|X(ω)|²` 를 8/16밴드에서 **기하평균/산술평균 = LPF**. 토큰 요약 = 활성 프레임 **중앙값**(+ IQR/최대). 속삭임은 여기가 잡음이라 잔차가 평탄(LPF↑), 일반 발성은 펄스열이라 피크성(LPF↓).
- **비용(추정)**: 자기상관 10 lag×320샘플 = 3.2k MAC/프레임 + Levinson 55 MAC + 8밴드 잔차 8×11 MAC → **16프레임 샘플링 시 ≈ 60k MAC/q = 수십 µs**; 48프레임 전부도 DTW 11 ms/q 대비 **1–3%**.
- **붙이는 곳**: ① **모드 게이트**(normal/whisper/noise 3-class → 갤러리 모드 선택/가중) ② 토큰 요약 `LPF`·`G` 2 float를 F3처럼 aux cost.
- **주의 1줄**: ⚠️ 저에너지 프레임은 LPC가 불안정 → **θ-PLL 게이트로 활성 프레임만** + 대각 로딩(`r0·1e-4`); 바람/백색도 LPF가 높으므로 단독으로는 "비주기"만 판정 → Rank15·F3와 함께 판단.

### Top 3 — **자기상관 최대 피크 `R0 = max_τ r′(τ)` (주기성/HNR 대체, 0–1)**
- **논문 근거**: **Boersma 1993** (lag-domain HNR, `HNR[dB]=10log10(R0/(1−R0))`, 40 ms 피치·80 ms HNR 창, HNR엔 ≥6주기); Yumoto et al. 1982 (HNR 고전); Hillenbrand et al. 1994 (주기성이 breathiness 분산 ~80%); Zhang & Hansen 2007 (발성 모드 분류).
- **정의/계산**: **64 ms(1024샘플) Hann 창**(또는 4 kHz 데시메이션 256샘플)에서 정규화 자기상관 `r′(τ)=r(τ)/r(0)`(Boersma는 창 자기상관 나눗셈 보정) → **τ = 2–12.5 ms(80–500 Hz)** 구간 최대값 `R0 ∈ [0,1]`. 토큰 요약 = 활성 프레임 **평균/최대**. 일반 발성 `R0` 높음, 속삭임·바람·백색 `R0≈0`.
- **비용(추정)**: 4 kHz 데시메이션 시 43 lag×256 샘플 ≈ 11k MAC/프레임; 또는 이미 하는 512-pt FFT의 파워스펙트럼 IFFT(≈5–10k MAC). **16프레임 샘플링 ≈ 80–180k MAC/q = 수십–수백 µs**; Top 2와 **자기상관 lag를 공유**하면 추가 비용 더 작음.
- **붙이는 곳**: **모드 게이트**의 "주기성" 축(Top 2의 LPF와 2D: 주기성×스펙트럴 평탄도); θ-PLL `zcr`/`hf_ratio` 가드와 묶어 3-class. 토큰 요약 `R0`을 aux cost로도 가능.
- **주의 1줄**: ⚠️ **32 ms(512샘플) 창은 80 Hz 남성 저음에서 2.5주기**밖에 안 들어 Boersma의 HNR ≥6주기 조건 미달 → 64–80 ms 창을 쓰거나 dB HNR 대신 **`R0`(0–1)로 clip**; 속삭임과 바람·백색은 둘 다 `R0≈0`이라 "비주기"만 판정 → 스펙트럴 형태(F3·Rank15)로 whisper vs noise를 갈라야 한다.

### Top 3 한눈에 비교

| 순위 | 피처 | 차원 | 논문 근거(축) | 붙이는 곳 | 호스트 비용 추정 | 한 줄 주의 |
|---|---|---|---|---|---|---|
| 1 | 8밴드 로그에너지 저차 켑스트럼 `bc[1..6]` | 토큰당 6 float | Oppenheim & Schafer 1968; Davis & Mermelstein 1980; Fukada 1992 (축 2) | F3식 aux cost (±DTW 채널) | 수 µs~수십 µs/q + 후보거리 ≈25–30 µs/q | c0·이득 제거, 모드별 z; c1~c4 위주 |
| 2 | LPC 잔차 플랫니스 `LPF` (+예측이득 `G`) | 1–2 float | Atal & Hanauer 1971; Parsa & Jamieson 2000 (축 2·3) | 모드 게이트 + aux cost | 수십 µs/q (16프레임) | θ-PLL 게이트 + 대각 로딩; 바람도 LPF↑ |
| 3 | 자기상관 최대 피크 `R0` (HNR 대체) | 1 float (프레임별) | Boersma 1993; Yumoto 1982; Hillenbrand 1994 (축 3) | 모드 게이트(주기성 축) | 수십–수백 µs/q (16프레임) | 64–80 ms 창 또는 `R0` clip; 저음 ≥6주기 |

> 구현 팁: **Top 2의 LPC 한 번**으로 `a[1..10]` → LPC 켑스트럼(Top 1의 대안)·`G`·`LPF`(Top 2)·자기상관 lag(Top 3)을 모두 뽑을 수 있어, 세 피처를 따로 만들지 말고 **하나의 프레임 분석 루틴**으로 묶는 게 가장 싸다. 이미 있는 8밴드 에너지 DCT만 따로 돌리는 변형(Top 1 단독)이 가장 먼저 해 볼 최소 변경이다.

---

## 6. 표 외 보조 문헌 (전부 검증됨, 1줄 메모)

| 문헌 | 검증 ID / URL | 왜 적어 두나 |
|---|---|---|
| Tokuda, Kobayashi, Masuko & Imai (1994), *Mel-generalized cepstral analysis — a unified approach to speech spectral estimation*, ICSLP 1994, 1043–1046 | DOI `10.21437/ICSLP.1994-275` · https://www.isca-archive.org/icslp_1994/tokuda94_icslp.html | 파라미터 γ로 **all-pole LPC ↔ 켑스트럼을 연속 연결** + 멜 축(MGC). MCEP/ LPC의 통합 이론. |
| Davis & Mermelstein (1980), *Comparison of parametric representations for monosyllabic word recognition…*, IEEE TASSP 28(4):357–366 | DOI `10.1109/TASSP.1980.1163420` | **10 MFCC / 6.4 ms가 비교 군 중 최고 96.5%/95.0%**(2화자). 저차 켑스트럼이 단음절 인식에 충분하다는 고전 근거. |
| Hermansky (1990), *Perceptual linear predictive (PLP) analysis of speech*, JASA 87(4):1738–1752 | DOI `10.1121/1.399423` | PLP — 임계대역·등음량·강도-음량 심리물리 기반, **5차 all-pole**로 화자 의존 세부를 억제하는 계산 효율·저차원 특징(초록). |
| Boersma (1993), *Accurate short-term analysis of the fundamental frequency and the harmonics-to-noise ratio of a sampled sound*, IFA Proc. 17:97–110 | https://www.fon.hum.uva.nl/paul/papers/Proceedings_1993.pdf | **자기상관 lag-domain HNR**: `HNR=10log10(r′max/(1−r′max))`, 피치 40 ms/HNR 80 ms, HNR ≥6주기. Top 3의 공식 출처. |
| Parsa & Jamieson (2000), *Identification of Pathological Voices Using Glottal Noise Measures*, JSLHR 43(2):469–485 | DOI `10.1044/jslhr.4302.469` | **LP 모델 기반 F0-독립 지표가 최고, 미모델 잔차 스펙트럴 플랫니스로 96.5% 분류**. Top 2의 직접 근거. |
| Hillenbrand, Cleveland & Erickson (1994), *Acoustic Correlates of Breathy Vocal Quality*, JSLHR 37(4):769–778 | DOI `10.1044/jshr.3704.769` | **주기성 지표가 breathiness 분산 ~80%** 설명, 스펙트럴 틸트는 약함. 속삭임=breathy 계열의 지표 우선순위. |
| Zhang & Hansen (2007), *Analysis and classification of speech mode: whispered through shouted*, Interspeech 2007, 2289–2292 | DOI `10.21437/Interspeech.2007-621` · https://www.isca-archive.org/interspeech_2007/zhang07d_interspeech.html | whispered~shouted 5모드: 강도·길이/무음·프레임 에너지 분포·**스펙트럴 틸트**, 모드 분류 44.5–98.5%. |
| Zhang & Hansen (2011), *Whisper-Island Detection Based on Unsupervised Segmentation With Entropy-Based Speech Feature Processing*, IEEE TASL 19(4):883–894 | DOI `10.1109/TASL.2010.2066967` | 4-D 특징 + BIC/T²-BIC로 whisper-island 검출, whisper/neutral 라벨링 100%(초록) — 모드 게이트 참고. |
| Meenakshi & Ghosh (2015), *Robust Whisper Activity Detection Using Long-Term Log Energy Variation of Sub-Band Signal*, IEEE SPL 22(11):1859–1863 | DOI `10.1109/LSP.2015.2439514` | 서브밴드 **장기 로그에너지 변동**으로 whisper activity 검출(8종 잡음×4 SNR에서 기존 VAD·whisper 검출보다 우수) — 8밴드 프레임 로그에너지에 바로 응용 가능. |
| Sarria-Paja & Falk (2013), *Whispered Speech Detection in Noise Using Auditory-Inspired Modulation Spectrum Features*, IEEE SPL 20(8):783–786 | DOI `10.1109/LSP.2013.2266860` | 0 dB 잡음에서도 whisper 검출(변조 스펙트럼) — 잡음 환경 모드 게이트. |
| Ito, Takeda & Itakura (2005), *Analysis and recognition of whispered speech*, Speech Communication 45(2):139–152 | DOI `10.1016/j.specom.2003.10.005` | 속삭임 음향 분석·인식 고전. |
| Alku (1992), *Glottal wave analysis with pitch synchronous iterative adaptive inverse filtering*, Speech Communication 11(2–3):109–118 | DOI `10.1016/0167-6393(92)90005-R` | IAIF(성문유량 추정) 원논문 — Phapatanaburi 2022의 GF 신호 추정에 쓰인 방법. |
| Hanson (1997), *Glottal characteristics of female speakers: Acoustic correlates*, JASA 101(1):466–481 | DOI `10.1121/1.417991` | H1–H2 등 성문 특성 파라미터(틸트·개방도). F3의 `tilt_db_oct`의 언어학적 배경. |
| Murphy, McGuigan, Walsh & Colreavy (2008), *Investigation of a glottal related harmonics-to-noise ratio and spectral tilt…*, JASA 123(3):1642–1652 | DOI `10.1121/1.2832651` | HNR의 F0 의존·비주기 민감성 문제를 지적, **GHNR′·틸트** 대안. |
| Kawahara (1997), *Speech representation and transformation using adaptive interpolation of weighted spectrum: vocoder revisited*, ICASSP 1997, 2:1303–1306 | DOI `10.1109/ICASSP.1997.596185` | STRAIGHT 원형(초록 검증): 피치 적응 스펙트럴 분석 + 표면 재구성 + 위상 조작, 600% 조작. |
| Kawahara et al. (2008), *TANDEM-STRAIGHT: A temporally stable power spectral representation…*, ICASSP 2008, 3933–3936 | DOI `10.1109/ICASSP.2008.4518514` | STRAIGHT 후속(시간 안정 스펙트럴 표현·F0·비주기성). |
| Kawahara, de Cheveigné, Banno, Takahashi & Irino (2005), *Nearly defect-free F0 trajectory extraction for expressive speech modifications based on STRAIGHT*, Interspeech 2005, 537–540 | DOI `10.21437/interspeech.2005-335` | STRAIGHT 포락선 추출기가 **F0 추적에 치명적으로 의존**한다고 명시 — 속삭임에서 STRAIGHT를 그대로 못 쓰는 근거. |
| Paul (1981), *The spectral envelope estimation vocoder*, IEEE TASSP 29(4):786–794 | DOI `10.1109/TASSP.1981.1163643` | SEEVOC — 스펙트럴 엔벨로프 추정기 + **배경잡음 스펙트럼 연속 추정**(잡음 억제) + ML 피치 추정 통합, 2.4 kbit/s(초록). |
| Fan & Hansen (2013), *Acoustic analysis and feature transformation from neutral to whisper for speaker identification within whispered speech audio streams*, Speech Communication 55(1):119–134 | DOI `10.1016/j.specom.2012.07.002` | 중립→속삭임 특징 변환으로 속삭임 화자식별(제목 기준; 초록 미확인). |

---

## 7. 다음 실험 제안 (우리 파이프라인에 바로, 4줄)

1. **Top 1 단독 페어드 검증(최소 변경)**: `r8_gen2`(13,024질의, 독립실현 120/200 wpm)에 `bc[1..6]` z-L1 보조비용을 F3와 같은 방식으로 β_z 스윕(4/16/64/128) → `k256+trans β4+F3 β128` 위에 **marginal McNemar**: F3와 겹침(flip 집합 교집합) 확인. F3가 못 잡는 모음·종성 쪽에 도움이 되는지 오류 분해(초성/모음/종성만).
2. **모드 게이트(3-class) 검증**: eSpeak `ko`/`ko+whisper` + 잡음(백색·핑크·바람·험·임펄스)에서 프레임별 `(R0, LPF, G, zcr, hf_ratio)` → 간단한 임계/로지스틱(LLM 0)으로 normal vs whisper vs noise 분리도(AUC·혼동행렬) 측정; θ-PLL 게이트 활성 프레임만 사용. "whisper vs wind" 오탐이 핵심 지표.
3. **비용 공유 구현**: 한 프레임에서 자기상관 `r[0..200]` 한 번 → LPC(10)·LPC 켑스트럼·`G`/`LPF`·`R0`을 모두 뽑는 순수 Python/Kotlin 프로토타입으로 호스트 µs/q와 3,256라벨 메모리 실측(목표: DTW 11 ms/q 대비 +3% 이내).
4. **관문**: 전부 eSpeak 합성(`ko+whisper`는 기계적 음색 변형·호흡노이즈 비결정)이라 **사람 한국어 정상/속삭임 패널**에서의 재확인이 최종 관문. 그 전까지는 "합성 검색 진단"으로만 표기.

---

## 8. 정직한 한계 (반드시 함께 읽기)

1. **사람 속삭임 0건** — 9편 모두 사람 음성(일부 영어) 기준 검증이고, 우리 데이터는 eSpeak TTS 합성(`ko`/`ko+whisper`)이다. eSpeak의 기계적 whisper는 실제 사람의 성문유량/호흡 노이즈와 다르다.
2. **"적용 포인트"는 제안(가설)** — Top 1–3의 우리 데이터 이득은 **아직 미측정**이다. F3처럼 gen2 독립실현·페어드 McNemar로 검증하기 전에는 채택 아님.
3. **F0-의존 고전의 함정** — WORLD/CheapTrick/D4C/STRAIGHT/Yumoto HNR은 모두 F0·피치주기를 전제로 하며, 속삭임에서는 소스 코드상 기본값(500 Hz 창 / aperiodicity=1.0)이나 정의 불가로 퇴화한다. "속삭임에 그대로 쓰면 된다"는 아님.
4. **비용은 호스트 추정** — µs 수치는 CPython/numpy 기준이며 Android Kotlin/ART 실기기 지연이 아니다.
5. **축 2·3의 문헌 상당수는 병리 음성(breathiness/hoarseness) 또는 영어 whisper 코퍼스(CHAIN)** 검증이라 한국어 속삭임·3중 파열음으로의 외삽은 가설이다.
6. **β·z 통계**는 같은 평가셋 스윕이면 낙관적 → held-out 캘리브레이션 필요.

---

## 9. 참고 문헌 (본문 표 9편 — 전부 Crossref 대조 완료)

1. Morise, M., Yokomori, F., & Ozawa, K. (2016). WORLD: A Vocoder-Based High-Quality Speech Synthesis System for Real-Time Applications. *IEICE Transactions on Information and Systems*, E99-D(7), 1877–1884. https://doi.org/10.1587/transinf.2015EDP7457
2. Kawahara, H., Masuda-Katsuse, I., & de Cheveigné, A. (1999). Restructuring speech representations using a pitch-adaptive time–frequency smoothing and an instantaneous-frequency-based F0 extraction: Possible role of a repetitive structure in sounds. *Speech Communication*, 27(3–4), 187–207. https://doi.org/10.1016/S0167-6393(98)00085-5
3. Morise, M. (2015). CheapTrick, a spectral envelope estimator for high-quality speech synthesis. *Speech Communication*, 67, 1–7. https://doi.org/10.1016/j.specom.2014.09.003
4. Oppenheim, A. V., & Schafer, R. W. (1968). Homomorphic analysis of speech. *IEEE Transactions on Audio and Electroacoustics*, 16(2), 221–226. https://doi.org/10.1109/TAU.1968.1161965
5. Atal, B. S., & Hanauer, S. L. (1971). Speech Analysis and Synthesis by Linear Prediction of the Speech Wave. *JASA*, 50(2B), 637–655. https://doi.org/10.1121/1.1912679
6. Fukada, T., Tokuda, K., Kobayashi, T., & Imai, S. (1992). An adaptive algorithm for mel-cepstral analysis of speech. *ICASSP 1992*, 1, 137–140. https://doi.org/10.1109/ICASSP.1992.225953
7. Yumoto, E., Gould, W. J., & Baer, T. (1982). Harmonics-to-noise ratio as an index of the degree of hoarseness. *JASA*, 71(6), 1544–1550. https://doi.org/10.1121/1.387808
8. Morise, M. (2016). D4C, a band-aperiodicity estimator for high-quality speech synthesis. *Speech Communication*, 84, 57–65. https://doi.org/10.1016/j.specom.2016.09.001
9. Phapatanaburi, K., Pathonsuwan, W., Wang, L., Anchuen, P., Jumphoo, T., Buayai, P., Uthansakul, M., & Uthansakul, P. (2022). Whispered Speech Detection Using Glottal Flow-Based Features. *Symmetry*, 14(4), 777. https://doi.org/10.3390/sym14040777

*(표 외 보조 문헌은 §6 표의 DOI/URL 그대로. 검증 스크립트(로컬, 미공개): `tmp-vocoder-survey/cr_query.py`, `cr_doi.py`, `oa_doi.py`, `s2_doi.py`)*
