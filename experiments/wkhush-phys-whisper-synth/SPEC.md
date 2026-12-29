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
```

- `--out-dir`에 `labels.jsonl` 작성. `--wav` 시 샘플별 WAV도 작성(커밋 금지).
- `--snr-db`는 세 프리셋 모두에 배경 노이즈를 섞는다.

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
