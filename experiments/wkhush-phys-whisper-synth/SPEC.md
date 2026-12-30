# 약한발음·무성·기식 물리 속삭 합성기 — SPEC

## 1. 목적과 범위

`wkhush` 약한발음·성문 기식 겹침·무성(`F0` 없음) 순수 속삭임 학습/평가를 위한
**결정론적 물리 `source-filter` 대리 데이터 합성기**다.

- 실제 한국어 속삭임은 `t₀`/음절 경계/무성 여부 정답 라벨이 거의 없다 → 이 합성기는
  모든 샘플에 정확한 합성 정답 라벨(JSONL)을 붙여 RL/미세조정/평가용 픽스처를 만든다.
- **외부 의존 0**: Python 표준 라이브러리(`math`, `random`, `wave`, `struct`, `json`,
  `hashlib`, `argparse`, `pathlib`, `tempfile`)만 사용. NumPy/SciPy/오디오/ML 패키지,
  네트워크, 모델 없음. 오디오 `.wav` 바이너리 커밋 0.
- **인간 음색이 아니다.** 실제 사람 목소리 녹음이 아니고 음성 인식기가 아니다.
  포먼트 공명기와 노이즈/하모닉 음원으로 만든 물리 근사 프록시이며, 경계·비율·강화
  학습용 라벨 데이터다.
- 기존 프로덕션 코드 무변경. `experiments/wkhush-phys-whisper-synth/` 안에만 존재한다.

## 2. 샘플 형식

- 단일 채널 16 kHz, 16-bit PCM, 클립 길이 ≈ 0.35–0.65 s (리드 100 ms 포함).
- WAV는 표준 44-byte 헤더로 결정론적으로 직렬화하며(타임스탬프 없음), 라벨의
  `wav_sha256`이 그 바이트의 SHA-256이다.
- 클립 타임라인(ms):

```
0 ───────── lead_ms ──┬─ closure ─┬─ burst ─┬─ aspiration ─┬──── vowel ────┬─ coda_closure ─ burst ─ tail
                      │  (무음)   │         │              │  (공명 전이)   │      (무음)      (약한 burst)
                      │           t0_ms                    vowel_onset_ms  vowel_end_ms   coda_t0_ms
                  lead_ms                                                        
```

- `t0_ms = lead_ms + closure_ms` — **자음 release(파열/마찰 시작) 시각**, 즉 음향적
  음절 시작점. 폐쇄(closure)는 `t0_ms` 직전의 무음 구간이다.
- `vowel_onset_ms = t0_ms + burst_ms + aspiration_ms` — 모음 핵 시작(정답 `t0`/경계).
- `vowel_end_ms = vowel_onset_ms + vowel_ms`.
- `coda_t0_ms = vowel_end_ms + coda_closure_ms` (종성이 있을 때만, 아니면 `null`).
- 무성(`f0_hz = null`)은 `breath_ratio = 1.0`일 때만 허용하며 반대도 성립한다.

## 3. 합성 원리 (source → filter)

### 3.1 음원 (Source)

| 성분 | 구현 |
|---|---|
| 유성(voiced) | 위상 0 사인 하모닉 합 `Σ_{k=1..K} k^-1.1 · sin(2πk f0 t)`, `K = floor(3200/f0)` (복소 회전 점화식, 샘플당 `sin` 없음). `f0_hz`로 제어. |
| 성문 기식 / 숨 | 1–7 kHz 대역 제한 백색 노이즈에 1차 핑크 틸트(pink=0.25), 단위 RMS. |
| 혼합 | `(1−breath_ratio)·voiced + breath_ratio·breath`. `breath_ratio` 0.0 순수 유성 … 0.5 반기식 … 1.0 순수 무성 속삭임. |

### 3.2 필터 (Filter — 한국어 기본 모음 포먼트)

병렬 2차 RBJ `biquad` 대역통과 공명기 3개(F1/F2/F3, 대역폭 BW), 이득 (1.0, 0.65, 0.40).

| 모음 | F1 (BW) Hz | F2 (BW) Hz | F3 (BW) Hz |
|---|---|---|---|
| 아 | 800 (90) | 1200 (110) | 2500 (180) |
| 이 | 300 (60) | 2300 (120) | 3000 (200) |
| 우 | 350 (65) | 800 (90) | 2400 (170) |
| 에 | 500 (80) | 1900 (120) | 2600 (190) |
| 오 | 500 (80) | 900 (95) | 2500 (180) |
| 으 | 400 (70) | 1400 (110) | 2500 (180) |
| 어 | 600 (85) | 1000 (100) | 2500 (180) |

- **유성 경로**: 포먼트 여과 + 저역 voice bar(250 Hz 저역통과, 이득 0.35) → 유성의
  F0 저역 성분 유지.
- **기식/무성 경로**: 포먼트 여과 + 고역 우회(3500 Hz 고역통과, 이득 0.35) → 기식
  히스 유지.
- **상수에너지 공명 전이(`equal_rms=true`)**: 모음 포먼트 중심·BW를 5 ms 블록으로
  `vowel1 → vowel2` 선형 glide(바이쿼드 상태 연속)하고, 20 ms Hann 프레임·5 ms hop
  WOLA 프레임 RMS 평탄화로 단기 에너지를 일정하게 만든다. 에너지 상승 없이 포먼트만
  바뀌는 Hellinger 전이 픽스처.

### 3.3 3단 약한 자음 시그니처

`closure(정확한 디지털 0, 배경노이즈 없을 때) → phase-0 micro burst → aspiration 전이 → 모음`

| 자음 | class | burst 채널 fc (BW) Hz | closure ms | burst ms | aspiration ms |
|---|---|---|---|---|---|
| ㄱ | plosive_lax | 1800 (700) | 30–50 | 6–12 | 15–30 |
| ㄷ | plosive_lax | 3600 (1200) | 30–50 | 6–12 | 15–30 |
| ㅂ | plosive_lax | 1000 (500) | 30–50 | 6–12 | 15–30 |
| ㅋ | plosive_aspirated | 2200 (800) | 30–55 | 8–14 | 50–80 |
| ㅌ | plosive_aspirated | 3800 (1400) | 30–55 | 8–14 | 50–80 |
| ㅍ | plosive_aspirated | 1200 (700) | 30–55 | 8–14 | 50–80 |
| ㅅ | fricative | 5600 (2400) | 10–25 | 70–110 | 0–5 |
| ㅎ | glottal | 2200 (2800) | 0 | 55–85 | 0–4 |

- 파열 burst: 대역 노이즈 + `sin(2π fc t)` 위상 0 성분, 지수 감쇠(`τ = burst/3.5`),
  단위 RMS 정규화. 첫 1 ms가 가장 강하다.
- 마찰 ㅅ: 3 ms raised-cosine 어택의 지속 대역 노이즈.
- 성문 ㅎ: 폐쇄 없이 숨 노이즈가 부드럽게 상승.
- aspiration: 1–7 kHz 노이즈, 포락선 0.30 → 1.0 상승 램프로 모음 시작과 연결.
- 종성(선택): coda 폐쇄(25–45 ms 무음) → 약한 coda burst(5–10 ms, 초성의 0.6배).
- 강도 ladder(`strength`): 모음 목표 RMS −18 / −22 / −26 dBFS(normal/weak/ultra_weak),
  burst 상대 레벨 0.70 / 0.25 / 0.10, aspiration 0.55 / 0.28 / 0.13 (비기식 자음은 ×0.6).
- 모음 핵: 4 ms fade-in, 8 ms fade-out.

### 3.4 배경 자동차/저역 노이즈 (선택, `snr_db`)

- 320 Hz 저역통과 + 30 Hz 고역통과 노이즈 + 45–70 Hz 저역 험(0.35)을 클립 전체에 더한다.
- SNR 정의: `snr_db = 20·log10(깨끗한 모음 목표 RMS / 배경노이즈 RMS)`.
- 배경 노이즈가 켜지면 폐쇄 구간도 0이 아니다. 끄면(`snr_db=null`) 폐쇄 구간은 정확한 0.

## 4. 정답 라벨 (JSONL)

한 줄에 한 샘플. 필수 키(굵게)와 부가 키:

