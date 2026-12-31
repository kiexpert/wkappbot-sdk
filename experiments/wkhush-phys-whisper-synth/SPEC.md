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
```

- `--out-dir`에 `labels.jsonl` 작성. `--wav` 시 샘플별 WAV도 작성(커밋 금지).
- `--snr-db`는 세 프리셋 모두에 배경 노이즈를 섞는다.
- v3: `--preset whisper-multitempo`(순수 무성 속삭 × tempo 0.7/1.0/1.5, `--count N` → 3N 샘플),
  `--legacy-coda`(v2 코다 바이트 동일).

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
