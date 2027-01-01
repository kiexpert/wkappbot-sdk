# wkhush 음절 t₀ (Syllable T-zero) — Event-Triggered Onset FFT · Mixed Guard Band

갱신: 2026-12-29 KST — `wkhush` C++20 코어(`experiments/wk-shorthand-cpp/`)에 주인님 지시
`[#8034] 허싀에 위상제로 적용하시오` · `[#8087] 정렬ㄱ` · `[#8098] 실험수 기본으로 승격하삼`을 반영한 검수 PR 리포트다.

> **한 줄 요약**: 확정된 음절 온셋(승인 음절 1개당 정확히 1회)에서만 512-pt 전대역 FFT 1회를 돌려
> **음절 t₀ (Syllable T-zero, 공통 위상 0 시작 원점, ms)**, **IPC(위상 정합도)**, **mixed_guard(혼합 보호 구간)**,
> **`aligned_residual`(t₀ 영점 정렬 `φ_aligned[k] = wrap(φ[k] + 2π·k·t₀/N)` 뒤 정렬 잔차, rad)**,
> **`onset_fft_count`** 를 낸다. 3,600초 스트림에서 `onset_fft_count == accepted == 4,909`(ratio 1.000),
> 힙 할당 0, overflow 0, 추가 **µs/onset ≈ 7–12 µs**(호스트). 기본 `--shorthand --jsonl`(8키)·패리티 **972/972**·기존 221/0 계약 테스트는 100% 불변이다.
> 이 지표들은 **실험 기본 지표로 승격**되어 `bench stress` / `bench phase0` / `bench capi` / `wk_phase0_contract_test` 출력에 기본 ON으로 들어간다.

---

## 1. 무엇을 만들었나

| 요소 | 정의 |
|---|---|
| **음절 t₀ (Syllable T-zero)** | 음절 온셋이 공통 위상 0에서 출발한 시각. 온셋 512-pt FFT 위상의 인접 빈 차이 `Δφ[k]=φ[k+1]−φ[k]` 를 에너지 가중 원형 평균해 선형 기울기를 얻고, 창 안 원점 `d` 샘플 → `t0_ms = (W+d)/16`(스트림 시각 ms). |
| **Event-Triggered Onset FFT** | θ-PLL + Lattice가 음절 온셋을 확정한 순간(승인 음절 1개당 정확히 1회)에만 512-pt 전대역 Hann FFT 1회. 매 10 ms hop FFT(초당 100회)를 온셋 수(초당 3–6회)만큼으로 줄이는 설계의 이벤트 트리거 경로. 기본 경로의 8밴드 에너지용 hop FFT·패리티는 그대로 보존. |
| **`ipc` (phase coherence, 0..1)** | 확정된 IPC 연구 스칼라와 같은 정의: `|mean_{k∈P} exp(j(φ[k+D]−φ[k]))|`, `D=2`, `rel=0.08`, `min_pairs=3`, `floor −55 dBFS`, `k∈[2,250)`. |
| **`mixed_guard` (0..1)** | Mixed Guard Band: 추정한 t₀ 위상 모델에서 크게 벗어나는 대역의 에너지 비중. `φ_aligned[k]=wrap(φ[k]+2π·k·t₀/N)` 정렬 뒤 공통 위상 `φ₀`(에너지 가중 원형 평균) 대비 잔차 `|wrap(φ_aligned[k]−φ₀)| > π/6`(30°) 인 고에너지 빈의 에너지 비중. |
| **`aligned_residual` (rad, 0..π)** | 음절 t₀ 영점 정렬 잔차의 에너지 가중 평균: `Σ m_k²·|wrap(φ_aligned[k]−φ₀)| / Σ m_k²`. 추정 불가 시 π(3.142). |
| **`onset_fft_count`** | 실제 수행한 Event-Triggered 온셋 FFT 횟수. 승인 음절 수와 정확히 같음(`ratio=1.000`)을 테스트로 증명. |

### 계산 단계 (온셋당 FFT 1회 · 고정 버퍼 · 힙 할당 0 · 실시간 LLM 0)