| 키 | 형식 | 의미 |
|---|---|---|
| **sample_id** | str | `{preset}-{index:04d}` |
| **preset** | str | `breathy_voiced` / `pure_whisper_no_f0` / `weak_consonant_t0` |
| **seed** | int | 샘플 파생 시드 |
| **t0_ms** | float | 자음 release(파열 시작) 시각 = `lead_ms + closure_ms` |
| **closure_ms** | float | release 직전 폐쇄 무음 길이 (20–80 ms) |
| **burst_ms** | float | burst/마찰 지속 길이 |
| **aspiration_ms** | float | burst 후 모음 전 기식 전이 길이 |
| **vowel_ms** | float | 모음 핵 길이 |
| **f0_hz** | float\|null | 유성 F0; `null`이면 순수 무성 속삭임 |
| **breath_ratio** | float | 0.0 유성 .. 1.0 순수 무성 |
| **strength** | str | `normal` / `weak` / `ultra_weak` |
| **vowel** | str | 아/이/우/에/오/으/어 |
| **consonant_class** | str | `none` / `plosive_lax` / `plosive_aspirated` / `fricative` / `glottal` |
| **equal_rms** | bool | 상수에너지 공명 전이 모드 |
| sr_hz, n_samples, duration_ms | | 16000 Hz, 샘플 수, 길이 |
| lead_ms | float | 클립 앞 무음 100 ms |
| vowel_onset_ms, vowel_end_ms | float | 모음 핵 시작/끝 |
| vowel2 | str\|null | equal_rms glide 목표 모음 |
| consonant | str\|null | 초성 자음 글자 |
| coda_class, coda_closure_ms, coda_burst_ms, coda_t0_ms | | 선택 종성 |
| coda_type, coda_tail_ms, coda_detail | str, float\|null, bool | v3: `open|plosive|nasal|liquid`, 폐쇄음 release tail 길이, v3 코다 음향 적용 여부 |
| snr_db, bg_noise | float\|null, str\|null | 배경 노이즈 SNR과 `car_lowband` |
| vowel_target_rms_dbfs | float | 강도 반영 모음 목표 RMS |
| age_group | str\|null | v4: `adult_male`/`adult_female`/`child`/`elder_male`/`elder_female` (legacy 경로는 `null`) |
| tract_len_cm | float | v4: 성도 길이 8.5–21.0 cm (기본 17.5) |
| lip_rounding | float | v4: 입술 둥굴리기 0–1 (기본 0.0) |
| nasality | float | v4: 비강 커플링 0–1 (기본 0.0) |
| jitter, shimmer | float | v4: 성대 주기/진폭 변동 (0–0.05 / 0–0.30; 유성 음원에만) |
| wall_loss | float | v4: 연조직 구강벽 손실 0–1 (기본 0.0, 프리셋 0.25–0.50) |
| formant_nonlinear | bool | v4: F2..F4 압축 스케일 옵션 (기본 false) |
| locus_transition | float | v5: 초성 조음 로커스 전이 0–1 (기본 0.0; stt-natural 1.0) |
| locus_place | str\|null | v5: 로커스 이름 `bilabial`/`alveolar`/`velar_back`/`velar_front`/`nasal_alveolar`/`nasal_bilabial`/`liquid` (레거시 `null`) |
| locus_transition_ms | float | v5: 초성 로커스 전이 길이 ms (0 또는 20–65) |
| coda_locus_transition_ms | float | v5: 비음/유음 종성 글라이드 길이 ms (0 또는 20–35) |
| coarticulate | float | v5: 음절 크로스페이드 조음동화 0–1 (기본 0.0; stt-natural 0.8) |
| vowel_scale | float | v5: 모음 핵 길이 배율 0.5–2.0 (기본 1.0; stt-natural 1.32) |
| wav_sha256 | str | WAV 바이트 SHA-256 |

## 5. 3대 훈련 프리셋

| 프리셋 | f0_hz | breath_ratio | strength | equal_rms | 구성 |
|---|---|---|---|---|---|
| `breathy_voiced` | 100–200 Hz | 0.35–0.75 | normal(2/3)/weak | false | 유성 음절에 성문 기식 겹침, 초성은 무음/ㄱ/ㄷ/ㅂ/ㅅ |
| `pure_whisper_no_f0` | **null** | **1.0** | normal/weak/ultra_weak | false | 성대음 0, 순수 무성 속삭임, 초성 무음~ㅍ |
| `weak_consonant_t0` | 95–185 Hz | 0.15–0.55 | weak/ultra_weak | **true** | 약한 초성 ㄱ/ㄷ/ㅂ + 상수에너지 모음 전이(아→이 등) + 선택 약한 종성(ㄱ/ㄷ/ㅂ) + `--snr-db` 배경 노이즈 옵션 |

## 6. 결정론

- 데이터셋 샘플 시드: `seed = (base_seed·1000003 + index·7919 + 17) & 0x7FFFFFFF`.
- 파생 RNG: `seed ^ 0x51EC`(파라미터 추출), `seed ^ 0x0A53C`(구간 길이),
  `seed ^ 0x5EED`(파형 노이즈). 사전/집합 순회는 사용하지 않는다.
- 같은 시드 → PCM·라벨·WAV 바이트·JSONL 완전 동일. 다른 시드 → WAV 바이트 변화.

## 7. 계약 테스트 (`test_phys_whisper_synth.py`, 고정 시드 픽스처)

| # | 계약 | 실측 |
|---|---|---|
| 1 | `pure_whisper_no_f0`: voicing score < 0.20 (F0=0), 유성 대조 > 0.70·F0 추정 120 Hz ±5% | whisper 0.0486, voiced 0.9641, F0 120.3 Hz |
| 1b | 7개 모음 전부 무성 voicing score < 0.25 | 최악 0.0957 |
| 1c | 무성 vs 유성 저역(60–300 Hz) 에너지 비율 급감 ≥ 10 dB | −11.75 → −48.76 dB, **−37.02 dB** |
| 1d | 무성 포먼트 피크 보존: 피크가 F1/F2 ±20% 내, prominence ≥ 6 dB, F1 밴드 ≥ 10% | 1226.6 Hz, 22.1 dB, 27.4% |
| 2 | `breathy_voiced`: 고역(3500–7800 Hz) 기식비 단조 증가 (0.0→1.0) | [0.0, 0.01344, 0.03416, 0.05272, 0.06312] |
| 3 | `equal_rms` 전이: 모음 내부 40 ms 블록 RMS 편차 < 0.5 dB, 반쪽 RMS 차 < 0.5 dB | 0.153 dB, 0.147 dB (6 blocks) |
| 3b | 전이 반쪽 Hellinger(24 log 밴드 200–7800 Hz) > 0.32 (wkhush strict) 및 정지 대조의 2배 초과 | 0.7049 vs 0.1061 |
| 4 | 약한 자음 3단: closure 완전 0, burst>0, aspiration>0, burst 첫 1 ms/burst RMS > 1.3, 전이 램프 상승 | 0 / 0.0199 / 0.0133 / 2.33 / 2.12 |
| 5 | 강도 ladder burst/모음 비 normal > weak > ultra_weak (×1.5 이상) | [0.70, 0.25, 0.10] |
| 6 | 종성: 폐쇄 무음 → 약한 coda burst(< 모음의 0.35) | 0.0119, 0.15 |
| 7 | 배경 노이즈: SNR 추정 10 dB ±1.5, 저역(<500 Hz) 비율 > 0.80, 끄면 폐쇄 0 | 10.33 dB, 0.94 |
| 8 | 라벨 스키마/프리셋 범위/시간 산술/JSONL 왕복/WAV 헤더 | 3 프리셋 × 3 샘플 + 6 파일 |
| 9 | 시드 바이트 결정론 (PCM·라벨·WAV·JSONL 동일) | PASS |

- 실행: `python test_phys_whisper_synth.py` (인자 없음, 표준 라이브러리만, 약 1.3 s).
- 결과 출력은 ASCII, `-O`에서도 동일(내장 `assert` 미사용).
- `equal_rms` RMS 편차는 40 ms 블록 기준이다. 6 kHz 대역 노이즈의 20 ms 직사각 프레임
  RMS는 물리적으로 ~0.5 dB 표준편차를 갖기 때문에, wkhush 분석 프레임 규모(512-point
  ≈ 32 ms)에 맞춘 40 ms 블록으로 정의했다.

## 8. CLI

```
python phys_whisper_synth.py                       # 사용법 출력, exit 0 (CI no-arg 가드)
python phys_whisper_synth.py --preset breathy_voiced --count 4 --seed 20261230 --out-dir out
python phys_whisper_synth.py --preset all --count 8 --seed 20261230 --out-dir out --wav --snr-db 10
python phys_whisper_synth.py --preset whisper-multitempo --count 2 --seed 20261230 --out-dir out --wav  # v3: 3N 샘플
# v4: 5군집(all-demographics) 원샷, 각 count개 (5N 샘플), 매칭 시드·음절
python phys_whisper_synth.py --preset all-demographics --count 2 --seed 20261230 --out-dir out --wav
python phys_whisper_synth.py --age-group elder_female --whisper --count 2 --seed 20261230 --out-dir out
python phys_whisper_synth.py --age-group child --tract-len-cm 10.0 --formant-nonlinear --wall-loss 0.3 --out-dir out
python phys_whisper_synth.py --preset breathy_voiced --count 2 --tract-len-cm 14.1 --lip-rounding 0.4 --nasality 0.3 --jitter 0.02 --shimmer 0.1 --wall-loss 0.45 --out-dir out
# v5: 조음 로커스 전이 + 조음동화 단어/구절 헬퍼 (--text 공백 토큰 하나가 샘플 하나)
python phys_whisper_synth.py --preset stt-natural --text "가나다 바나나 사과" --seed 20261230 --out-dir out --wav
python phys_whisper_synth.py --preset stt-natural --text "가나다" --f0-hz 0 --out-dir out --wav          # 무성 속삭임
python phys_whisper_synth.py --preset stt-natural --seed 20261230 --out-dir out                          # --text 없으면 핵심 CV 16음절
python phys_whisper_synth.py --text "가나다" --locus-transition 0 --coarticulate 0 --vowel-scale 1.0 --out-dir out  # v4 OFF 레거시
```

