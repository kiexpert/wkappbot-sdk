# Impulse Phase Lock (IPC) — 3단 물리 시그니처([3] 모음성 지속 v2) 실측 벤치

전대역 위상 정합도(IPC, 10 ms 프레임당 1스칼라)로 **타격음(킥·타건·클릭)을 지우는 전담 트랙**을 페어드 벤치로 측정한 연구 프로토타입.
프로덕션 코드·기존 실험 코드·`rank15-public-syllables-v2.bin`·`WK15OBS2` 무변경, LLM 0, 호스트 CPython 3.12 / NumPy 2.5.4 전용 수치.
전체 리포트: `docs/research/dictation-impulse-phase-lock-20261229/impulse-phase-lock-report.md`

## 핵심 결과 (한 줄)

- IPC는 **타격음과 파열음 모두에서 1에 가깝다**(합성 파열음 시작 구간 83.3%가 IPC ≥ 0.9, test clean 활성 프레임 15.3% ≥ 0.9).
  물리 인사이트("타격은 시작원점에서 전대역 위상 정렬")는 확인됐고, 그래서 **IPC 단독(A)·2단 보호(B)를 경계 마스크로 쓰는 것은 기각**.
- 드럼 지문(`codec_lib.beat_fingerprint`, z ≥ 9)은 **Δtempo 힌트 게이트로만** 유지(실사람 비트 믹스 Δtempo 오경보 90.8% 감소).
- **3단 물리 시그니처 `[3]`을 에너지 지속 → 모음성 지속(포먼트/저역 에너지비 ≥ 1.0, 추가 FFT 0)으로 강화**하면:

| 대상 (test) | n | all3 구(에너지 [3]) | **all3 v2(모음성 [3])** |
|---|---:|---:|---:|
| 파열 음절 normal (고립) | 60 | 83.3% | **81.7%** |
| 파열 음절 whisper | 60 | 83.3% | **73.3%** |
| 타격 고립 — 비트(킥·스네어·하이햇) | 114 | 60.5% | **0.0%** |
| 타격 고립 — 타건 / 클릭 | 62 / 61 | 27.4% / 0.0% | **16.1% / 0.0%** |
| 타격 in 믹스 0 dB — 비트 (킥) | 547 (158) | 24.7% (31.6%) | **1.8% (1.9%)** |
| 타격 in 믹스 0 dB — 타건 | 291 | 20.6% | **13.7%** |
| 타격 in 믹스 0 dB — 클릭 | 296 | 25.0% | **15.5%** |

→ 파열 : 믹스 타격 분리율 **3.3–4× → 5.3–45×**. 타건·클릭의 믹스 잔여분은 40–100 ms 창에 뒤따르는 **화자 모음** 때문(정직한 한계).
R0 자기상관은 킥 꼬리(52–62 Hz 감쇠 사인)가 모음보다 더 주기적이어서(dev 중앙 0.648 vs 0.51) 기준에서 기각.
새 `[3]` 판정: 40–100 ms(`[t0+4, t0+10]`) 창에 `dB10 ≥ −45 dBFS` 이면서 `Σ|S[k]|²(312–3375 Hz) / Σ|S[k]|²(31–281 Hz) ≥ 1.0`인 10 ms 프레임 하나 이상(문턱·규칙은 dev에서만 고정, test 1회 평가).

## 파일

| 파일 | 내용 |
|---|---|
| `ipc_core.py` | IPC 피처(numpy `ipc_track`/`ipc_frame`, 순수 Python `ipc_scalar`, `IpcStream`) + 무인자 셀프테스트 PASS |
| `run_bench.py` | 페어드 벤치(패널 생성 → dev 스윕 → test 평가 → 3단 시그니처 v2·지연) → `results-impulse-phase-lock.json` |
| `results-impulse-phase-lock.json` | 전체 수치(schema `impulse-phase-lock-v2`; `[3]` 모음성 + 구 에너지 `[3]` 병기) |
| `ingest_pool.py` · `pool-ingest-impulse.json` | 공유 `main_pool.sqlite` 적재(origin `IMPULSE_PHASE_LOCK`, 멱등; 114,575행 유지) |

