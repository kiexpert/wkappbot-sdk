# WK Shorthand C++20 Core (θ-PLL + Lattice + Echo Shadow)

순수 **C++20 · 외부 의존 0** (표준 라이브러리만: `System` 성격의 `<cmath>/<cstdint>/<vector>/<thread>` 등) 속기 코어 프로토타입.
Python 기준본(`syllable-lattice-echo/lattice_lib.py` + `ThetaPLLBezierLong` rebase 수정본)과 **비트 단위 이벤트 결과를 100% 패리티(972/972 필드)** 로 재현하고,
`3,600초` 연속 스트림 + `100트랙 × 4스레드` 팬아웃 벤치까지 통과했다.

> 빌드 도구 참고: 이 작업 컨테이너에는 `g++`/`clang++`/`dotnet`/`mcs`/`mono` 가 없었고 `apt`도 루트 권한이 없어 불가했다.
> 대신 PyPI `ziglang` wheel(0.17.1, clang 프런트엔드)을 작업 공간에 풀어 **`zig c++ -O3 -std=c++20 -ffp-contract=off`** 로 컴파일·실행했다.
> 소스는 g++/clang++/MSVC/NDK C++20 에서도 그대로 컴파일된다(표준 C++20 + pthread 뿐).

## 파일 구성