- `--out-dir`에 `labels.jsonl` 작성. `--wav` 시 샘플별 WAV도 작성(커밋 금지).
- `--snr-db`는 세 프리셋 모두에 배경 노이즈를 섞는다.
- v3: `--preset whisper-multitempo`(순수 무성 속삭 × tempo 0.7/1.0/1.5, `--count N` → 3N 샘플),
  `--legacy-coda`(v2 코다 바이트 동일).
- v4: `--preset all-demographics`(5군집 × count) 또는 `--age-group <id>`(단일 군집),
  `--whisper`(f0=null 순수 무성으로 같은 군집 생성), 및 해부 인수 `--tract-len-cm`,
  `--lip-rounding`, `--nasality`, `--jitter`, `--shimmer`, `--wall-loss`,
  `--formant-nonlinear`(비군집 프리셋에도 오버레이 가능).

## 9. CI 라우팅 메모

- 이 디렉터리는 `research-selftest-routing.mjs`의 등록 라우트가 아니다. 미등록 루트의
  `.py`는 `script-selftest.yml` / `script-selftest-artifact.yml`(windows-latest)이
  변경 커밋의 스크립트를 **인자 없이 `python <file>`로 직접 실행**한다.
- 따라서 두 스크립트 모두 무인자 실행이 100% GREEN이어야 한다:
  `phys_whisper_synth.py`는 사용법 출력 후 exit 0, `test_phys_whisper_synth.py`는 전체
  계약 테스트 실행 후 exit 0.
- 기존 라우팅 테이블·워크플로는 수정하지 않는다(무변경 유지).

## 10. 한계 (정직)

- 실제 인간 음색이 아니다. 하모닉 + 대역 노이즈 + 3개 공명기의 단순 물리 근사로,
  조음 협화음(coarticulation)·화자 개인성·자연 운율은 없다.
- 포먼트 값은 한국어 대표 모음 근사치이며 정밀 포먼트 추적 데이터가 아니다.
- `t0_ms`는 합성 타임라인의 release 시각이고 실제 자연 발화의 음향 측정 t₀가 아니다.
- `equal_rms` RMS 편차 기준은 40 ms 블록이며(20 ms 프레임은 대역 노이즈 내재 변동),
  전이 Hellinger 수치는 이 합성 픽스처 기준이다. 실제 속삭임 성능 수치가 아니다.
- `wkhush` 바이너리 연동 스모크는 포함하지 않았다(CI에 빌드 산출물이 없음). 이 폴더
  단독으로 테스트가 완결된다.

---

# v2 확장 — 11,172 한글 · 인기도 가중 · 혼동 쌍 · 화자지문

`hangul_weighted.py` / `test_hangul_weighted.py`가 위 v1 합성기를 감싸 확장한다.
기존 3프리셋 경로와 `test_phys_whisper_synth.py` 11/11은 무변경·무회귀다.

## 11. 현대 한글 11,172 전수 분해·매핑

- 코드포인트 `U+AC00`..`U+D7A3`: `idx = cp - 0xAC00`,
  `초성 = idx // 588`, `중성 = (idx % 588) // 28`, `종성 = idx % 28`.
- **초성 19**: ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ.
  기존 8종(ㄱㄷㅂㅋㅌㅍㅅㅎ) + 경음/파찰음/비음/유음/묵음. `ㅇ`는 묵음(none, 사건 없음).
  비음·유음은 저역 murmur, 경음/기식/파찰은 기존 burst/frication 채널을 대역만 바꿔 쓴다.
- **중성 21**: 7개 기본 모음 포먼트(아 이 우 에 오 으 어)로 매핑. 이중모음은 2모음 글라이드.

| 중성 | 매핑 | 중성 | 매핑 | 중성 | 매핑 |
|---|---|---|---|---|---|
| ㅏ | 아 | ㅓ | 어 | ㅗ | 오 |
| ㅜ | 우 | ㅡ | 으 | ㅣ | 이 |
| ㅐ | **ㅐ (v3 별도 포먼트)** | ㅔ | **ㅔ (v3 별도 포먼트)** | ㅑ | 이→아 |
| ㅕ | 이→어 | ㅛ | 이→오 | ㅠ | 이→우 |
| ㅒ | 이→ㅐ | ㅖ | 이→ㅔ | ㅘ | 우→아 |
| ㅙ | 우→ㅐ | ㅞ | 우→ㅔ | ㅚ/ㅟ | 우→이 |
| ㅝ | 우→어 | ㅢ | 으→이 | | |

- v3 ㅐ/ㅔ 포먼트: **ㅐ F1 560 (BW 85) / F2 1820 (120) / F3 2600 (190) Hz**, **ㅔ F1 470 (80) / F2 1960 (120) / F3 2600 (190) Hz**(보수적 서울 기준: ㅐ가 더 열림·조금 낮은 F2). legacy `에`(500/1900/2600)는 v1 프리셋·`--ae-e-merged` 호환용으로 남긴다.

- **종성 28(빈 종성 포함) → 7종 중화 대표음**:

| 대표음 | 받침 | 종성 음향 (v3 기본) |
|---|---|---|
| ㄱ | ㄱ ㄲ ㅋ ㄳ ㄺ | 폐쇄 무음 + burst(fc 1800) + **무성 release tail** |
| ㄷ | ㄷ ㅅ ㅆ ㅈ ㅊ ㅌ ㅎ | 폐쇄 무음 + burst(fc 3600) + **무성 release tail** |
| ㅂ | ㅂ ㅍ ㄼ ㄿ ㅄ | 폐쇄 무음 + burst(fc 1000) + **무성 release tail** |
| ㄴ | ㄴ ㄵ ㄶ | **저역 공명** F1 300 Hz + F2 1500 Hz |
| ㄹ | ㄹ ㄽ ㄾ ㅀ | **포먼트 전이** 모음 → 320/1450/2500 Hz |
| ㅁ | ㅁ ㄻ | **저역 공명** F1 270 Hz + F2 850 Hz |
| ㅇ | ㅇ | **저역 공명** F1 330 Hz + F2 1100 Hz |

- v3 코다 상세는 §17 참조. `coda_detail=false`(`--legacy-coda`)는 v2의 murmur/burst 음향을 바이트 동일 재현한다.

- 라벨에 `jamo_initial`, `jamo_medial`, `jamo_final`, `final_rep`, `target_syllable`,
  `syllable_codepoint` 기록. `target_syllable`로 재합성했을 때 원 음절과 일치한다.
- 대표 합성 검증: 초성 19 + 중성 21 + 종성 27 = 66 대표 음절 전부 성공(테스트 10).

## 12. 인기도 가중 (`--weight-mode`)

- **기본 prior**: `experiments/pronunciation-tts/priority.csv` 재사용(새 파일 복사 없음).
  `cp,frequency_rank,token_count` 1,022행, 토큰 합 59,411, 출처 Google FLEURS Korean
  train.tsv CC BY 4.0(`experiments/pronunciation-tts/README.md`). `frequency_rank` 1..1022
  유일, 1위 `다`(cp 45796). **순위 없는 10,150음절은 빈도 미주장** → 동일 최저 티어(rank 1023),
  가중치 0, `min_samples` 바닥만 받는다.
- 파일이 없을 때만 **내장 해석적 prior 근사**(초성×중성×종성 대략 가중치 곱, 말뭉치 빈도표 아님).
- `--freq-table FILE`: JSON(`{"가": n}`/`{"syllables": {...}}`) 또는 CSV
  (`cp,frequency_rank,token_count` 또는 `syllable,weight`)로 교체. 누락 음절은 0점·바닥 유지.
- 가중치: `zipf` = 양수 순위의 `1/rank`, `log` = `log(1+score)`, `sqrt` = `sqrt(score)`(기본),
  `uniform` = 1, **`factorized`(v3)** = 순위 있음 `sqrt(score)` / 미순위 `sqrt(total·P(초)·P(중)·P(종))`.