1. θ-PLL 경계 프레임(20 ms, `bf = fi−1`, 절대 샘플 `[320·bf, 320·bf+320)`) 중심의 512 샘플 창
   `[320·bf−96, 320·bf+416)` 을 롤링 링 버퍼(`audio_ring_`, 4096)에서 복사 → Hann(512) → `fft512`(기존 FFT 재사용, 재발명 0).
2. `mag[k]=|S[k]|`, `phi[k]=atan2(im,re)`. `mx=max mag`. 고에너지 빈 `mag[k] ≥ 0.08·mx`(`k∈[2,250)`).
3. **IPC**: `D=2, min_pairs=3` 페어의 단위 phasor 평균 크기.
4. **음절 t₀**: 페어 `(k,k+1)` 의 `Δφ[k]=arg(S[k+1]·conj(S[k]))` 를 가중 `w_k=mag[k]·mag[k+1]` 원형 평균
   → `θ=atan2(Σ w sinΔφ, Σ w cosΔφ)` → `d = (−θ·N/2π) mod N` → `t0_ms=(W+d)/16`.
5. **t₀ 영점 정렬**: `φ_aligned[k] = wrap(φ[k] + 2π·k·d/N)` (스트림 절대 시각 t₀=W+d 기준의 `wrap(φ_global[k]+2π·k·t₀/N)` 와 동일).
   `φ₀ = arg Σ m_k²·e^{jφ_aligned[k]}`.
6. **잔차**: `r_k = wrap(φ_aligned[k]−φ₀)`, `aligned_residual = Σ m_k²|r_k|/Σ m_k²`, `mixed_guard = Σ_{|r_k|>π/6} m_k²/Σ m_k²`.
7. 무음/단일 순음/저에너지(`frame dBFS < −55`)는 `valid=false`: `t0_ms=0, ipc=0, mixed_guard=1, aligned_residual=3.142`.

### 음절 t₀ 정렬의 시간 이동 불변 (계약 테스트 ③)

같은 임펄스를 창 안에서 `Δt` 만큼 이동하면 `φ[k]` 는 `−2π·k·Δt/N` 만큼 변하고 `t₀` 는 정확히 `Δt` 만큼 움직이므로

```
φ_aligned[k] = wrap(φ[k] + 2π·k·t₀/N)   →   이동 전후 완전히 같음 (같은 원점 φ₀)
```

실측: +1 ms(16 샘플) · +2 ms(32 샘플) 이동에서 `dt0 = 1.000000 / 2.000000 ms`(오차 < 1e-14),
`max|wrap(φ_aligned,shift − φ_aligned,base)| = 3.3e-13 / 5.0e-13 rad`, `aligned_residual = 0.000`.
이동 전 원시 위상은 `−2π·k·Δt/N` 만큼 다른데도 정렬 후 같은 원점으로 수렴함을 함께 검사한다.

---

## 2. CLI / C ABI 계약

### `--phase0` (ASCII 영문 플래그 전용, `--jsonl` 필수, 기본 OFF)

- `wkhush --shorthand --jsonl --phase0` → 기본 8키 뒤에 `t0_ms`, `ipc`, `mixed_guard`, `aligned_residual` 4키(스칼라만, 고정 소수·비유한값 0 보정).
- `--fingerprints`(12키)·`--self-echo`(4키)와 조합 시 각각 그 뒤에 붙는다(8 → +self 4 → +fp 12 → +phase0 4).
- 비음절 행(`rejected`/`echo_suppressed`/`tempo_hint`/`self_voice`/`ended`)은 온셋 FFT를 하지 않으므로 네 키가 `0.0/0.000`.
- stderr 둘째 줄 `wkhush-phase0: onset_fft=<n> syllables=<accepted> ratio=<n/accepted>`.
- `--phase0` without `--jsonl` → exit 2, stdout 0 B(fail-closed). 무플래그 실행·8키 스키마·패리티 972/972 100% 불변.

예시 행:

```json
{"seq":0,"ts_ms":360,"source":"wk-shorthand","kind":"syllable","track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,"status":"active","t0_ms":350.0,"ipc":0.785,"mixed_guard":0.736,"aligned_residual":1.489}
```

### C ABI (ABI 3, append-only)