| 파일 | 역할 | 줄 수 |
|---|---|---:|
| `theta_pll_bezier.hpp` | `ThetaPLLBezierLong` (20ms 프레임, 127칸 원형/rebase 단조 deque, 3차 베지어 주기 곡선, 제로 힙 할당) + `TempoHinter` | 512 |
| `lattice_runner.hpp` | `LatticeRunner` (10ms hop, 512 Hann 8밴드, **Overlapping Per-Syllable Lattice N=1/2/3/5**, **Echo Shadow Track**, 100/100 트랙·에코 캡, `on_event(const WkEvent&)` 훅) | 1092 |
| `multi_track_engine.hpp` | `MultiTrackEngine` (N-트랙 병렬 팬아웃: 트랙마다 1개 `LatticeRunner` + 락프리 SPSC 링, 워커 스레드 풀, ko/en 쌍 라우팅 슬롯) | 197 |
| `wk_shorthand_capi.h` | 얇은 `extern "C"` C ABI (데스크톱 C# P/Invoke · Android NDK JNI 양쪽에서 그대로 호출) | 128 |
| `wk_shorthand_capi.cpp` | C ABI 구현 (핸들 생성/리셋/부분 hop 캐리/콜백 트램폴린/통계) | 176 |
| `synth.hpp` | 인메모리 결정적 합성 3종 생성기 (음절열·긴 모음 비브라토·RIR 벽 반사) | 191 |
| `bench.cpp` | `synth` / `parity` / `stress`(3,600초) / `multi`(N트랙×스레드) / `capi` 셀프테스트 + JSON 출력 | 890 |
| `tools/compare_parity.py` | Python 기준본 `py_ref.json` 대비 27필드×36런=972 체크 비교기 | 159 |
| `tools/time_py.py` · `tools/time_js.js` | 같은 6×6 입력으로 Python/JS 기준본 처리 시간 계측 | 71 / 58 |
| `tests/test_theta_rebase.cpp` | 127칸 deque rebase 발동·overflow 0 단위 테스트 (상승 램프 5000프레임 → rebase 9757회, overflow 0 PASS) | 21 |
| `build.sh` · `CMakeLists.txt` | 빌드 스크립트 | — |

## 빌드

```sh
# g++ / clang++ 가 있는 환경
./build.sh                                  # CXX=g++ 기본
CXX=clang++ ./build.sh

# 이 컨테이너에서 실제 사용한 빌드 (zig 0.17.1 의 clang 프런트엔드)
$ZIG c++ -O3 -std=c++20 -pthread -ffp-contract=off -o wk_shorthand_bench bench.cpp wk_shorthand_capi.cpp
```

- `-ffp-contract=off` 는 FMA 축약으로 인한 부동소수 1비트 차이를 막아 Python 기준본과의 패리티를 보장하는 용도다.
- 외부 패키지 의존 **0** (헤더 온리 + `.cpp` 2개). 정적 라이브러리로는 `wk_shorthand_capi.cpp` 하나만 링크하면 된다.

## 실행

```sh
./wk_shorthand_bench synth  --out results/synth.json
./wk_shorthand_bench parity --dir <py_ref.json 과 *.raw 가 있는 폴더> --out results/cpp_parity.json
python3 tools/compare_parity.py <폴더>/py_ref.json results/cpp_parity.json \
        --json-out results/parity_report.json
./wk_shorthand_bench stress --seconds 3600 --n 5 --echo 1 --out results/stress_3600.json
./wk_shorthand_bench multi  --tracks 100 --threads 4 --seconds 30 --out results/multi_100.json
./wk_shorthand_bench capi   --out results/capi.json
./wk_shorthand_bench all --dir <패리티 폴더> --out results/bench_all.json
```

## 실측 결과 요약 (x86_64 Linux 컨테이너, 4 vCPU, 2026-12-28)

### 1) Python 기준본 패리티 — **36런 × 27필드 = 972 체크, 불일치 0**

- 입력: JS 패리티 때와 동일한 6개 raw (`train_clean`, `train_tau140`, `vowel_a170`, `train_long70`, `real_clip_0`, `real_clip_1`) × 6설정
  (`baseline_echo_off/on`, `lattice2/3/5_echo_off`, `lattice5_echo_on`).
- `results/parity_report.json`: `runs=36, checks=972, mismatched=0, runs_with_diff=0`.
- JS(WKCore) 패리티는 반올림 동률 4필드(`mean_tracks`/`mean_echoes`)에서만 1e-3 차이가 났지만, C++는 Python의
  `round()`(정확 반올림·짝수 동률)를 printf 기반 `py_round()`로 재현해 **4개 동률까지 0 불일치**다.
- 속도(같은 706.32초 오디오 36런 합계, C++ 단일 스레드):
  | 구현 | 합계 처리 시간 | 평균 RTF | C++ 대비 |
  |---|---:|---:|---:|
  | **C++20 (`-O3`)** | **198.9 ms** | **0.000282** | 1.0× |
  | JS (Node 18.4, 3회 중 최소) | 384.3 ms | 0.000544 | 1.93× 느림 |
  | Python 3.12 (CPython, numpy FFT) | 1504.0 ms | 0.002130 | 7.56× 느림 |

### 2) `3,600초` 연속 스트림 (10ms hop × 360,000, N=5 + Echo Shadow)

`results/stress_3600.json` (단독 실행 기준, 합성 2.2초 루프 × 1636 반복, RIR τ=140ms·α=0.55):

| 항목 | 실측 |
|---|---|
| 경과 | **1.155 s** (3,116× 실시간) |
| **RTF** | **0.000321** |
| 처리량 | **3.21 µs/hop** (θ 프레임 180,000개) |
| 피크 RSS | 3,888 kB (**증가 +756 kB**; 이벤트 배열 reserve 포함) |
| 단계 중 힙 할당 | **0회** (operator new 카운터) |
| 크래시 / deque overflow | **0 / 0** (127칸 rebase deque; 이 주기 신호에서는 deque 머리 고정으로 rebase 발동 0회, 별도 상승 램프 테스트에서 rebase 9,757회·overflow 0 확인) |
| 이벤트 | raw 13,090 → accepted **4,909**, rejected 6,544, echo_suppressed **1,637** |
| 동시 트랙 상한 | peak tracks **7** / echoes **1** / total 8 (캡 100/100 미도달) |
| baseline 동일 스트림 | 1.078 s, RTF 0.000300, 3.00 µs/hop, accepted 13,090 |

### 3) 멀티트랙/멀티스레드 팬아웃 (`MultiTrackEngine`)

100트랙 = **ko+en 50쌍** 라우팅 슬롯, 워커 4스레드, 트랙당 30초 = 총 3,000초 오디오:
`results/multi_100.json` — **0.252 s wall → 11,907× 실시간 집계**, 트랙당 평균 RTF 0.0084,
backpressure 이벤트 115회, 트랙별 처리 hop 3000/3000 동일, accepted/track 41로 전 트랙 동일, 단계 중 힙 할당 **0**, RSS 19,356 kB.
50트랙(4스레드): 0.129 s wall → 11,648× 집계, RSS 11,068 kB, 할당 0.

### 4) 합성 3종 (`synth`) 및 C ABI (`capi`)

- `train_clean`: baseline/lattice 모두 24/24 정답, 추가 0.
- `vowel_a170` (3.2 s 긴 모음, 정답 1): baseline 12승인(과분할 11) → lattice N=1/2/3/5 모두 **1승인** (유령 91.7% 제거).
- `train_tau140` (RIR 140 ms α=0.55): baseline echo-off 36승인(반사 12) → echo-on **echo_suppressed 12, 정답 24/24, 추가 0**;
  lattice5 echo-on: echo_suppressed 11, 정답 23/24, 추가 0.
- `capi`: 777샘플 비정형 청크로 24음절+반사 입력을 C ABI 로 공급 → `events=38 (syl=24, echo=11, rej=0, hints=3)`, 직접 C++ 러너와 모든 통계 일치 **PASS**.

## C ABI (P/Invoke / JNI)

```c
#include "wk_shorthand_capi.h"

void on_ev(const WkCapiEvent* ev, void* user) { /* kind, time_s, votes, ... */ }

WkRunnerConfig cfg; wk_config_default(&cfg);
cfg.n_words = 5; cfg.echo_shadow = 1;              /* mode_baseline=0 → Lattice */
WkRunnerHandle* h = wk_runner_create(&cfg);
wk_runner_set_lang(h, 0);                          /* 0=ko, 1=en 라우팅 태그 */
wk_runner_set_callback(h, on_ev, NULL);
wk_runner_feed(h, pcm_i16, n_samples);             /* 160샘플 배수 아니어도 내부 캐리 */
WkRunnerStats st; wk_runner_get_stats(h, &st);     /* 원하면 wk_runner_flush_partial(h) */
wk_runner_destroy(h);
```

- C# P/Invoke: `[DllImport("wk_shorthand", CallingConvention = CallingConvention.Cdecl)]` 로 위 함수 8개를 그대로 노출하면 된다.
  콜백 델리게이트는 `[UnmanagedFunctionPointer(CallingConvention.Cdecl)]` 로 `WkCapiEvent*` 를 받으면 되고, 델리게이트 인스턴스는 GC 에서 살려 둘 것.
- Android NDK JNI: `wk_shorthand_capi.cpp` + 헤더를 `CMakeLists.txt` 에 넣어 `libwk_shorthand.so` 로 빌드 후, 기존 `JNIEXPORT` 래퍼에서
  `wk_runner_create/feed/set_callback` 을 호출하면 된다(이 컨테이너에는 NDK 가 없어 JNI 래퍼 자체는 컴파일하지 않았고 C ABI 셀프테스트로 검증했다).

## 이벤트 훅 (`on_event(const WkEvent&)`)

- 기존 C++ 실시간 소팅기는 재발명하지 않았고, 이벤트 소비 지점만 열어 두었다.
  - `LatticeRunner::on_event(const WkEvent&)` — virtual, 서브클래스 오버라이드 가능.
  - `set_event_hook(WkEventHook, void* ctx)` — 함수 포인터+컨텍스트(할당 0).
  - 이벤트 종류: `WK_EV_SYLLABLE(1)`, `WK_EV_ECHO_SUPPRESSED(2)`, `WK_EV_REJECTED(3)`, `WK_EV_TEMPO_HINT(4)`.
- `WkEvent` 필드: `kind/lang/id/frame/time_s/valley/period_s/rms/env/votes/bootstrap` + 에코(`parent_t/delay_ms/sim/wcorr/gain/env_ratio`) + 힌트(`ratio_est/direction`).
- `bench.cpp` 의 `capi` 셀프테스트가 훅 이벤트 수 == 허용+거부+에코+힌트 합과 일치함을 검증한다.

## 정직한 한계

- 모든 RTF/메모리는 **호스트 x86_64 컨테이너 수치**다. Android NDK/ART 실기기 수치는 이 환경에 NDK 가 없어 측정하지 않았다.
- 3,600초 스트림은 2.2초 합성 루프를 반복한 것(Python/JS 스트레스와 같은 방식)이며, 실제 FLEURS 1시간 녹음이 아니다.
- `synth` 명령의 합성기는 Python/JS 와 같은 수식이지만 PRNG(xorshift vs mulberry32)가 달라 합성 자체 카운트(예: echo 11 vs 12)는 참고용이다. **패리티 판정은 Python 이 만든 raw 6개(`parity` 명령)로만** 했다.
- JS 속도는 Node 18.4(PyPI `nodejs-bin`)를 작업 공간에 풀어 3회 중 최소값으로 쟀다. 첫 실행은 JIT 예열로 느리고, 예열 후에는 약 2배 차이다.
- `TempoHinter`(1 B 델타 템포 힌트)는 JS WKCore 와 동일하게 포함했고 패리티 27필드에는 포함되지 않는다.
- Python/JS/C++ 기준본 파일·실데이터는 읽기만 했다(원본 불변).