- `factorized`의 자모 주변 확률은 순위 행(score>0, 1,022음절·토큰 합 59,411)에서 추정하고
  Laplace α=1로 모든 19/21/28 자모를 양수로 만든다. 미순위 10,150음절이 단일 바닥 티어가 아니라
  자연스러운 한국어 발음 분포(31개 count 단계, 최대 42)를 받는다. 실측(`total=44,688`):
  top1 0.35%, top100 14.9%, 평균 top300 41.87, bottom3000 1.00, 최대 157, 최소 1, 누락 0;
  미순위 상위 500 평균 12.48 vs 하위 500 1.00. 기본값은 `sqrt` 그대로다.
- 할당: `counts = min_samples`(전 11,172) + 나머지 예산을 가중치 비례 최대잔여법(Hamilton,
  동점은 코드포인트 순)으로 정수 분배. 합은 정확히 `total`, `total < 11172*min_samples`는 오류.
- 실측 (`total=44,688`, `min_samples=1`, 기본 priority.csv):

| 모드 | top1 | top100 | 평균 top300 | 평균 bottom3000 | max | min |
|---|---|---|---|---|---|---|
| zipf | 9.99% | 52.1% | 94.50 | 1.00 | 4465 | 1 |
| log | 0.22% | 16.5% | 59.98 | 1.00 | 97 | 1 |
| sqrt | 0.65% | 27.5% | 76.03 | 1.00 | 291 | 1 |
| uniform | 0.01% | 0.9% | 4.00 | 4.00 | 4 | 4 |

## 13. 혼동 쌍 하드네거티브

- 그룹 16개: 초성 5(`onset_velar/alveolar/bilabial/sibilant/affricate`),
  중성 4(`vowel_a_eo`, `vowel_o_u`, `vowel_ae_e`, `vowel_eo_eu`),
  종성 중화 7(`final_rep_G/D/B/N/R/M/NG`).
- `confusion_neighbors(syllable)`은 해당 음절의 최소대립 이웃(초성/중성/종성 한 자모만 다른 음절)을
  결정론적 순서로 반환한다. 관계는 상호 대칭이다.
- 타게팅 쌍 생성: 같은 seed·같은 perturbation(같은 speaker_profile_id 포함)을 공유하는 2샘플.
  라벨: `confusion_group`, `error_pair_of`(상대 sample_id), `error_pair_syllable`(상대 음절).
  일반(비쌍) 샘플은 두 필드가 `null`.

## 14. 화자지문 변조와 타게팅 인수

- 샘플별 결정론적 perturbation: `vtln`(포먼트·대역폭 × 1/vtln, 0.85..1.15),
  `f0_hz`(0 → null 순수 무성 속삭임 + breathy_ratio 1.0), `breathy_ratio`, `tempo`(모든 구간 길이 배율:
  **duration multiplier — `0.7` 빠름 / `1.0` 원본 / `2.5` 느림, 배속(speed)이 아님**), `spectral_tilt`(1 kHz 고역 셸프, tilt∈[-1,1] → ±6 dB), `snr_db`(저역 차량 노이즈).
- 프로파일 7종: `adult_male_low/high`, `adult_female_low/high`, `adult_male_cabin`,
  `adult_female_cabin`, `whisper_voiceless`(f0 0, br 1.0). 미지정 시 시드로 자동 선택.
- `--speaker-profile <id|json파일|인라인JSON>`의 값은 단일값 또는 `min:max` 범위.
- 개별 인수 `--vtln`, `--f0-hz`, `--breathy-ratio`, `--tempo`, `--spectral-tilt`, `--snr-db`가
  프로파일을 덮어쓴다. `f0_hz=0`이면 `breathy_ratio=1.0` 강제(불일치 인수는 ValueError).
- `--target-syllables` / `--confusion-group`과 조합해 특정 화자지문×혼동 쌍만 집중 생성.
- 라벨: `speaker_profile_id`, `perturbation{vtln, f0_hz, breathy_ratio, tempo, spectral_tilt, snr_db}`
  및 루트 `vtln`, `tempo`, `spectral_tilt` 미러. v1 프리셋은 기본값(1.0/0.0, `legacy_default`).

## 15. v2 계약 테스트 실측 (`test_hangul_weighted.py`, 11/11, 약 3 s)

| # | 계약 | 실측 |
|---|---|---|
| 1 | 11,172 전 음절·분해 왕복·할당 | unique 11172, missing 0, min 1 |
| 2 | priority.csv 기본 prior | 1022 ranked, 합 59411, rank1 다, unranked rank 1023 |
| 3 | 인기도 단조성·완만성 | sqrt top1 0.65% / log 0.22% / zipf 9.99%, uniform 균등 |
| 4 | freq-table JSON/CSV 주입·거부 | JSON [98,4,1], CSV PASS |
| 5 | 화자지문 다양성(동일 음절 40회) | 7/7 프로파일, vtln 40종·범위 0.287·SD 0.084, F0 35종, WAV 40/40 |
| 6 | 고정 타게팅 CLI 메타+음향 | F0 108.1×6(목표108), SNR 11.0–12.3(목표12±2.5), vtln centroid 1181/1077/1017 Hz, tempo 0.88, tilt 비 0.58/2.78/11.56 |
| 7 | JSON 프로파일 범위 | 6샘플 전부 범위 내 |
| 8 | 무성 속삭임 f0=0 | voicing 0.0928<0.20, f0 null, br 1.0, 상충 거부 |
| 9 | 혼동 쌍 라벨 | 16그룹, 대칭, 쌍 seed/perturbation 공유, 상호 sample_id |
| 10 | 전 자모 합성 | 66 대표 음절, 이중모음 ㅘ=우→아 |
| 11 | 시드 결정론+로컬 안전 스캔 | PASS, hit 0 |

## 16. v2 한계 (정직)

- 물리 대리 합성: 실제 인간 음색·조음 결합·자연 운율 없음. 실음원 WER/인식률 아님.
- priority.csv는 FLEURS 1,347문장(59,411토큰)의 철자 빈도 근사, 1,022음절만 순위 있고
  10,150음절은 빈도 미주장(v2에서는 바닥 1개; v3 `factorized`는 자모 독립 추정으로 채움).
  내장 fallback은 해석적 근사(빈도표 아님).
- v2에서는 ㅐ/ㅔ 포먼트가 같았고 종성 7종 중화 대표음만 모델링했다(→ v3 §17에서 ㅐ/ㅔ 분리·코다 음향 구분).
  받침 27개 자모 개별 차이(ㄳ/ㄺ 등)는 v3도 없음.
- spectral_tilt는 1 kHz 셸프 ±6 dB, VTLN은 포먼트 일괄 스케일의 단순 근사.
- 화자지문 변조는 합성 파라미터 분산이며 화자 인식도 수치가 아니다.

---

# v3 보강 — ㅐ/ㅔ · 코다 음향 · tempo 방향 · factorized · whisper-multitempo

## 17. v3 변경 사항

### 17.1 ㅐ/ㅔ 미세 포먼트 (기본 ON, `--ae-e-merged` 하위호환)

- `VOWEL_FORMANTS["ㅐ"] = ((560,85),(1820,120),(2600,190))`, `VOWEL_FORMANTS["ㅔ"] = ((470,80),(1960,120),(2600,190))`.
- 중성 ㅐ/ㅔ 및 이중모음 ㅒ/ㅖ/ㅙ/ㅞ의 글라이드 끝이 별도 포먼트를 쓴다. legacy `에`는 불변.
- 실측(고정 시드 2개 평균, 모음 세그먼트): 스펙트럼 중심 ㅐ **1265.6 Hz** < ㅔ **1337.0 Hz**,
  F1 대역(430–650 Hz) 비 ㅐ **0.454** > ㅔ **0.407**, F2 대역(1750–2050 Hz) 비 ㅐ **0.251** < ㅔ **0.282**, WAV 상이.
- 라벨 `ae_e_mode`: `distinct`(기본) / `merged`.
- 한계: 보수적 서울 기준의 소규모 오프셋이며 현대 ㅐ/ㅔ 합류·개인차는 반영하지 못한다.

### 17.2 코다 음향 (`coda_detail=true` 기본, `--legacy-coda` / spec `coda_detail=false`로 v2 복원)

- 무종성(open): 모음 페이드아웃 뒤 추가 에너지 없음(꼬리 RMS 0.0).
- 폐쇄음 ㄱ/ㄷ/ㅂ: 폐쇄 무음(25–45 ms) → burst(5–10 ms) → **무성 release tail**(14–22 ms,
  `fc×1.15` 대역·`bw×1.8` 감쇠 노이즈, burst의 0.55배). 꼬리 고역(1–6 kHz) 비 0.73–1.00.
- 비음 ㄴ/ㅁ/ㅇ: 저역 공명 murmur(핑크 80–2600 Hz 여기에 F1/F2 협대역 공명기):
  ㄴ F1 300(BW 55)+F2 1500(70,gain .35), ㅁ 270(50)+850(55,.30), ㅇ 330(55)+1100(60,.28).
  저역(60–600 Hz) 비 **0.89–0.90**, 스펙트럼 중심 **374–434 Hz**, 자기 F2 밴드 우세비 **2.7–19.5배**.
  직전 모음과 무관한 정지 공명(같은 시드에서 모음 ㅏ/ㅜ 코다 본체 동일).