- `WkCapiEvent` 끝에 `double t0_ms, ipc, mixed_guard, aligned_residual`.
- `WkRunnerConfig` 끝에 `int32_t phase0` (기본 0).
- `WkRunnerStats` 끝에 `int64_t onset_fft_count`.
- `wk_pipe_set_phase0(pipe, 1)` / `wk_pipe_phase0_enabled(pipe)` / `wk_runner_set_pipe_phase0(h, 1)` (기존 `--fingerprints` 패턴과 동일).
- C# 미러(`bridges/csharp/WkShorthandNative.cs`) 필드·`AbiVersion = 3` 갱신. `WkPipeConfig`(20 B)는 불변.
- CLI 버전 `0.3.0`.

### 실험 기본 지표로 승격 (#8098)

| 출력 | 기본 ON 지표 |
|---|---|
| `wk_shorthand_bench stress` | main/baseline 모두 `phase0=true`: `onset_fft_count`, `onset_fft_ratio`, `ipc_mean`, `mixed_guard_mean`, `aligned_residual_mean`, `t0_ms_mean` + stdout 한 줄(기존 필드 유지) |
| `wk_shorthand_bench phase0` | 3,600초 스트림 off/on 페어: `us_per_onset`, `us_per_onset_total`, `heap_allocs_during_steps`, `theta_overflow`, 위 지표 + PASS/FAIL |
| `wk_shorthand_bench capi` | `phase0=1`로 C ABI 이벤트 4스칼라 유한·범위 검사, `onset_fft_count == accepted` 일치, mean 지표 출력 |
| `wk_shorthand_bench all` | `default_metrics` 목록 + `phase0` 섹션 포함 |
| `wk_phase0_contract_test` | 위 5지표 전부 기본 출력 + `--out` JSON |
| **보존** | `wkhush --shorthand --jsonl` 스키마 v1(8키) · `--fingerprints` 20키 · `--self-echo` 12키 · `parity` 경로(phase0=false) · 패리티 972/972 · `wk_wkhush_contract_test` 221/0 |

---

## 3. 실측 (x86_64 Linux, zig c++ 0.17.1 `-O3 -std=c++20 -pthread -ffp-contract=off`, 2026-12-29)

### 3.1 단위 — 합성 임펄스 / 시작음 / 혼합

| 입력 (512 샘플 창) | IPC | mixed_guard | aligned_residual | t0_ms |
|---|---:|---:|---:|---|
| 순수 임펄스 d=100 / 255 / 300 / 400 (W=1000) | 1.000 | 0.000 | 0.000 | (1000+d)/16 정확(오차 ≤0.02 ms) |
| 순수 온셋 클릭(2 kHz 1주기 8샘플, d=256) | 1.000 | 0.013 | 0.041 | 16.250 (무게중심 260/16) |
| 임펄스 + 5 ms 지연 반사(0.6) | 0.847 | **0.823** | 1.538 | 16.801 |
| 임펄스 + 440 Hz 배경 사인(0.06) | 0.990 | **0.454** | 0.472 | 15.992 |
| 화이트 노이즈(0.2 RMS) | 0.227 | 0.865 | 1.481 | 15.947 |
| 무음 / 440 Hz 단일 순음 | 0.000 | 1.000 | 3.142(π) | 0.000 (valid=0) |

- 순수 임펄스: `φ_aligned[k]` 가 고에너지 전 대역에서 `φ₀` 로 붕괴(max 편차 1.4e-13 rad).
- 지연 반사·배경 사인은 mixed_guard 와 aligned_residual 을 함께 올린다(깨끗한 임펄스 대비).

### 3.2 음절 t₀ 정렬 시간 이동 불변

| 이동 | Δt0 (ms) | 오차 (ms) | max\|Δφ_aligned\| (rad) | aligned_residual |
|---|---:|---:|---:|---:|
| +16 샘플 (+1 ms) | 1.000000 | 5.3e-15 | 3.3e-13 | 0.000 |
| +32 샘플 (+2 ms) | 2.000000 | 8.9e-15 | 5.0e-13 | 0.000 |

### 3.3 Runner + pipe 계약 (C ABI)