커밋되지 않는 것: `work/panel.sqlite`(실험 PCM 868건, 78 MB), `main_pool.sqlite`, dev 전용 탐색 스크립트(`dev_align.py`, `dev_roc.py`, `dev_stage3*.py`, `explore_ipc*.py`).
`run_bench.py`는 같은 체크아웃의 형제 `experiments/*`(`rhythm-bezier-pll`, `speech-sep-light`, `rank15-round10`, `song-score-codec`, `audio-tokens-v2`, `real-human-stream-remix`)와 로컬 데이터 캐시(`rank15-round8/work/r8_base.sqlite`, `rhythm-bezier-pll/work/rhythm_samples.sqlite`, `real-human-smoke/data/real_human.sqlite`, `rank15-round10/work/vad_model.json`)를 요구한다(`IPL_R8_BASE`·`IPL_RHYTHM_SAMPLES`·`IPL_FLEURS_DB` 환경변수로 경로 대체 가능).

## 재현

```
cd experiments/impulse-phase-lock
python3 ipc_core.py        # self-test PASS
python3 run_bench.py       # ~170 s → results-impulse-phase-lock.json, work/panel.sqlite
python3 ingest_pool.py     # main_pool.sqlite INSERT OR IGNORE (멱등: 재실행 시 0행)
```

## 다음 확장 설계 (주인님 스티어링, 미구현)

### 혼합 보호 구간 — Mixed Guard Band (`t₀` 위상 0 원점 역추정 잔차)
첫 상승음 프레임의 복소 스펙트럼 `S[k]`에서 전대역 공통 시작 원점 `t₀`를 역추정한다(선형 위상 어택이면 `φ[k] ≈ φ₀ − 2π·k·t₀/N`; IPC phasor 평균 각도·대역 위상 기울기 → 에너지 가중 원형 평균). 그 `t₀` 예측 위상과 실측 위상의 잔차 `r_k = wrap(φ[k] + 2π·k·t₀/N − φ₀)`가 크게 벗어난 대역은 **잔향·타 화자·배경 간섭이 섞인 혼합 대역**으로 플래그한다. 추가 FFT 0(IPC와 같은 STFT·phasor 루프 재사용).
보호 운용: 플래그 대역은 **가중치 감쇠(w_k↓) 또는 보류(hold)** — IPC·모음성 비율·에너지 판정을 clean 대역 가중으로 계산하고, 프레임의 혼합 비율이 높으면 결정을 보류한다. 겹친 대역만 빠지므로 40–100 ms 창의 화자 모음(타건·클릭 잔여분)을 "같은 어택의 지속"으로 오판하지 않는다.
검증 계획: 고립/믹스 타격·깨끗한 모음의 `t₀` 잔차 분포(사전 문턱) → 가중 IPC·모음성 비율의 all3 변화 → 잔향·타화자 혼합 검출률·오플래그율.

### Event-Triggered Onset FFT (전대역 정밀 FFT 실행 횟수 = 감지된 음절수)
매 10 ms(초당 100회) 전대역 FFT 대신, 싼 스트림(에너지 dB·VAD/θ-PLL)으로 **`closure → burst` 음절 온셋 순간(초당 3–6회)**을 감지한 그 프레임에서만 **정밀 전대역 FFT 1회 + `t₀` 위상 0 원점 / 혼합 보호 구간 검사 1회**를 수행한다 → 전대역 FFT 실행 횟수가 **감지된 음절수와 일치**, **~20–30× 연산 절감**.
IPC·모음성 비율은 원래 온셋 순간 1프레임(+40–100 ms 지속 확인 1–2프레임)만 보므로 정합성 손실 없이 같은 판정을 기대한다. 온셋 감지 누락률·트리거→판정 지연은 다음 실험에서 실측.