- 유음 ㄹ: 직전 모음 포먼트 → 유음 320/1450/2500 Hz로 글라이드하는 포먼트 전이 tail.
  저역 비 **0.16**, 중심 **1329 Hz**, 전이(first/last third) Hellinger **0.641**, 모음 의존 Hellinger **0.588**.
- 무종성+7대표음 8종 WAV 전부 상이. 라벨 `coda_type`(`open|plosive|nasal|liquid`), `coda_tail_ms`, `coda_detail` 추가.

### 17.3 `--tempo` = duration multiplier

- `hangul_weighted.py --help`(`--tempo` help + epilog), `README.md`, `SPEC.md` §14에
  "tempo = duration multiplier (0.7 fast / 2.5 slow), NOT a speed multiplier" 명시.
- 동작·CLI 계약 무변경: 0.7이 1.0보다 짧고 2.5가 더 길다(0.7에서 `vowel_ms` 비 0.700 확인).

### 17.4 `--weight-mode factorized`

- `estimate_jamo_priors(scores)` → `(total, p_initial, p_medial, p_final)` (Laplace α=1).
- `factorized_scores(scores)` → 순위 음절은 실제 score 유지, 미순위는 `total·P(L)·P(V)·P(T)`.
- `rank_weights(scores, "factorized")` = `sqrt(effective_score)`.
- 실측(`total=44,688`): 11,172 커버(누락 0), 미순위 10,150이 31개 count 단계·최대 42,
  상위 500 평균 12.48 vs 하위 500 1.00, `갓` 13 > `뷁` 1. 기본 `sqrt`는 max 291 그대로(무회귀).
- 한계: 자모 독립 가정 추정이라 실제 빈도가 아니다(예: `뎌` 과대 추정).

### 17.5 `--preset whisper-multitempo` (phys_whisper_synth.py)

- `f0_hz=null`, `breath_ratio=1.0` 순수 무성 속삭임 × `MULTITEMPO_TEMPOS = (0.7, 1.0, 1.5)`.
- `--count N` → **3N 샘플**. 같은 index의 triplet은 seed·음절·자음·강도·원래 모음 길이를 공유해 길이만 tempo로 스케일.
- 실측(seed 20261230, count 2): 그룹0 `303.3 / 386.1 / 524.2 ms`, 그룹1 `255.2 / 317.4 / 421.1 ms`,
  전부 `f0_hz=null`·`breath_ratio=1.0`, 최악 voicing 0.1433 < 0.25.
- 라벨 `preset="whisper-multitempo"`, `tempo_group`, `tempo`; sample_id `whisper-multitempo-%04d-t07|t10|t15`.

## 18. v3 계약 테스트 (`test_v3_gaps.py`, 8/8 PASS) + 무회귀

| # | 계약 | 실측 |
|---|---|---|
| 1 | ㅐ/ㅔ 포먼트 분리·WAV 상이·F1/F2 방향·`--ae-e-merged` | centroid 1265.6/1337.0 Hz, F1 0.454/0.407 |
| 2 | 무종성 꼬리 0 vs 폐쇄음 closure+burst+무성 tail, legacy tail 0 | 꼬리 고역 0.73–1.00 |
| 3 | 비음 저역 공명·F2 구분·모음 무관 정지성 | 저역 0.886–0.904, F2 비 2.7–19.5 |
| 4 | 유음 포먼트 전이·8종 WAV 상이 | 전이 H 0.641, 모음 의존 H 0.588, 8/8 |
| 5 | tempo duration multiplier 문서 + 길이 순서 | 0.7 < 1.0 < 2.5, 비 0.700 |
| 6 | factorized 11,172·비균등 미순위·sqrt 무회귀·CLI | max 42, 31단계, 12.48 vs 1.00 |
| 7 | whisper-multitempo 3속도·무성·길이 순서·결정론 | 6샘플, 0.7<1.0<1.5, voicing 0.1433 |
| 8 | v3 시드 결정론·로컬 공개 안전 마커 0·WAV 0 | hits 0, wav 0 |

- 기존 `test_phys_whisper_synth.py` 11/11 + `test_hangul_weighted.py` 11/11 = **22/22 무회귀**.
- 합계 **30/30 PASS** (`-O` 동일, ASCII 출력), WAV 커밋 0, `public-safety-scan` 0 hits.

---

# v4 — 남·여·아이·노인(4+1 군집) + 구강/성도 구조 물리 모델

`#1652`(v3) 위에 스택된 v4 확장. 모든 v4 파라미터는 **옵트인**이고 중립 기본값
(`tract_len_cm=17.5, lip_rounding=0, nasality=0, jitter=0, shimmer=0, wall_loss=0,
formant_nonlinear=false`)에서는 v1/v2/v3 합성과 **바이트 단위로 동일**하다(기존 30/30 무회귀).

## 19. 구강/성도 물리 파라미터

| 파라미터 | 범위(기본) | 물리 모델 |
|---|---|---|
| `tract_len_cm` | 8.5–21.0 (17.5) | `s = 17.5 / tract_len_cm`. 포먼트 F1/F2/F3/F4 **중심과 대역폭**을 같은 `s`로 스케일. 비중립이면 F4 공명기(기본 3400 Hz, BW 240, gain 0.22)가 합류해 4공명기 필터가 된다. 어른 남성 17.5 / 여성 14.1 / 아이 10.8 / 노인 남 17.8 / 노인 여 14.5 cm. |
| `formant_nonlinear` | bool (false) | `m_k = 1 + (s-1)·gamma_k`, gamma = (1.0, 0.92, 0.80, 0.70): F1은 그대로 두고 F2–F4를 압축(짧은 아이 성도에서 F3/F4 과도 상승 방지). |
| `lip_rounding` | 0–1 (0.0) | 실효 성도 길이 `L_eff = L·(1 + 0.12·r_eff)` → `s = 17.5/L_eff`. `r_eff = lip_rounding`(우/오) 또는 `0.6·lip_rounding`(다른 모음): F1–F4를 낮춤. |
| `nasality` | 0–1 (0.0) | 비음 공명(pole) 275 Hz(BW 90) 병렬 공명을 0.80·nasality로 가산, 구강-비강 반공명 노치 1 kHz(BW 260, notch depth 0.55·nasality) 혼합. f0=null 속삭임에도 적용. |
| `wall_loss` | 0–1 (0.0, 프리셋 0.25–0.50) | 연조직 구강벽 손실(강체 쇠파이프 아님): `B_eff = B_scale·(1 + wall_loss·k_band)`, k=(1.0, 0.55, 0.32, 0.20) F1>F2>F3>F4, **중심은 이동 없음**. 추가로 1차 저역통과 고역 감쇠(절단 5.2 kHz → 2.2 kHz, wall_loss 0→1). 비중립이면 F4 합류. |
| `jitter` | 0–0.05 (0.0) | 유성 성문원 전용. 성대 주기마다 N(0,1) 균일 대신 `u∈[-1,1]`로 `T_k = T0·(1 + jitter·u)` (순간 F0 = `f0/T_k`), 위상 연속. `f0=null` 속삭임에는 주기 운동이 없어 무변화. |
| `shimmer` | 0–0.30 (0.0) | 같은 성대 주기마다 진폭 `1 + shimmer·w` (`w∈[-1,1]`). 전용 시드 RNG `seed ^ 0x4A17`으로 결정론 유지. |

- 실측(`아`, voiced f0=120/br=0.3): 성도 21→8.5 cm에서 F1 대역 중심 **672 → 804(17.5) → 994 → 1281 → 1648 Hz**, F2 **1027 → 1249 → 1557 → 2014 → 2511 Hz**, F3 **2116 → 2565 → 3117 → 4043 → 5194 Hz**, F4 **2788 → 4282 → 5659 → 6485 Hz** (기대 중심에서 ±8% 내). 아이(10.8) 비선형: F3 4051→3741 Hz(F2 1944→1885, F4 5509→4877), F1/F2는 그대로.
- `lip_rounding` 0→0.5→1.0 F2 비: **아 1.000/0.975/0.932, 우 1.000/0.927/0.884** (원순 모음에서 더 크게 하향).
- `nasality` 0→0.5→1.0: 저역(220–330 Hz) 비 **0.0023 → 0.1126 → 0.2955**, 노치(850–1150 Hz) 비 **0.0321 → 0.0249 → 0.0158**. 속삭임에서도 저역 비 0.0000 → 0.0278, voicing < 0.25.
- `wall_loss` 0→0.35→0.5→1.0: F1 첨예도(±45 Hz/±22% 대역 비) **0.566 → 0.511 → 0.492 → 0.440**, 고역(3.5–7.8 kHz) 비 **0.0105 → 0.0077 → 0.0069 → 0.0037** (속삭임 고역 비 0.0587 → 0.0265), F1 대역폭 ×2.0 (wall_loss=1).
- `jitter` 0→0.05: 하모닉 voicing coherence 0.660 → 0.062. `shimmer` 0→0.30: 20 ms 블록 RMS CV 0.044 → 0.120.