| 입력 | hop | accepted / 활성 음절 행 | onset_fft_count | ratio |
|---|---:|---:|---:|---:|
| `train_clean` (24음절) | 866 | 24 / 24 | **24** | 1.000 |
| `train_tau140` (에코 11, raw 35) | 866 | 23 / 23 | **23** | 1.000 |

- `train_tau140` 에코 11행의 phase0 4키는 모두 0(온셋 FFT 미실행).
- phase0 ON/OFF 행의 기본 8키 값은 바이트 동일. 기본 OFF `onset_fft_count == 0`.
- `reset()` 후 `onset_fft_count` 가 새 스트림에서 다시 `accepted` 와 일치(24/24).
- `--phase0 --fingerprints` = 8 base + 12 fp + 4 phase0 키(24키).

### 3.4 3,600초 스트레스 (N=5, echo=1, 360,000 hop, 2.2초 합성 루프)

| 항목 | 실측 |
|---|---:|
| accepted | 4,909 |
| `onset_fft_count` | **4,909** (ratio **1.000**) |
| 힙 할당(step 루프 중, operator new 카운터) | **0** |
| θ deque overflow / 크래시 | 0 / 0 |
| elapsed (phase0 ON) | ~1.53–1.58 s (≈2,300× 실시간) |
| elapsed (phase0 OFF) | ~1.47–1.54 s |
| **µs/onset (추가분 = ON−OFF / onset)** | **≈ 7–12 µs** (실행 회차 변동) |
| µs/onset (전체 예산) | ≈ 320 µs/onset |
| ipc_mean / mixed_guard_mean / aligned_residual_mean | 0.726 / 0.763 / 1.323 rad |

- `bench phase0 --seconds 3600` PASS, `bench stress` main/baseline 모두 PASS, `bench capi` ABI v3 PASS.
- `wk_phase0_contract_test`: **71 checks, 0 failed → PASS**.

### 3.5 기존 회귀 · WASM

| 검사 | 결과 |
|---|---|
| `wk_wkhush_contract_test` | **221 checks, 0 failed → PASS** |
| `wk_self_voice_contract_test` | **38 checks, 0 failed → PASS** |
| `tests/test_wkhush_cli.py` | **188 checks, 0 failed → PASS** (기존 172 + `--phase0` 16) |
| `wk_pipe_contract_test --dir` / `wk_jni_contract_test` / `wk_reset_carry_test` / `check_pipe_fixtures.py` | 105/0 · 14/0 · PASS · 82행 errors 0 |
| 파이썬 기준본 패리티 (`compare_parity.py`) | **36런 × 27필드 = 972/972, mismatched 0** |
| `build_wasm.sh` | OK — `wk_shorthand_bench.wasm` 176,613 B (172.5 KiB), `_os` 160,977 B, reactor 110,311 B |
| Node 24 `node:wasi` `all` | exit 0 · `[capi] ABI v3 ... PASS` · stress/phase0 3600s PASS(wasm 2.07 s, µs/onset 18.1) |

---

## 4. 파일

| 파일 | 변경 |
|---|---|
| `experiments/wk-shorthand-cpp/lattice_runner.hpp` | `fft512` 자유 함수화(동일 코드), `Phase0Analyzer`(고정 버퍼·힙 0), `LatticeConfig.phase0`, `WkEvent.t0_ms/ipc/mixed_guard/aligned_residual`, `LatticeMetrics.onset_fft_count`, 승인 음절 emit 직전 `apply_phase0` 1회 |
| `experiments/wk-shorthand-cpp/wk_shorthand_capi.h/.cpp` | ABI 3 필드 append, `phase0` config 매핑, `onset_fft_count` 통계, `wk_runner_set_pipe_phase0` |
| `experiments/wk-shorthand-cpp/wk_shorthand_pipe.h/.cpp` | `--phase0` 4키 append(고정 소수 포맷), `wk_pipe_set_phase0`/`wk_pipe_phase0_enabled` |
| `experiments/wk-shorthand-cpp/tools/wkhush_cli.cpp` | `--phase0` 파싱·검증(`--jsonl` 필수)·pipe 연결·stderr `wkhush-phase0:` 요약, 0.3.0 |
| `experiments/wk-shorthand-cpp/bench.cpp` | `stress` 기본 phase0 지표, `phase0` 명령(off/on µs/onset), `capi` phase0 검사, `all` `default_metrics`+`phase0` 섹션 |
| `experiments/wk-shorthand-cpp/tests/test_phase0_contract.cpp` | 신규 계약 테스트 71검사(①②③④ + 시간 이동 불변) |
| `experiments/wk-shorthand-cpp/tests/test_wkhush_cli.py` | ABI 3 기대, `--phase0` 16검사, `--help` 확인 |
| `experiments/wk-shorthand-cpp/build.sh` · `CMakeLists.txt` | `wk_phase0_contract_test` 타깃 |
| `experiments/wk-shorthand-cpp/bridges/csharp/WkShorthandNative.cs` | ABI 3 미러 |
| `experiments/wk-shorthand-cpp/README.md` · `PLATFORMS.md` · `wasm/README.md` | 음절 t₀(Syllable T-zero) 절, 실험 기본 지표 승격 명시, 크기·ABI 갱신 |
| `experiments/wk-shorthand-cpp/results/wkhush_phase0_contract.json` · `wkhush_phase0_bench.json` | 실측 JSON |

