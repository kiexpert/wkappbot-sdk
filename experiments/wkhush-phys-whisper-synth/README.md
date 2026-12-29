# wkhush-phys-whisper-synth — 약한발음·무성·기식 물리 속삭 합성기

`wkhush` 약한발음 강화·미세조정·평가용 **결정론적 물리 `source-filter` 속삭임 합성기**와
정답 라벨 JSONL 생성기다. Python 표준 라이브러리만 사용(외부 패키지 0), 오디오 바이너리
커밋 0, 기존 프로덕션 코드 무변경.

> ⚠️ **한계**: 실제 인간 음색이 아니다. 하모닉/대역 노이즈 음원 + 3개 모음 포먼트
> 공명기로 만든 물리 대리 데이터이며, 경계·비율·강화 학습용 정답 라벨이다. 음성 인식기
> 또는 자연 발화 측정 t₀가 아니다.

## 파일

| 파일 | 설명 |
|---|---|
| `phys_whisper_synth.py` | 합성기 + 3 프리셋 + 라벨 JSONL/CLI (stdlib only) |
| `test_phys_whisper_synth.py` | 계약 테스트 11종 (인자 없이 실행, 약 1.3 s) |
| `SPEC.md` | 신호 모델, 라벨 정의, 프리셋 범위, 계약 실측치, 한계 |
| `README.md` | 이 문서 |

## 빠른 실행

```bash
# 계약 테스트 (무인자, Windows script-selftest에서도 그대로 실행)
python test_phys_whisper_synth.py

# 라벨만 생성 (labels.jsonl)
python phys_whisper_synth.py --preset breathy_voiced --count 8 --seed 20261230 --out-dir out

# 세 프리셋 모두 + WAV + 배경 저역 노이즈 10 dB
python phys_whisper_synth.py --preset all --count 8 --seed 20261230 --out-dir out --wav --snr-db 10
```

- 무인자 실행은 사용법을 출력하고 exit 0(Windows CI no-arg 가드).
- `--wav`로 만든 `.wav`는 커밋하지 않는다.
- 같은 `--seed`는 바이트 단위로 같은 WAV·JSONL을 만든다.

## 프리셋

| 프리셋 | 핵심 | 라벨 특징 |
|---|---|---|
| `breathy_voiced` | 유성 음절 안에 성문 기식 겹침 | `f0_hz` 100–200, `breath_ratio` 0.35–0.75 |
| `pure_whisper_no_f0` | 성대음 0, 순수 무성 속삭임 | `f0_hz = null`, `breath_ratio = 1.0` |
| `weak_consonant_t0` | 약한 초성/종성 파열 + 상수에너지 전이 + 선택 SNR 노이즈 | `equal_rms = true`, `strength` weak/ultra_weak |

모든 샘플 라벨(JSONL) 필수 키: `t0_ms`, `closure_ms`, `burst_ms`, `vowel_ms`,
`f0_hz`, `breath_ratio`, `strength`, `vowel`, `consonant_class`, `equal_rms`, `seed`.
자세한 필드·타임라인 정의는 `SPEC.md`.

## 계약 테스트 실측 (고정 시드 픽스처)

```
[PASS] test_pure_whisper_no_f0
[PASS] test_whisper_all_vowels_voiceless
[PASS] test_breathy_voiced_highband_monotonic
[PASS] test_equal_rms_transition
[PASS] test_weak_consonant_three_stage
[PASS] test_strength_ladder
[PASS] test_coda_weak_burst
[PASS] test_background_noise_snr
[PASS] test_label_schema_and_presets
[PASS] test_dataset_write_and_jsonl
[PASS] test_seed_byte_determinism
SUMMARY: 11/11 PASS
```

| 계약 | 실측 |
|---|---|
| ① `pure_whisper_no_f0` F0=0 (voicing score) vs 유성 | 0.0486 vs 0.9641 (F0 추정 120.3 Hz); 7개 모음 최악 0.0957 |
| ① 무성 저역(60–300 Hz) 비율 급감 | voiced −11.75 dB → whisper −48.76 dB (**−37.02 dB**) |
| ① 무성 포먼트 피크 보존 | 1226.6 Hz (F2 1200), prominence 22.1 dB, F1 밴드 27.4% |
| ② `breathy_voiced` 고역(3.5–7.8 kHz) 기식비 단조 증가 | 0.0 → 0.01344 → 0.03416 → 0.05272 → 0.06312 (`breath_ratio` 0.0/0.35/0.55/0.75/1.0) |
| ③ `equal_rms` 전이 RMS 편차 (40 ms 블록, 6개) / 반쪽 RMS 차 | **0.153 dB** / 0.147 dB (< 0.5 dB) |
| ③ 전이 반쪽 Hellinger(24 밴드 200–7800 Hz) vs 정지 대조 | **0.7049** (wkhush strict 0.32 초과) vs 0.1061 |
| ④ 약한 자음 3단 (closure/burst/aspiration RMS, burst 첫 1 ms 배율, 기식 램프) | 0 / 0.0199 / 0.0133, 2.33×, 2.12× |
| ⑤ 강도 ladder burst/모음 비 | 0.70 / 0.25 / 0.10 (normal/weak/ultra_weak) |
| ⑥ 종성 폐쇄 무음 + 약한 coda burst / 모음 비 | 0.0119, 0.15 |
| ⑦ 배경 저역 노이즈 SNR 10 dB | 추정 10.33 dB, <500 Hz 비율 0.94 |
| ⑧ 라벨 스키마·프리셋 범위·JSONL 왕복·WAV 헤더 | PASS |
| ⑨ 동일 시드 바이트 결정론 (PCM·라벨·WAV·JSONL) | PASS |

- `equal_rms` 편차는 40 ms 블록 기준(wkhush 512-point ≈ 32 ms 프레임 규모). 20 ms
  직사각 프레임은 6 kHz 대역 노이즈의 내재 변동 때문에 ~0.5 dB 표준편차를 갖는다.
- `wkhush` 바이너리 연동 스모크는 넣지 않았다(이 폴더 단독으로 완결, CI 빌드 산출물 불필요).

## CI 메모

- 이 실험 루트는 `research-selftest-routing.mjs` 라우팅 테이블에 등록하지 않았다.
  미등록 `.py`는 `script-selftest.yml` / `script-selftest-artifact.yml`(windows-latest)이
  변경 커밋의 스크립트를 인자 없이 직접 실행한다 → 두 스크립트 모두 무인자 exit 0,
  출력 ASCII, `-O` 동일.
- 외부 패키지 0이라 setup 단계가 필요 없다.

## 관련

- 이슈 #1432 (WkHush 추적), PR #1613 (whisper resonance / breath segmentation probe)의
  합성 대조군과 같은 24 log 밴드(200–7800 Hz) Hellinger 지표를 사용한다.
- `wkhush` C++ 코어(`experiments/wk-shorthand-cpp/`)와 프로덕션 코드는 변경하지 않는다.