## 20. 5군집 프리셋 (`--preset all-demographics` / `--age-group`)

| age_group | tract_len_cm | f0_hz | breath_ratio | spectral_tilt | tempo | jitter | shimmer | wall_loss |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `adult_male` | 17.5 | 120.0 | 0.20 | −0.20 (낮은/어두운) | 1.00 | 0.008 | 0.03 | 0.35 |
| `adult_female` | 14.1 | 215.0 | 0.32 | +0.25 (밝은) | 1.00 | 0.010 | 0.04 | 0.35 |
| `child` | 10.8 | 300.0 | 0.10 (맑은 성문) | +0.20 | 1.00 | 0.006 | 0.02 | 0.25 |
| `elder_male` | 17.8 | 112.0 | 0.42 | −0.30 (노화로 어두움) | **1.18** | 0.020 | 0.15 | 0.50 |
| `elder_female` | 14.5 | 180.0 | 0.48 | +0.05 (밝기 감소) | **1.18** | 0.022 | 0.17 | 0.50 |

- `--preset all-demographics --count N`: 5군집 × N = **5N 샘플**. index i는 5군집 모두에서 **같은 seed와 같은 핵심 CV 음절**(DEMO_SYLLABLES 16개: 가/나/다/라/마/바/사/아/자/하/고/구/기/노/도/보)을 공유한다 → 매칭 비교.
- `--age-group <id>`: 단일 군집만. `--whisper`와 조합하면 같은 성도/프리셋 해부 메타를 유지한 채 `f0_hz=null, breath_ratio=1.0` 무성 속삭임으로 생성.
- 개별 해부 CLI 인수(`--tract-len-cm` 등)는 프리셋 값을 덮어쓴다. `--preset all-demographics`와 `--age-group` 동시 지정은 오류(exit 2).
- 라벨: `age_group`, `tract_len_cm`, `lip_rounding`, `nasality`, `jitter`, `shimmer`, `wall_loss`, `formant_nonlinear`, `demographic_index`(+ `--whisper`면 `whisper:true`). sample_id `all-demographics-<group>-<index:04d>`.
- 실측(seed 20261230, count 2): f0 추정 성인남 119.7 / 성인여 213.8 / 아이 298.1 / 노인남 111.9 / 노인여 179.8 Hz; 스펙트럼 중심 아이 1252 > 성인여 1184 > 성인남 795 Hz; 노인 tempo 1.18로 길이 ×1.18; 노인 voicing coherence 하락(남 0.839→0.394, 여 0.602→0.274).

## 21. v4 교차 불변성 실측 — wkhush 5군집 매트릭스 (`results/wkhush_v4_demographics_matrix.json`)