---

## 5. 정직한 한계

- `t0_ms`·`ipc`·`mixed_guard`·`aligned_residual` 은 **합성 임펄스/온셋/반사/사인/노이즈** 단위 테스트와
  `train_clean`·`train_tau140`·3,600초 합성 스트림에서만 검증한 **진단 스칼라**다. 실제 사람 음성(FLEURS 등)의
  잔차 분포·오플래그율·인식률 영향은 이번 PR에서 측정하지 않았다.
- 합성 모음(`train_clean` 등)은 위상이 무작위인 지속 하모닉이라 t₀가 경계 창 중심(≈이벤트−10 ms)으로,
  `mixed_guard` 는 0.35–0.99로 나온다 — 이는 "첫 어택의 임펄스성" 신뢰도이지 음절 인식 정답이 아니다.
- 3,600초 스트레스는 2.2초 합성 루프 반복이며 실제 1시간 녹음이 아니다. `µs/onset` 은 호스트 x86_64 수치이고
  모바일(ART)에서는 미측정이다.
- 기본 경로의 8밴드 에너지용 10 ms hop FFT 는 패리티 보존을 위해 그대로 남아 있다. "전대역 FFT = 음절 수"는
  **옵트인 온셋 정밀 분석 경로**의 횟수(`onset_fft_count`)에 대한 것이다(향후 hop FFT 제거 실험의 기반).
- `--phase0` 는 `--jsonl` 필수이며, JSONL 스키마 v1(8키)과 패리티 972/972, 기존 계약 테스트는 무변경으로 보존한다.


---

## 6. FIXME — 실제 사람 음성 후속 검증 (2026-12-29, v0.3.1)

담당 스킬: `wkhush-syllable-tzero-3stage-signature-20261229` (관련: `appbot-dictation-speaker-rhythm-noise-tokens`). 원래 #1541의 합성 실험 한계와 별도의 후속 실측이다. [실측 PR 댓글](https://github.com/kiexpert/wkappbot-sdk/pull/1541#issuecomment-8179570770).

공개 Linux x64 배포본 `wkhush-v0.3.1`, archive SHA256 `586655e5bdf84fe071e0567b212fe59d5dcaa445c8e68adbde79d0a5e65329c3` 검증 완료. 기술 강연 실제 발화 6개(720초, 36 조건 × 3회 출력 동일), 의회도서관 공개저작권 보컬/반주 역사 음원 405개(실제 4250.973초, 여백 포함 4331.773초, 6회 순서/시간 오류 0).

| 지표 | 1× | 1.5× | 2× |
|---|---:|---:|---:|
| 기술 발화 baseline 음절 후보 | 2558 | 1975 | 1590 |
| 기술 발화 lattice 음절 후보 | 1417 | 1051 | 832 |
| baseline t₀ 자기일관성 F1 (1× 기준, 50ms) | — | 0.7377 | 0.5632 |
| lattice t₀ 자기일관성 F1 (1× 기준, 50ms) | — | 0.5754 | 0.3771 |
| 보컬 baseline 음절 후보 | 20715 | 15192 | 11242 |
| 보컬 lattice 음절 후보 | 4017 | 3381 | 3056 |

기술 발화 1× lattice 약 0.709초, 보컬/반주 1× lattice 4.222초. 1× 보컬 lattice 후보 4017개 중 3793개가 단일 speaker hint 79에 집중. 영어 자막 142개 구간 중 lattice 후보 존재율은 141/142, 142/142, 141/142. 자막 구간 후보 존재율은 CER/WER가 아니고, t₀ 자기일관성도 독립 onset 정답에 대한 정확도가 아니다. 화자 hint 편중은 실제 화자 ID/분리 결과가 아니다. 합성 테스트·모바일 실측과 혼동 금지.

- **FIXME / 실전 고속 t₀:** 배속별 reject 원인을 분리하고 독립 사람이 표기한 onset과 비교하여 true-onset recall, precision, boundary error를 측정할 것. baseline/lattice paired evaluation과 별도 held-out rate/recording으로 검증. 음절 첫 상승 정보 보존 및 반사·잡음과의 구분을 우선한다.
- **FIXME / 화자 hint 편중:** 동일 화자와 상이 화자, 발성/속삭임/노래, 반주·실내 반사와 속도 변화 패널을 독립 구성해 false merge/split 및 latency를 검증할 것. 기존 트랙, 실시간 소팅·병합과 실제 화자 JOIN 경로를 유지한다.
- **FIXME / DB 승격:** CLI 최종 어휘 출력 및 독립 정답 미확보. 관측은 태그가 있는 후보만 보존하고 정답 적중수/lexical DB 승격 금지. 실제 Fold의 실행/인식 수치는 별도.