- 로컬 측정: origin/main `3a6458d`의 wkhush **0.3.2 (ABI 4)** 빌드(`zig c++ -O3 -std=c++20 -pthread -ffp-contract=off`), PR #1654(`--ortho`) 미머지라 기본 8밴드 Top-5 토큰 + `--hint-calib`. flags `--shorthand --jsonl --fingerprints --phase0 --fast`.
- 입력: 16 핵심 CV 음절 × 5군집 × 2 seed(20261230/20261231) × voiced/whisper = 320클립(완전 합성, clean, WAV 커밋 0).
- **accepted**: voiced 80/80, whisper 80/80 (그룹별 16/16, active 행 1.00/클립).
- **Top-5 토큰(8밴드, 순서 일치율)**: voiced 교차군집 평균 **0.0875** (같은 성별 성인↔노인: 남 0.1875, 여 0.375; 남↔여 0.3125; **아이↔누구나 0.00**). 그룹 내 다른 seed 일치 0.725 → 하락은 seed 잡음이 아니라 해부 이동 탓.
- **Top-5 집합(상위 5밴드 집합) 일치율**: voiced 평균 **0.631** (남↔여 0.62, 남↔노인남 0.88, 여↔노인여 0.88, 아이 0.50–0.62), whisper 평균 **0.444** (아이↔누구나 **0.00** — 짧은 성도의 F1 1296 Hz가 1021–1397 밴드 경계를 넘어 감).
- **speaker_hint (`--hint-calib`)**: 교차군집 평균 0.013(voiced)/0.063(whisper)로 거의 0 → 서로 다른 군집을 다른 화자 태그로 본다. 단, 그룹 내 다른 seed 끼리도 일치 0.00–0.44(평균 0.175/0.238), 그룹별 고유 hint 7–13/16(기본 6–13) → hint는 클립별 태그이지 안정적인 군집·음절 id가 아니다.
- **강점**: wkhush 검출/수락은 성도·화자 변동에 80/80로 견고; 남↔여↔노인 voiced Top-5 집합 보존.
- **붕괴 지점**: ① 아이(짧은 성도·높은 F1–F4) — voiced 순서 0.00, whisper 집합 0.00. ② 노인 거칠기(jitter/shimmer)·기식·wall_loss — 같은 성별 성인끼리도 순서 0.19/0.38. ③ whisper는 상위 밴드(B5–B7) 순위 불안정으로 voiced보다 집합 일치 하락(0.444 vs 0.631).
- 한계: 물리 대리 합성(사람 녹음 아님) · 잡음(SNR) 조건 미포함 · 기본 Top-5 토큰만(직교 `--ortho` 비트는 #1654 머지 후).

## 22. v4 계약 테스트 (`test_v4_anatomy.py`, 9/9 PASS) + 무회귀

| # | 계약 | 실측 |
|---|---|---|
| 1 | 중립 기본값 v1/v2/v3 바이트 동일·v4 메타 키·범위 검증 | PCM/sha 동일, 검증 9건 |
| 2 | 성도 길이 단조(F1–F4↑)·대역폭 스케일·비선형 F2–F4 압축 | F1 672→1648, F3 4051→3741 |
| 3 | `lip_rounding` F1–F3 하향·원순 모음 강화 | F2 비 아 0.932 < 우 0.884 |
| 4 | `nasality` 저역 공명↑·1 kHz 노치↓·속삭임 유지 | 저역 0.0023→0.2955, 노치 0.0321→0.0158 |
| 5 | **`wall_loss` F1 첨예도↓·고역↓·F1>F2>F3>F4 대역폭 확대** | 첨예도 0.566→0.440, 고역 0.0105→0.0037 |
| 6 | jitter 하모닉 응집 저하·shimmer 블록 CV↑·속삭임 무변·결정론 | voicing 0.660→0.062, CV 0.044→0.120 |
| 7 | 5군집 프리셋·`all-demographics` 결정론·wav 바이트·F0·중심·tempo·노인 차이 | 10샘플, 5/5, F0 119.7–298.1 Hz |
| 8 | 순수 속삭임(f0=null) × 5군집 무회귀 | 10샘플, 최악 voicing 0.0813 |
| 9 | v4 시드 결정론·로컬 공개 안전 마커 0·WAV 0 | hits 0, wav 0 |

- 기존 v1 11/11 + v2 11/11 + v3 8/8 = **30/30 무회귀**, 합계 **39/39 PASS** (`-O` 동일, ASCII 출력). WAV 커밋 0, `public-safety-scan` 0 hits.
- 한계(정직): 물리 대리 합성(실제 사람 성대/음색·조음 결합·자연 운율 아님). 비음 포/노치·연조직 감쇠·jitter/shimmer는 1차 대리 모델이고, 받침 코다·초성 자음 대역은 성도 스케일 대상이 아니며(모음 핵만), `hangul_weighted.py` 11,172 음절 CLI에는 v4 군집 인수를 배선하지 않았다.

---

# v5 — 자음 조음 로커스 전이 + 조음동화(coarticulation) + STT 자연 프리셋

`#1660`(v4) 위에 스택된 v5 확장. 모든 v5 파라미터는 **옵트인**이고 중립 기본값
(`locus_transition=0.0, coarticulate=0.0, vowel_scale=1.0`)에서는 v1–v4 합성과 **바이트 단위로
동일하다**(기존 39/39 무회귀 + 신규 v5 8/8 = **47/47 PASS**).

배경: `.synth-stt-check/REPORT.md`(2026-12-30 일반 STT 6모델 검증)의 1순위 결함 —
① 초성 뒤 F2/F3 포먼트 전이(locus transition) 부재로 STT가 전부 `아`로 인식, ② 음절 간
100 ms 무음 끊김(coarticulation 부재), ③ 짧은 모음 + 평탄 F0 — 을 물리적으로 보강했다.

## 23. 조음 위치별 로커스 전이 (`--locus-transition`, 0–1, 기본 0.0)

모음 핵의 첫 `T` ms 동안 포먼트 F1/F2/F3를 **조음 위치 로커스 → 모음 목표**로
raised-cosine `w(u)=0.5(1−cos(πu))`으로 글라이드한다(블록 40샘플=2.5 ms, biquad 상태 연속).

| 초성 (로커스) | F1/F2/F3 로커스 (성인남 17.5 cm 기준 Hz) | 전이 길이 T (amount 0→1) |
|---|---|---|
| 양순 ㅂ/ㅍ/ㅃ (`bilabial`) | **250 / 800 / 2200** — F1 낮게 시작, F2 하향, F3 낮춤 | 35→65 ms |
| 치조 ㄷ/ㅌ/ㄸ/ㅅ/ㅆ/ㅈ/ㅊ/ㅉ (`alveolar`) | **300 / 1800 / 2600** | 35→65 ms |
| 연구개 ㄱ/ㅋ/ㄲ + 후설 모음 (`velar_back`) | **300 / 1300 / 1300** — velar pinch(F2=F3 수렴) | 35→65 ms |
| 연구개 ㄱ/ㅋ/ㄲ + 전설 모음 (`velar_front`) | **300 / 2150 / 2150** — velar pinch | 35→65 ms |
| 비음 ㄴ (`nasal_alveolar`) | **270** / 1550 / 2600 (저역 비음 머머 로커스) | 20→30 ms |
| 비음 ㅁ (`nasal_bilabial`) | **260** / 900 / 2200 | 20→30 ms |
| 유음 ㄹ (`liquid`) | 320 / 1450 / **2100** — F3 하강 | 25→35 ms |
| ㅇ(묵음)·ㅎ(성문) | 로커스 없음(레거시 경로 그대로) | — |

- 로커스 중심·대역폭은 모음 목표와 같은 성도 스케일(`17.5/L`, lip_rounding, vtln, nonlinear,
  wall_loss)을 따른다. 로커스 대역폭 기준 (120, 150, 200) Hz(F4는 3400 Hz 목표 그대로).
- `amount`는 시작점과 전이 길이를 함께 블렌딩한다: `start = target + amount·(locus − target)`,
  `T = lo + (hi − lo)·amount`. `amount=0`이면 레거시 경로와 바이트 동일.
- **종성 글라이드**: `locus_transition>0`이면 비음 종성(ㄴ/ㅁ/ㅇ)·유음 종성(ㄹ)에서 모음 마지막
  20–30 ms(비음)·25–35 ms(유음)가 종성 로커스(ㄴ 270/1550/2600, ㅁ 260/900/2200, ㅇ 280/1100/2400,
  ㄹ 320/1450/2100 Hz)로 raised-cosine 글라이드하고, 비음 머머에는 ~1 kHz 반공명 노치
  (깊이 0.55·0.5·amount)를 적용한다. 개방 음절(종성 없음)에는 글라이드가 없다.
- 실측(voiced f0=130/br=0.0, 모음 첫 3–28 ms 대역 비): `바` 650–950 Hz **0.0362** vs `다` 0.0056
  vs `가` 0.0023; `다` 1650–1950 Hz **0.0097** vs `바` 0.0001; velar pinch 전설 `기` 1950–2350 Hz
  **0.0134** vs 후설 `구` 0.0006. `locus=0`이면 `바/다/가` 모두 **0.6827**로 동일(단서 0).
- 종성 글라이드 실측: `간` 모음 중간 220–330 Hz 비 0.000 → 끝 25 ms **0.0605**, 1000–1350 Hz 비
  0.1078→**0.0283**; `감` 0.0734(F2 0.1074→0.0731), `강` 0.059(F2 0.1080→0.0771), `갈` 0.105; 개방 `가` 끝 0.0015.
  `locus=0` `간` 끝 저역 0.0042·F2 0.1151(중간 0.1158, 무변화).

## 24. 조음동화와 단어/구절 헬퍼 (`--coarticulate`, `--text "가나다"`)

- `synthesize_text(text, seed, ...)`: 한글 음절 문자열(공백 없음)을 **하나의 클립**으로 합성.
  음절 j는 시드 `seed + j*7`로 `hangul_weighted.build_syllable_spec` 레시피를 그대로 쓴다.
- `coarticulate=0`: 음절 본문(마지막 비영 샘플 + 15 ms)을 **레거시 100 ms 무음**으로 이어 붙인다
  (기존 STT 검증의 단어 조립과 바이트 동일).
- `coarticulate>0`: 인접 음절을 **등가전력(equal-power) 크로스페이드**로 겹친다 — 겹침
  `fade_ms = 12.0 × coarticulate`(프리셋 0.8 → **9.6 ms** = 154샘플), 무음 간격 제거,
  유성 F0는 단어 전체에서 `1 − 0.06·coarticulate·j/(n−1)`만큼 하향(프리셋 0.8 → **4.8%**).
  속삭임(f0=null)은 하향 없음. (초기 24 ms 상한은 프리셋에서 19.2 ms 겹침이 앞 음절 모음·종성을
  과하게 깎아 Whisper small 단어 jCER가 악화 → 12 ms 상한으로 조정.)
- 실측 `가나다`(voiced f0=130, locus 1.0, wall_loss 0.35, vowel_scale 1.32): 가장 긴 저에너지(< −40 dB)
  구간 **145 ms → 45 ms**(남은 45 ms는 `다` 파열 직전 폐쇄), 길이 **1311.8 → 1092.5 ms**,
  F0 [130.0, 130.0, 130.0] → **[130.0, 126.9, 123.8] Hz**.
- CLI `--text "가나다 바나나"`: 공백 토큰 하나가 샘플 하나. `--f0-hz`(0=무성), `--breathy-ratio`로
  음성 조건을 고른다(기본 130 Hz / 0.2).

## 25. `--preset stt-natural`

| 항목 | 값 |
|---|---|
| `locus_transition` | **1.0** (전이 65 ms / 비음 30 ms / 유음 35 ms) |
| `coarticulate` | **0.8** (`--text`에서 크로스페이드 9.6 ms, F0 하향 4.8%) |
| `wall_loss` | **0.35** (F1 대역폭 ×1.35, 고역 감쇠 절단 5.2→4.15 kHz) |
| `vowel_scale` | **1.32** (모음 핵 +32%; 요구 범위 +25~40% 안) |
| text 기본 음성 | f0 130 Hz, breathy_ratio 0.2 (`--f0-hz 0` → `f0=null`, br 1.0) |

- 개별 인수(`--locus-transition`, `--coarticulate`, `--vowel-scale`, `--wall-loss`)는 프리셋 값을 덮어쓴다.
- `--preset stt-natural`만 주면(`--text` 없이) 핵심 CV 16음절(`DEMO_SYLLABLES`)을 한 음절씩 만든다.
- 라벨 기록: `locus_transition`, `locus_place`, `locus_transition_ms`, `coda_locus_transition_ms`,
  `coarticulate`, `vowel_scale` (단일 음절), 텍스트 샘플은 추가로 `kind:"text"`, `text`, `n_syllables`,
  `coarticulate_fade_ms`, `f0_declination`, `syllables[...]`(음절별 시드·f0·vowel_ms·locus).

## 26. v5 STT A/B 실측 (`results/v5_stt_ab.json`, WAV 커밋 0)

- 코퍼스: **단음절 25 + 단어 12 × voiced/breathy/pure_whisper = 111클립**을 v4 OFF(중립 기본값,
  commit `845e49d`)와 v5 ON(`--preset stt-natural`)으로 **같은 시드**로 각각 합성 → 222클립
  (16 kHz mono WAV, 앞 300 ms + 뒤 500 ms 무음, 로컬 전용). v4 클립은 `.synth-stt-check`의
  기존 검증 코퍼스와 WAV 바이트 동일함을 확인(같은 시드·같은 조립).
- 엔진: sherpa-onnx `zipformer-korean-2024-06-24`(int8, greedy) · faster-whisper `small`
  (CTranslate2 int8, beam 5, `temperature=0.0` 고정 — 기본 temperature fallback 목록은
  저신뢰 클립에서 샘플링이 섞여 같은 WAV에도 출력이 16/99 바뀌어, A/B는 결정론 greedy로 측정) ·
  whisper.cpp `large-v3-turbo q4_0`(pywhispercpp, greedy, `language=ko`).
- 점수: **exact** = 정규화(공백·문장부호 제거) 완전 일치, **jCER** = 자모 레벤슈타인 ÷ 정답 자모 수.

| 엔진 | 조건 | 종류 | n | v4 OFF exact | v5 stt-natural exact | v4 jCER | v5 jCER | v4 empty | v5 empty | v4 환각 | v5 환각 |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| sherpa-onnx 한국어 zipformer | voiced | syllable | 25 | 8.0% (2) | 8.0% (2) | 0.680 | 0.887 | 12% | 16% | 0% | 0% |
| sherpa-onnx 한국어 zipformer | voiced | word | 12 | 0.0% (0) | 0.0% (0) | 0.759 | 0.814 | 25% | 42% | 0% | 0% |
| sherpa-onnx 한국어 zipformer | breathy | syllable | 25 | 4.0% (1) | 4.0% (1) | 0.667 | 1.027 | 32% | 12% | 0% | 4% |
| sherpa-onnx 한국어 zipformer | breathy | word | 12 | 0.0% (0) | 0.0% (0) | 0.653 | 0.882 | 17% | 25% | 8% | 8% |
| sherpa-onnx 한국어 zipformer | pure_whisper | syllable | 25 | 0.0% (0) | 0.0% (0) | 0.980 | 1.087 | 84% | 84% | 0% | 0% |
| sherpa-onnx 한국어 zipformer | pure_whisper | word | 12 | 0.0% (0) | 0.0% (0) | 0.967 | 0.967 | 92% | 67% | 0% | 0% |
| **sherpa-onnx 한국어 zipformer** | **ALL** | **ALL** | 111 | **2.7% (3)** | **2.7% (3)** | **0.781** | **0.964** | 43% | 40% | 1% | 2% |
| faster-whisper small | voiced | syllable | 25 | 0.0% (0) | 4.0% (1) | 1.000 | 0.893 | 100% | 64% | 0% | 0% |
| faster-whisper small | voiced | word | 12 | 0.0% (0) | 0.0% (0) | 1.040 | 0.868 | 42% | 17% | 8% | 17% |
| faster-whisper small | breathy | syllable | 25 | 0.0% (0) | 12.0% (3) | 0.940 | 0.813 | 88% | 48% | 0% | 4% |
| faster-whisper small | breathy | word | 12 | 8.3% (1) | 0.0% (0) | 0.716 | 0.599 | 8% | 0% | 0% | 8% |
| faster-whisper small | pure_whisper | syllable | 25 | 0.0% (0) | 0.0% (0) | 1.000 | 0.967 | 100% | 88% | 0% | 0% |
| faster-whisper small | pure_whisper | word | 12 | 0.0% (0) | 0.0% (0) | 0.948 | 0.770 | 75% | 17% | 0% | 17% |
| **faster-whisper small** | **ALL** | **ALL** | 111 | **0.9% (1)** | **3.6% (4)** | **0.955** | **0.844** | 78% | 49% | 1% | 5% |
| whisper.cpp large-v3-turbo q4_0 | voiced | syllable | 25 | 4.0% (1) | 8.0% (2) | 1.633 | 1.800 | 8% | 0% | 24% | 28% |
| whisper.cpp large-v3-turbo q4_0 | voiced | word | 12 | 16.7% (2) | 0.0% (0) | 0.963 | 0.854 | 0% | 0% | 25% | 17% |
| whisper.cpp large-v3-turbo q4_0 | breathy | syllable | 25 | 4.0% (1) | 8.0% (2) | 1.347 | 1.567 | 4% | 4% | 16% | 16% |
| whisper.cpp large-v3-turbo q4_0 | breathy | word | 12 | 16.7% (2) | 0.0% (0) | 0.600 | 0.820 | 0% | 0% | 17% | 25% |
| whisper.cpp large-v3-turbo q4_0 | pure_whisper | syllable | 25 | 4.0% (1) | 8.0% (2) | 0.913 | 1.020 | 0% | 0% | 8% | 16% |
| whisper.cpp large-v3-turbo q4_0 | pure_whisper | word | 12 | 0.0% (0) | 0.0% (0) | 0.804 | 0.802 | 0% | 0% | 17% | 50% |
| **whisper.cpp large-v3-turbo q4_0** | **ALL** | **ALL** | 111 | **6.3% (7)** | **5.4% (6)** | **1.133** | **1.256** | 3% | 1% | 17% | 23% |

**솔직한 해석**:
- **좋아진 것**: Whisper small은 v5에서 빈 출력(음성을 '음성 아님'으로 판정)이 **78% → 49%**, 단음절
  빈 출력 96% → 67%로 크게 줄고 단음절 exact **0% → 5.3%**(breathy 12.0%), 전체 jCER 0.955 → 0.844.
  whisper.cpp turbo도 단음절 exact **4.0% → 8.0%**(voiced/breathy/pure_whisper 모두 4%→8%: `다`·`아`·`자`).
  turbo voiced/pure_whisper 단어 jCER도 개선(0.963→0.854, 0.804→0.802)되고 `고양이`→`고야기`, `감사`→`가사`(pure_whisper)처럼
  거의 맞는 출력이 나온다.
- **안 좋아진 것 / 무변**: sherpa zipformer는 exact 2.7% 무변, jCER 0.781 → 0.964로 **악화**(로커스·전이를
  '짜/쫙/진짜' 같은 파찰음·경음으로 인식). turbo 단어 exact는 **11.1% → 0%** (v4의 `사과`·`감사` 정확 일치 소실;
  ㅅ 계열이 `자`로 읽힘), 전체 exact 6.3% → 5.4%, 환각 17% → 23%. small 단어 exact도 2.8% → 0%.
- **결론**: v5는 '아' 포화·빈 출력 문제는 완화했지만 **word-level exact는 아직 v4보다 개선되지 않았다**.
  일반 STT가 요구하는 성문 파형(고역 하모닉)·VOT·운율·자연 포먼트 통계는 여전히 부족하다. 원인별 분리 실험은
  로컬 탐색으로만 수행(커밋 0): `coarticulate=0`(100 ms 간격 유지)일 때 small 단어 jCER 0.705 vs 0.8일 때 0.745,
  `wall_loss=0`도 ㅅ→사 회복 없음, turbo words는 여전히 0% — 수치는 탐색적(단일 시드·온도 0 greedy).

## 27. v5 계약 테스트 (`test_v5_locus.py`, 8/8 PASS) + 무회귀

| # | 계약 | 실측 |
|---|---|---|
| 1 | 중립 v5 기본값 바이트 동일(레거시 경로)·v5 라벨 키·범위 검증(6건) | PCM/sha 동일 |
| 2 | 로커스 표 방향(양순 800·치조 1800·연구개 pinch 1300/2150·비음 250–300·유음 F3↓)·전이 길이 35–65/20–30/25–35 ms·amount 블렌딩 | 표 중심 일치 |
| 3 | 실측 모음 초입 F2 전이 방향: `바` 0.0362 vs `다` 0.0056, `다` 고역 0.0097 vs `바` 0.0001, `기` 0.0134 vs `구` 0.0006, `locus=0` 평탄(0.6827 동일) | 방향·수렴 확인 |
| 4 | 비음/유음 종성 글라이드: `간` 꼬리 저역 0.000→0.0605·F2 0.1078→0.0283, `갈` 0.105, 개방 `가` 0.0015, `locus=0` 무변화 | 30/35 ms |
| 5 | `--coarticulate` 경계 연속성: 최장 저에너지 구간 **145→45 ms**, 길이 1311.8→1092.5 ms, F0 [130,130,130]→[130,126.9,123.8], 등가전력 크로스페이드 산술, coarticulate=0은 100 ms 간격 레이아웃 | PASS |
| 6 | `--text` 결정론·CLI(`--preset stt-natural --text ... --wav`) JSONL/WAV 바이트 동일·whisper(`--f0-hz 0`) 무성·`--text` 없으면 16 CV·비한글/무성+br≠1 은 exit 2 | 2토큰→2샘플 |
| 7 | `stt-natural` 값(locus 1.0·coarticulate 0.8·wall_loss 0.35·vowel_scale 1.32, +25~40% 범위)·모음 실측 신장비 1.32 | PASS |
| 8 | v5 속삭임 voicing 최악 0.0331 < 0.25 · 결정론 · `results/v5_stt_ab.json` 스키마(엔진≥2, 엔진별 222행, 칸별 25/12) · 공개 안전 마커 0 · WAV 0 | hits 0, wav 0 |

- 기존 v1 11/11 + v2 11/11 + v3 8/8 + v4 9/9 = **39/39 무회귀**, 합계 **47/47 PASS** (`-O` 동일, ASCII 출력, 로컬 약 8 s).
- `scripts/public-safety-scan.sh experiments/wkhush-phys-whisper-synth` → **0 hits**; WAV 파일 0.
- 한계(정직): 로커스 값은 자연 발화 LPC 측정이 아닌 문헌 대표값 기반 대리 모델, 전이 1개 구간(raised-cosine)으로 협화음·
  VOT·성문 파형 미모델. STT A/B는 단일 시드·111클립·temperature 0 greedy 측정이며 통계적 신뢰구간은 없다. `hangul_weighted.py`
  CLI에는 v5 인수를 배선하지 않았고(스펙 키로는 동작), v4 5군집과 v5 프리셋 조합은 미배선이다.