공개 입력: [FOSDEM Rust systems](https://archive.fosdem.org/2025/schedule/event/fosdem-2025-5088-lessons-from-rewriting-systems-software-in-rust/), [Rust for Linux](https://archive.fosdem.org/2025/schedule/event/fosdem-2025-6507-rust-for-linux/), [CCC crypto](https://media.ccc.de/v/39c3-how-to-minimize-bugs-in-cryptography-code), [LOC opera](https://citizen-dj.labs.loc.gov/loc-jukebox-opera/use/), [LOC popular](https://citizen-dj.labs.loc.gov/loc-jukebox-popular/use/). 원음, 가사, 개인 데이터를 저장소에 추가하지 않는다.

---

## 7. 관련 연구 — 무성 속삭임의 공명 변화와 화자 지속 단서 (2026-12-29)

일반 발성에서 성대의 주기적 진동이 전달하는 단서가 무성 속삭임에는 없지만, 난류 호기가 성도 공명을 자극하므로 비교 가능한 발음 정보가 남는다. 성대/성도와 관악기 공명 관계는 [Wolfe et al. (2009)](https://doi.org/10.2976/1.2998482), 속삭임 조음 차이는 [Kinematics (2024)](https://doi.org/10.1159/000536001), 무성 분절 단서와 지속시간은 [Discriminative segmental cues (2023)](https://www.sciencedirect.com/science/article/pii/S0095447023000128)에 근거한다. 화자마다 다른 공명 척도는 [Anikin et al. (2024)](https://doi.org/10.3758/s13428-023-02288-x), 속삭임 화자 구별의 장기 필터 변화는 [Vestman et al. (2018)](https://doi.org/10.1016/j.specom.2018.02.009)에 관련된다. F0가 없거나 위상 정합이 낮다는 이유만으로 유효 음절을 제외하지 않는다. 단기 공명 모양 변화와 장기 화자 힌트를 분리하는 방식은 이번 후속 가설이며, 논문들이 우리의 분리 알고리즘이나 정확도를 검증한 것은 아니다.

[후속 실험 및 문헌](../../../experiments/wkhush-breath-review/LITERATURE.md) · [재현 보고서](../../../experiments/wkhush-breath-review/README.md): 실제 무성 중국어 4쌍에서 탐색 후보 19→52, 출렁이는 합성 바람 오검출 11/20→0/20. 새 일정 공명 오검출 3/30과 일반음성 후보 개수 변동 때문에 운영 적용은 보류한다. t₀ 독립 경계 정확도·한국어 CER·세션 내 익명 화자 false merge/split·실시간 지연을 별도 검증한다.

---

## 8. 악기 t₀ 위상잔차 탐정 가설 및 검증 (2026-12-29)

기존 감쇠 울림의 예측 복소 위상/크기와 실제 관측의 차이를 새로운 에너지 입력의 단서로 사용한다. 새 입력이 역위상이라면 전체 관측 에너지는 감소할 수 있다. 위상잔차, 양의 스펙트럼 변화, 트랙 지속성 및 반사음 증거는 상호보완적이며 어떤 단일 단서도 필수 조건이 아니다. [Bello 등(2004)](https://doi.org/10.1109/LSP.2004.827951)와 [Dixon(2006)](https://www.dafx.de/paper-archive/details/_kscRgr98aSFW4l-j1YJuA)은 음악 onset의 복소예측/위상 변화 선행연구다. 인간 청각피질의 onset-edge 부호화는 [Oganian & Chang(2019)](https://pmc.ncbi.nlm.nih.gov/articles/PMC6957234/), 저주파 신경위상에 나타나는 음향 변화 및 시간 예측은 [2020년 연구](https://pmc.ncbi.nlm.nih.gov/articles/PMC7567874/)를 참고한다. 신경활동 위상과 음향 파형 위상은 별개다.

[악기 t₀ 실험·재현 절차](../../../experiments/wkhush-breath-review/PHASE-NOVELTY-ONSET.md): 독립 악기 패치 10개+모의 공명, 첫상승 F1 42.38%→정규화 복소잔차72.34%. 역위상 주입 에너지 중앙값 −18.42dB, 첫상승 0/12→잔차12/12. 신규 전자악기 17개 적응형 F1 84.24% vs flux82.27%; 합성악기9개는 잔차 단독70.38% vs 적응57.14%라 운영 승격 금지. C++ 고정저장 스칼라 코어 4,020프레임 패리티, 인과 prefix 1,100 검사, FFT 제외 약12µs/프레임 VM. 35ms 겹침은 대역별 후보가 추가 포착하더라도 오검출이 증가한다. 6개 대역을 6개 음원으로 단정하지 않는다. 독립 사람 온셋 정답, 한국어/속삭임, 반주 실제 분리, 기기 지연 검증이 남아 있다.

담당 스킬: `wkhush-syllable-tzero-3stage-signature-20261229` 및 howto/ref. 기존 첫상승·θ-PLL·IPC·트랙과 DB 보존. 실험 링크를 따라 재현하고 태그 후보만 유지하며, 독립 검증 없이 표준 또는 배포로 승격하지 않는다.

---

## 9. 속삭속기 우선 합격 조건 / 가혹 시험 (2026-12-30)

주인님 지시: 허쉬는 속삭속기 엔진이다. 무성대 발화·공명 모양·음절 리듬을 우선하며 성대음과 악기 위상은 보조 증거다. 위상 정합성이 낮으면 배제한다는 규칙을 금지한다. [악기 가혹 시험](../../../experiments/wkhush-breath-review/PHASE-HARD-STRESS.md): 새로운 음표144개/24 패치(패치 ID 22개는 전 시험과 중복), 576조건, 완전 미사용 패치4개 별도96조건, 모의336조건. 전체 F1은 flux61.27% vs 적응형58.79%; 최악3x+반사+0dB F1 44.8→55.45%, FP50→2지만 신규 패치 F1은 대역 보조40.35%로 저조. 실제 악기 혼합 C++ 패리티14,448프레임 통과. 실전 승격 금지.

[무성 속삭임 가혹 시험](../../../experiments/wkhush-breath-review/WHISPER-PHASE-HARD-STRESS.md): 실제 Expresso dev 76속삭임/61같은문장 일반발성(전 test utterance와 불일치, 4개 화자그룹 동일), 1,096조건, 실제 비언어 호흡9개. 깨끗한 속삭임 복소잔차 단독은 문장 진입76/76, 후속 후보0, 호흡 섞이면 진입0/76. 3x+0dB 호흡+반사에서 대역보조는 배경대조와 겹치지 않는 120ms 진입50/76, 기존 상승40/76. 실제 main C++ CLI 3설정 동일 입력에서 깨끗한 진입120ms12/76,350ms71/76. 문자 출력0으로 단어/음절 정답률 미측정. 초기에 UNKNOWN 후보를 즉시 전달하고 확정은 별도 경로로 처리할 것이라는 가설, 독립 실제 경계 정답과 기기 검증 필요. 기존 구조/DB 유지. 무성대음 우선 검증을 후속 트랙의 필수 회귀 조건으로 명시한다.


---

## 10. 공명 상태 전이와 모든 리듬 티영의 후보 트래커 (2026-12-30)

[공명 전이 실험](../../../experiments/wkhush-breath-review/RESONANCE-TRANSITION-TRACKS.md): 총에너지 일정한 합성 전이 96건에서 기존 상승 0/96, 엄격한 상대 대역 분포 탐지 96/96. 반사 포함 96/96, 0dB 잡음에서는 19/96로 하락(완화형 95/96, 오탐 증가). 실제 속삭임 음원 76개 인위적 접합부에서는 상승10/76, 엄격형61/76. 자연 음절 정답률 아님. 480 causal prefix 검사 통과.

기존 main C++ lattice에 모든 에너지·공명·리듬 후보 입력을 임시 주입: 1024 상한 설정, 자연 속삭임 최대57트랙, cap 초과0. 후보 무조건 확정은 비언어 호흡 26→217건, 정적 모의음 0→165건. 외부 후보만으로 확정하지 않는 실험은 호흡28/정적0, 자연 속삭임 확정474→376으로 기존 결과에도 영향. 합성 전이 후보94/96을 검출하지만 외부 단독은 확정0. 60초 매 10ms 강제 입력 3000개 후보 중 최대101트랙, cap0; 1024 동시 실행 실증은 아님. 기존 경로 비훼손, 별도 후보 상태와 독립 확인 증거가 필요. 직접음 및 반사음 추적 수명 분리, 잔차 증거에 따른 echo TTL 조절은 후속 검증 가설. 속삭토큰 DB 및 실전 코드 변경 없음.


## 11. 실전 후보 및 증거 기반 에코 수명 가혹 검증 (2026-12-30)

[실전 속삭임 검증](../../../experiments/wkhush-breath-review/LIVE-WHISPER-CANDIDATE-STRESS.md): v0.3.2 실전 C ABI 후보 트래커 활성/비활성 비교 1,507조건, 3,816초, 기존 이벤트 16,106개 전부 동일, peak68 cap0. 120ms clip-entry -50dBFS76/76, -65dBFS59/76, -65dBFS+echo63/76, 3x+0dB 호흡+echo73/76(배경 대조와 겹치지 않는 후보45/76). 자연 음절 정확도 아님. 비언어 호흡9개 634후보, 기존 확정26 동일. 추론·DB 미변경. [에코 수명 검증](../../../experiments/wkhush-breath-review/ECHO-TTL-HARD-STRESS.md): 실제 C ABI 후보 8,139, 112모의 음원/613초. 적응320+280ms vs 고정2초 트랙점유 시간78.8%, 불필요 수명96.5% 감소, 직접음 오분류14→3, 지연 고립 반사145건 중0건 태깅. 부모 일치268/803로 제거 승격 부적격. 잠복 장기 꼬리와 독립 확인 연구 필요. 64 정확 재실행, 64 prefix 검증. 공간인지 및 보조기구 응용은 별도 검증 과제이며, 음향 정보만으로 이동 안전 보장 금지.


## 12. 속삭임 약음 및 환경잡음 임계치 (2026-12-30)

[독립 실제 속삭임·환경잡음 검증](../../../experiments/wkhush-breath-review/WEAK-FLOOR-ADAPTIVE-STRESS.md): 실제 25개 독립 음원에서 -75dB 진입 3→18→25/25, 고정 민감도 증가에 따른 배경 후보 부작용. 최근 2초 100ms 최소 에너지 평균×2는 고정 개선보다 속삭임 시작을 1–3개 더 놓쳤다. 환경 파라미터와 미해석 태그 우선, 강제 차단 금지. 발음합성 1,120건의 독립 3개 모음 변형 Top1 0→2/18, 동일 원음 1개만 개선, 실제 음절 정확도 일반화 미확인. 운영 코드/원본 DB 보존.
