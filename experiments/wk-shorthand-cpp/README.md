# WK Shorthand C++20 Core (θ-PLL + Lattice + Echo Shadow)

> **공식 명칭: `WK-Hush 1024`** — **Wisdom Kernel Hush Shorthand 1024 Tracker** · 위즈덤커널 허쉬 속삭속기 1024 트래커
> 문서 표기만 바뀐다: `wkhush`는 CLI 실행 파일 이름으로 그대로 두고, 코드·C ABI·CLI 플래그·테스트는 변경하지 않는다.
> 1,024트랙 실측 근거(`main` 머지 #1581, carries #1579): x86_64 4 vCPU 호스트에서 **1,024트랙 × 30초 = 30,720초** 오디오를 4스레드 **5.080 s wall(6,048× 집계)** · peak RSS **151.6 MB** · 루프 중 힙 할당 0.

순수 **C++20 · 외부 의존 0** (표준 라이브러리만: `System` 성격의 `<cmath>/<cstdint>/<vector>/<thread>` 등) 속기 코어 프로토타입.
Python 기준본(`syllable-lattice-echo/lattice_lib.py` + `ThetaPLLBezierLong` rebase 수정본)과 **비트 단위 이벤트 결과를 100% 패리티(972/972 필드)** 로 재현하고,
`3,600초` 연속 스트림 + `100트랙 × 4스레드` 팬아웃 벤치까지 통과했고, `1,024트랙` 동시 포화 스트레스(단일/4스레드)도 실측했다.

> 빌드 도구 참고: 이 작업 컨테이너에는 `g++`/`clang++`/`dotnet`/`mcs`/`mono` 가 없었고 `apt`도 루트 권한이 없어 불가했다.
> 대신 PyPI `ziglang` wheel(0.17.1, clang 프런트엔드)을 작업 공간에 풀어 **`zig c++ -O3 -std=c++20 -ffp-contract=off`** 로 컴파일·실행했다.
> 소스는 g++/clang++/MSVC/NDK C++20 에서도 그대로 컴파일된다(표준 C++20 + pthread 뿐).

## 파일 구성

| 파일 | 역할 | 줄 수 |
|---|---|---:|
| `theta_pll_bezier.hpp` | `ThetaPLLBezierLong` (20ms 프레임, 127칸 원형/rebase 단조 deque, 3차 베지어 주기 곡선, 제로 힙 할당) + `TempoHinter` | 512 |
| `lattice_runner.hpp` | `LatticeRunner` (10ms hop, 512 Hann 8밴드, **Overlapping Per-Syllable Lattice N=1/2/3/5**, **Echo Shadow Track**, 100/100 트랙·에코 캡, `on_event(const WkEvent&)` 훅, **음절 t₀(Syllable T-zero) `Phase0Analyzer`** — Event-Triggered Onset FFT) | 1376 |
| `multi_track_engine.hpp` | `MultiTrackEngine` (N-트랙 병렬 팬아웃: 트랙마다 1개 `LatticeRunner` + 락프리 SPSC 링, 워커 스레드 풀, ko/en 쌍 라우팅 슬롯) | 197 |
| `wk_shorthand_capi.h` | 얇은 `extern "C"` C ABI (ABI 4: ABI 3의 음절 t₀ `t0_ms/ipc/mixed_guard/aligned_residual`, `phase0`, `onset_fft_count` + `tempo_adapt` 추가) | 144 |
| `wk_shorthand_capi.cpp` | C ABI 구현 (핸들 생성/리셋/부분 hop 캐리/콜백 트램폴린/통계) | 229 |
| `synth.hpp` | 인메모리 결정적 합성 3종 생성기 (음절열·긴 모음 비브라토·RIR 벽 반사) | 191 |
| `bench.cpp` | `synth` / `parity` / `stress`(3,600초) / **`phase0`(음절 t₀ 벤치)** / `multi`(N트랙×스레드) / `capi` 셀프테스트 + JSON 출력 (실험 기본 지표 기본 ON) | 1083 |
| `tools/compare_parity.py` | Python 기준본 `py_ref.json` 대비 27필드×36런=972 체크 비교기 | 159 |
| `tools/time_py.py` · `tools/time_js.js` | 같은 6×6 입력으로 Python/JS 기준본 처리 시간 계측 | 71 / 58 |
| `tests/test_theta_rebase.cpp` | 127칸 deque rebase 발동·overflow 0 단위 테스트 (상승 램프 5000프레임 → rebase 9757회, overflow 0 PASS) | 21 |
| `wk_shorthand_pipe.h/.cpp` | 옵트인 NDJSON 파이프(기본 8키) + `--fingerprints` 지문 확장 12키 + `--self-echo` 자가음성 확장 4키 + `--phase0` 음절 t₀ 확장 4키 + `--hint-calib` speaker_hint bc2 격자 재보정(기본 OFF) | 167 / 576 |
| `self_voice.hpp` | **Self-Echo Suppressor** — `--speak` 자기 목소리 참조 마커 링버퍼(메모리 전용)·20~400 ms 지연 정규화 상관·파형 대조 게이트 | 640 |
| `self_voice_scenarios.hpp` | 무음 합성 루프백 시나리오 6종 (`self_loop_060/140/250`, `self_mix_alternate`, `self_mix_overlap`, `self_user_only`) + 기준 라벨 | 297 |
| `tools/wkhush_cli.cpp` | **`wkhush` CLI** (`--shorthand --jsonl --fingerprints --phase0 --tempo-adapt --hint-calib --speak --self-echo`, stdin/WAV/RAW/synth, SIGINT, fail-closed) | 989 |
| `tests/test_wkhush_contract.cpp` | C++ 파이프/지문 계약 테스트 (합성 내장, 인자 불필요; `--hint-calib` 포함 258) | 396 |
| `tests/test_self_voice_contract.cpp` | C++ Self-Echo Suppressor 계약 테스트 (케이스 ①②③, 무음 합성 루프백, 인자 불필요) | 455 |
| `tests/test_phase0_contract.cpp` | C++ **음절 t₀(Syllable T-zero)** 계약 테스트: 임펄스/온셋 IPC·mixed_guard, 지연 반사/배경 사인 혼합, t₀ 정렬 시간 이동 불변, `onset_fft_count == emitted syllables`, 3,600초 스트레스(힙 0·µs/onset) | 720 |
| `tests/test_multi_track_1024.cpp` | C++ **1,024트랙 포화** 계약 테스트: `max_tracks`/`max_echo_tracks` 클램프(512·1024 수용, 4096→1024, 0→1), `collect_events=0` 1,024트랙 생성 시 요청 바이트 < 512 MiB, 1스레드·4스레드 1,024트랙 전 트랙 완주·동일 카운트·루프 힙 할당 0·theta overflow 0, `max_tracks=1024` 옵트인 출력 동일 | 277 |
| `tests/test_wkhush_cli.py` | CLI 계약 테스트 (무인자 안전: 바이너리 없으면 skip → exit 0; `--phase0`·`--tempo-adapt`·`--hint-calib` 포함 278) | 756 |
| `PLATFORMS.md` | 5개 플랫폼 빌드/문서 매트릭스 | 156 |
| `build.sh` · `CMakeLists.txt` | 빌드 스크립트 (`wkhush`, `wk_wkhush_contract_test`, `wk_self_voice_contract_test`, `wk_phase0_contract_test`, `wk_multi_track_1024_test` 타깃 포함) | — |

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
- **WebAssembly (wasm32-wasi, 172.5 KiB)**: `ZIG=/path/to/zig ./build_wasm.sh` → `build/wk_shorthand_bench.wasm`
  (패리티 972/972 · 호스트 Node 24 `node:wasi` · 3,600초 스트림; 음절 t₀(phase0) 추가 후 재빌드 크기 176,613 B) — [`wasm/README.md`](wasm/README.md)

## 실행

```sh
./wk_shorthand_bench synth  --out results/synth.json
./wk_shorthand_bench parity --dir <py_ref.json 과 *.raw 가 있는 폴더> --out results/cpp_parity.json
python3 tools/compare_parity.py <폴더>/py_ref.json results/cpp_parity.json \
        --json-out results/parity_report.json
./wk_shorthand_bench stress --seconds 3600 --n 5 --echo 1 --out results/stress_3600.json
./wk_shorthand_bench phase0 --seconds 3600 --out results/wkhush_phase0_bench.json   # 음절 t₀ 기본 지표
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

#### 1,024트랙 동시 포화 스트레스 실측 (2026-12-29, x86_64 4 vCPU 컨테이너)

트랙 상한 위치: `MultiTrackEngine`의 트랙 수 자체에는 상한이 없고(벤치 기본값 `--tracks 100`), 트랙당 `LatticeRunner`의 동시 음절 트랙 캡은 `LatticeConfig::max_tracks = 100` 기본값·`kMaxTracksCap = 1,024` 하드캡(`lattice_runner.hpp`), C ABI 기본값 100(`wk_shorthand_capi.cpp`)이다. `bench multi`는 `collect_events=false`로 이벤트 배열을 잡지 않는다.

**수정 전에는 1,024트랙이 실패했다**: `EngineTrack` 기본 생성자가 `LatticeRunner(LatticeConfig{})`(`collect_events=true`)로 트랙마다 ~3.6 MB 이벤트 벡터를 reserve하고, 이어지는 `init(cfg)`의 `clear()`는 capacity를 놓지 않는다. 1,024트랙이면 ~3.8 GB를 요청해 `std::bad_alloc`(이 컨테이너 4 GB RAM·`ulimit -d` 2 GB에서 512트랙 성공, 700트랙 생성 성공 후 768·1,024트랙 실패). 수정: `reset()`의 `collect_events=false` 분기에서 이벤트 벡터를 swap-empty로 반납 + `EngineTrack(cfg)` 직접 초기화(이중 init 제거).

`wk_shorthand_bench multi --tracks N --threads T --seconds 30` (`zig c++ -O3 -std=c++20 -pthread -ffp-contract=off`, AMD EPYC 9R14 4 vCPU):

| tracks | threads | wall | 집계 배수 (× 실시간) | 트랙당 RTF | µs/hop (JSON `us_per_hop_per_track`, N트랙 전체) | peak RSS | allocs loop | backpressure | 결과 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 100 | 1 | 1.366 s | 2,196× | 0.0455 | 455.4 | 17,208 kB | 0 | 1,436,571 | processed 3000/3000, accepted 41/track |
| 100 | 4 | 0.338 s | 8,865× | 0.0113 | 112.8 | 17,256 kB | 0 | 152 | processed 3000/3000, accepted 41/track |
| 512 | 1 | 6.701 s | 2,292× | 0.2234 | 2,233.7 | 77,184 kB | 0 | 7,426,862 | processed 3000/3000, accepted 41/track |
| 512 | 4 | 2.345 s | 6,550× | 0.0782 | 781.7 | 77,192 kB | 0 | 836,386 | processed 3000/3000, accepted 41/track |
| **1,024** | 1 | **13.389 s** | **2,294×** | 0.4463 | 4,463.1 | **151,564 kB** | **0** | 14,905,207 | processed 3000/3000, accepted 41/track |
| **1,024** | 4 | **5.080 s** | **6,048×** | 0.1693 | 1,693.2 | **151,612 kB** | **0** | 4,985,608 | processed 3000/3000, accepted 41/track |

- 1,024트랙 × 30초/트랙 = 30,720초 오디오를 **4스레드 5.08초 wall(6,048× 집계, 실시간 1,024× 대비 5.9배 여유)**, **1스레드 13.39초(2,294×, 2.2배 여유)** 에 처리했다. 처리량은 100→512→1,024에서 선형(단일스레드 2,190~2,290× 유지), 4스레드 가속은 2.6~4.0×. (같은 세션 6회 연속 측정이며, 기존 `results/multi_100.json`의 11,907×는 12-28 단독 실행값 — 공유 호스트 편차 ±20%.)
- 트랙당 메모리 ≈148 kB(1,024트랙 RSS 151.6 MB, 시작 3.1 MB 대비 +148 MB), 루프 중 힙 할당 0, theta overflow 0, 크래시 0, 전 트랙 accepted 41 / raw 109 / echo 14 / rejected 54 동일.
- 결과 JSON: `results/multi_100_t1.json` · `multi_100_t4.json` · `multi_512_t1.json` · `multi_512_t4.json` · `multi_1024_t1.json` · `multi_1024_t4.json`.
- 계약 테스트 `tests/test_multi_track_1024.cpp` (`wk_multi_track_1024_test`, `build.sh`·`CMakeLists.txt`에 추가): ① `max_tracks`/`max_echo_tracks` 512·1024 수용, 4,096→1,024 클램프, 0→1 ② `collect_events=false` 1,024트랙 생성 요청 바이트 < 512 MiB(수정 전 ~3.8 GiB) ③ 1스레드·4스레드 1,024트랙 전 트랙 완주·동일 카운트·루프 힙 할당 0·theta overflow 0(실측 1스레드 ~430 ms·~2,400×, 4스레드 ~200 ms·~5,000×) ④ `max_tracks=1024` 옵트인 출력이 기본 100 캡과 동일.
- 한계: x86_64 호스트 컨테이너 실측이며 폰(ARM) 실측 아님. WASM(`WK_NO_MULTI`)은 `std::thread`가 없어 `multi` 미지원(빌드·자체 테스트는 PASS). 기본 동시 음절 트랙 캡은 여전히 100(옵트인 설정으로 1,024까지), `MultiTrackEngine` 트랙 수는 상한 없음.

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

## 라이브 렌더링 NDJSON 파이프 (schema v1) — 옵트인, 기본 OFF

앱봇 안드로이드 받아쓰기 라이브 렌더링 계약(`android-appbot/app/src/main/java/kr/kivilab/appbot/ui/`의
`DictationLiveRows.kt`, `LocalCaptionPreview.kt`, `DictationLiveProgress`, `LiveWordStream.kt`,
`DictationFeedOrder.kt`, `DictationChatPresentation` — **직접 읽어 필드명을 맞췄다**)에
`WkEvent` 4종(음절 승인 · 유령 기각 · 반사 억제 · Δ템포 힌트)을 **한 줄 NDJSON = 한 행**으로 꽂는 파이핑 레이어.

- **기본 OFF**: `wk_runner_create()` 로 만든 러너는 파이프가 없다(기존 `WkEventCallback` 경로 그대로).
  호스트가 `wk_runner_enable_pipe()` 를 호출한 러너에서만 `wk_pipe_push_event()` 가 NDJSON 행을 만든다.
- **원음·파일명·PII 0**: 행에는 8개 스칼라 키만 들어간다. `source` 는 고정 문자열 `"wk-shorthand"`,
  `track_id` 는 러너 후보 번호에서 만든 `wk:syl:<n>` 뿐이다(PCM·텍스트·경로·기기/계정 식별자 없음).

### NDJSON 행 (정확히 8키)

```json
{"seq":0,"ts_ms":340,"source":"wk-shorthand","kind":"syllable","track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,"status":"active"}
```

| 키 | 뜻 | 앱봇 라이브 렌더링 계약 매핑 |
|---|---|---|
| `seq` | 행 순번(0부터, 행마다 +1) | 단조 증가 검사(중복·역순 행 폐기) — `LocalCaptionPreview.update` 의 `step <= sequence` 규칙과 동일 |
| `ts_ms` | 스트림 시작 기준 이벤트 시각(ms) | `DictationLiveProgress.collecting(frames = ts_ms / 20)` → `tenths = ts_ms / 100`; `LocalCaptionPreview.View`/`LiveWord.startSeconds` 는 같은 시각을 초로 쓴다 |
| `source` | 실제 생산자 스트림 id (고정 `"wk-shorthand"`) | `DictationLiveRows.Row.streamId` → 행 키 `live:source:wk-shorthand` |
| `kind` | `syllable` / `rejected` / `echo_suppressed` / `tempo_hint` | `WK_EV_SYLLABLE`/`WK_EV_REJECTED`/`WK_EV_ECHO_SUPPRESSED`/`WK_EV_TEMPO_HINT` 1:1 |
| `track_id` | 제공자 소유 임시 트랙 id (`wk:syl:<후보번호>`) 또는 `null` | `DictationLiveRows.Row.trackId` (에코 억제 행은 부모 음절 트랙 id 로 해석) |
| `echo_suppressed` | `kind == "echo_suppressed"` 일 때만 `true` | 반사 억제 행은 **행을 열지 않는다**(앱봇 라이브 행 규칙: 확정 소스 이벤트만 행을 만들고, 에코는 기존 행을 빼앗지 않음) |
| `tempo_delta` | `ratio_est - 1` (부호 있는 상대 템포 추정, + = 빨라짐), `tempo_hint` 외에는 `0.000` | 행의 `progress.estimatedSyllableFrames`(5..23 프레임 = `DictationChatPresentation.rhythmLabel` 표시 범위)를 힌트 비율로 갱신; 다음 음절의 실제 간격이 다시 덮어쓴다 |
| `status` | `active` / `ignored` / `ended` | `DictationLiveRows.SourceState`: `active` → `ACTIVE`, `ended` → `ENDED`(+`Row.finished`), `ignored` → **행 변화 없음** (`DictationLiveRows.project` 가 `ENDED` 행으로 기존 키를 내린다) |

- `wk_pipe_finish()` (또는 `wk_runner_finish_pipe()`)는 마지막 승인 음절 트랙으로 `status:"ended"` 행 1개를 내보낸다.
- 기각(`rejected`)·에코(`echo_suppressed`)는 `status:"ignored"` 행으로만 흐르고, 어댑터는 어떤 행도 열거나 바꾸지 않는다.
- **텍스트(단어)는 만들지 않는다**: 이 파이프는 음향 진행(`DictationLiveProgress`, `shorthand=""`)만 공급한다. 실제 단어는 인식기(`LiveWordStream`/`StreamingAsr`) 몫이고, 어댑터는 `DictationLiveRows.Snapshot`(UI 전용 공급자 시임) 만 채운다.

### 파일

| 파일 | 역할 |
|---|---|
| `wk_shorthand_pipe.h` / `.cpp` | `WkCapiEvent` → NDJSON 행 포매터, 싱크(callback/stdout), `seq`/부모 트랙 링, `wk_runner_enable_pipe/disable_pipe/finish_pipe` |
| `wk_shorthand_jni.cpp` | 얇은 JNI 브리지 (`Java_kr_kivilab_appbot_ui_WkShorthandNative_{create,feed,takeRows,finish,reset,destroy,schemaVersion,sourceId}`) |
| `bridges/jni/WkShorthandNative.kt` | JNI 선언 (Kotlin `@JvmStatic external`) |
| `bridges/csharp/WkShorthandNative.cs` | 얇은 C# P/Invoke 브리지 + `WkShorthandPipeSession` (데스크톱 WKAppBot 용) |
| `bridges/kotlin/ShorthandPipeAdapter.kt` | NDJSON 행 → `DictationLiveRows.Row` / `DictationLiveRows.Snapshot` 어댑터 (순수 Kotlin/JVM, Android 의존 0) |
| `tools/pipe_dump.cpp` | `.raw`(16 kHz mono int16) → NDJSON 덤퍼 (config 6종) |
| `tests/test_pipe_contract.cpp` | C++ 계약 테스트: 매핑 단위 검사 + 합성 3종 러너 리플레이(기본 OFF/콜백 불변/파이프 단독) |
| `tests/test_jni_contract.cpp` + `tests/jni_stub/jni.h` | 호스트 JNI 스텁으로 `JNIEXPORT` 진입점을 직접 호출하는 계약 테스트 |
| `tests/kotlin/ShorthandPipeAdapterTest.kt` + `ContractStubs.kt` | JUnit 4 테스트 (실제 계약 소스 8개 파일 컴파일 포함) |
| `tests/fixtures/pipe_*.ndjson` | 합성 3종(`train_clean`, `vowel_a170`, `train_tau140`, `lattice5_echo_on`)의 실제 NDJSON 행 |
| `tools/check_pipe_fixtures.py` | 표준 라이브러리만으로 픽스처 8키 스키마 재검사 (인자 없음, CI 자가검사 안전) |

### 실행

```sh
CXX="zig c++" ./build.sh                               # 또는 g++
./wk_pipe_dump --raw train_clean.raw --config lattice5_echo_on --out train_clean.ndjson
./wk_pipe_contract_test --dir <train_clean.raw 등이 있는 폴더>
./wk_jni_contract_test --raw train_clean.raw --expect-rows 25
python3 tools/check_pipe_fixtures.py

# Kotlin 어댑터 (순수 JVM): 실제 계약 소스 + 스텁 + 어댑터 + JUnit
kotlinc <android-appbot .../ui/{LocalCaptionPreview,DictationLiveRows,DictationFeedOrder,DictationStatusTimeline,
        CompactAcousticDisplayCodec,LiveWordStream,StreamRecognitionDiagnostics,LiveLevelLift}.kt>         tests/kotlin/ContractStubs.kt bridges/kotlin/ShorthandPipeAdapter.kt tests/kotlin/ShorthandPipeAdapterTest.kt         -cp junit.jar:hamcrest.jar -d out
java -Dwk.pipe.fixtures=tests/fixtures -cp out:junit.jar:hamcrest.jar:kotlin-stdlib.jar \
        org.junit.runner.JUnitCore kr.kivilab.appbot.ui.ShorthandPipeAdapterTest
```

### 실측 결과 (호스트 x86_64 Linux, 2026-12-28)

| 검사 | 결과 |
|---|---|
| `wk_pipe_contract_test --dir <raw 폴더>` | **105 checks, 0 failed → PASS** |
| — `train_clean` (lattice5_echo_on) | 25행 = 음절 24 + ended 1, 위반 0, 기본 OFF 콜백 수 불변 |
| — `vowel_a170` | 13행 = 음절 1 + 기각 11 + ended 1, 위반 0 |
| — `train_tau140` | 44행 = 음절 24 + 반사 억제 17 + 템포 힌트 2(+0.700 / -0.375) + ended 1, 위반 0 |
| `wk_jni_contract_test` (JNI 스텁, 3샘플) | **42 checks, 0 failed → PASS** (행 수 25/13/44 일치, reset 시 seq 0 재시작) |
| Kotlin `ShorthandPipeAdapterTest` (JUnit 4) | **11 tests, 0 failed → OK** |
| `check_pipe_fixtures.py` | 3파일 82행, errors 0 → PASS |
| 최대 NDJSON 행 길이 | 158 B (8키 고정) |

## `wkhush` CLI — 멀티플랫폼 프로토타입 (2026-12-29)

확정 인터페이스는 **ASCII 영문 플래그 전용**이다: **`wkhush --shorthand --jsonl --fingerprints --phase0 --tempo-adapt --hint-calib --speak --self-echo`**.
기존 C ABI(`wk_shorthand_capi`)와 파이프(`wk_shorthand_pipe`)를 그대로 감싸는 얇은 실행 파일이며,
기존 이벤트 수치(패리티 972/972)는 변경하지 않았다.

### 사용법

```sh
wkhush --shorthand [--jsonl] [--fingerprints] [--phase0] [--tempo-adapt] [--hint-calib] [--speak] [--self-echo]
       [--wav FILE | --raw FILE | --synth NAME | --stdin]
       [--config NAME] [--chunk SAMPLES] [--fast]
wkhush --version
wkhush --help
```

| 플래그 | 뜻 |
|---|---|
| `--shorthand` | 입력 EOF 또는 **`Ctrl+C`까지** 실시간 속기 스트림 (기본: 사람용 1줄 속기록) |
| `--jsonl` | `stdout`에 1줄 NDJSON 스트리밍 (기본 파이프 schema v1 8키, <= 158 B) — 파이프 안전, 배너/색상 0 |
| `--fingerprints` | 옵트인 지문 확장 12키 추가 (**`--jsonl` 필수**; 없으면 fail-closed exit 2) |
| `--phase0` | 옵트인 **음절 t₀(Syllable T-zero)** 확장: 확정 음절마다 Event-Triggered Onset FFT 1회 → `t0_ms`, `ipc`, `mixed_guard`, `aligned_residual` 4키 추가 (**`--jsonl` 필수**; 없으면 fail-closed exit 2, 기본 OFF) |
| `--tempo-adapt` | 옵트인 **배속 적응 θ-PLL 타이밍**: 추적 음절 주기가 200 ms 기준보다 짧을 때 엔벨로프 평활·피크 불응기·최소 게이트 연속 창을 주기에 맞춰 줄인다(빠른 발화/1.5×–2× 배속; 기본 OFF, 기준 이상이면 동작 불변) |
| `--hint-calib` | 옵트인 **speaker_hint bc2 격자 재보정**: 러닝 평균 `bc2`의 4비트 하위 니블 격자를 기존 `[-12,-4]`(실제 음성/음악 99–100%에서 `q2=15` 포화) 대신 `[-5.4,+1.0]` 0.4 간격 16칸으로 바꿔 `q2` 포화를 없앤다 (**`--fingerprints` 필수**; 없으면 fail-closed exit 2, 기본 OFF, `speaker_hint`만 변경) |
| `--speak` | **명시할 때만** 속삭임 TTS/훅 (`WKHUSH_SPEAK` stderr 줄; 기본 OFF). stdout은 그대로라 파이프 안전 |
| `--self-echo` | **명시할 때만** `--speak` 자기 목소리가 마이크로 돌아온 것을 인지해 `[wkhush 목소리]` 태그(`self_voice`)로 출력하고 사용자 음절 전사에서 제거 (**`--speak` 필수**; 기본 OFF) |
| `--wav FILE` | 16 kHz PCM16 WAV (모노, 스테레오는 다운믹스). 44.1 kHz·24 bit·비RIFF는 exit 2 |
| `--raw FILE` | raw `s16le` 16 kHz 모노 PCM |
| `--synth NAME` | `train_clean` \| `train_tau140` \| `vowel_a170` \| `loop`(Ctrl+C까지 반복) \| `self_loop_060` \| `self_loop_140` \| `self_loop_250` \| `self_mix_alternate` \| `self_mix_overlap` \| `self_user_only` (무음 합성 루프백 시나리오) |
| `--stdin` | stdin raw `s16le` 16 kHz 모노 (파이프로 넣으면 입력 미지정 시 자동) |
| `--config NAME` | `lattice5_echo_on`(기본) \| `lattice5_echo_off` \| `lattice3_echo_off` \| `lattice2_echo_off` \| `baseline_echo_on` \| `baseline_echo_off` |
| `--chunk N` | 한 번에 넣는 샘플 수 (기본 1600 = 100 ms) |
| `--fast` | 파일/합성 입력의 실시간 페이싱 끄기 (테스트·벤치용) |

- **종료 코드**: 정상 EOF 또는 `Ctrl+C` → **0** (마지막 승인 트랙에 `status:"ended"` 행 1개) / 사용·입력 오류 → **2** (stdout에 아무것도 쓰지 않음, fail-closed) / 런타임 실패 → 1.
- **파싱 오류 fail-closed 예**: 알 수 없는 플래그, `--shorthand` 없음, `--fingerprints` without `--jsonl`, `--hint-calib` without `--fingerprints`, `--self-echo` without `--speak`, 값 없는 `--wav`, 없는 파일, 모르는 `--config`/`--synth`, 입력 소스 2개 — 모두 exit 2 + stderr 한 줄, stdout 0 B.
- 요약 한 줄은 stderr로만 나간다 (`wkhush: source=… rows=… (syl=… rej=… echo=… tempo=… ended=…) audio=…s stop=eof|signal`). `--self-echo` 면 둘째 줄 `wkhush-self: refs_added=… refs_in_ring=… self_tags=… self_drop=… self_keep=… span_masked=… feature_cand=… wave_rej=…` 가 추가된다. `--phase0` 면 `wkhush-phase0: onset_fft=… syllables=… ratio=…` 줄이 추가된다(승인 음절 수 == 전대역 온셋 FFT 횟수 증명).

### 예시

```sh
wkhush --shorthand --synth train_clean --fast                  # 사람용 1줄
wkhush --shorthand --jsonl --synth train_clean --fast | jq .kind
wkhush --shorthand --jsonl --fingerprints --synth train_tau140 --fast > meeting.jsonl
wkhush --shorthand --jsonl --phase0 --synth train_clean --fast        # 음절 t₀ 4키 추가
wkhush --shorthand --jsonl --speak --synth loop                # Ctrl+C까지
arecord -f S16_LE -r 16000 -c 1 -t raw | wkhush --shorthand --jsonl --stdin
```

### 기본 NDJSON (schema v1, 정확히 8키 — 기존 파이프 그대로)

```json
{"seq":0,"ts_ms":360,"source":"wk-shorthand","kind":"syllable","track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,"status":"active"}
```

### `--fingerprints` 옵트인 확장 (기본 8키 + 12키, 스칼라만)

기본 8키는 **순서·값 모두 그대로** 두고 뒤에 12키를 붙인다 (프레임당 추가 FFT 0 — 코어가 이미 계산한 8밴드 에너지를 재사용).
`--fingerprints` 런은 기본 런과 비교해 앞 8키가 바이트 단위로 동일함을 계약 테스트가 확인한다.

| 키 | 정의 (프로토타입 스칼라) |
|---|---|
| `speaker_hint` | 승인 음절의 러닝 평균 `bc1`/`bc2`를 4bit×4bit 격자(0..255)로 양자화한 **익명 세션 태그** (신원 아님). 기본 `q2=round((m2+12)*2)`(격자 `[-12,-4]`), `--hint-calib` 시 `q2=round((m2+5.2)*2.5)`(격자 `[-5.4,+1.0]`, 0.4 간격 16칸); `q1=round(m1-8)`은 공통 |
| `rhythm_hz` | `1 / period_s` (Hz). 경계 주기가 없는 행(에코·템포·ended)은 직전 값 유지 |
| `noise_mask` | 비트0 낮은 에너지(`rms < 0.001`), 비트1 잡음성(`valley >= 0.70`), 비트2 마스킹된 이벤트(`rejected`/`echo_suppressed`) |
| `echo_parent` | 에코 억제 행이 가리키는 부모 승인 후보 `id` 정수, 아니면 `null` |
| `bc1`..`bc6` | 경계 프레임 8밴드 로그에너지 DCT-II `k=1..6` (r10 보코더 지문과 같은 산식: `r_b=E_b/ΣE`, `ln(r_b+1e-6)`, 밴드 평균 제거) |
| `vtl_est` | 8밴드 에너지 가중 스펙트럴 중심 `c`(Hz)로 만든 **미보정** 성도 길이 프록시 `clamp(17.0*1200/c, 8, 32)` cm (프레임 없으면 0) |
| `rps_delta` | 직전 승인 음절 대비 `rhythm_hz` 변화 (Hz). 음절 행만, 아니면 0 |

- `tempo_delta` 는 기본 8키에 이미 있으므로 확장에서 중복하지 않는다.
- 여전히 스칼라만 — 원음·파일명·텍스트·기기/계정 식별자 0. 최대 지문 행 길이 337 B (`train_tau140`).
- `wk_pipe_set_fingerprints(pipe, 1)` / `wk_runner_set_pipe_fingerprints(h, 1)` 로 호스트에서도 켤 수 있다 (기본 OFF).
- `speaker_hint` 의 `bc2` 격자만 재보정하려면 `wk_pipe_set_hint_calib(pipe, 1)` / `wk_runner_set_pipe_hint_calib(h, 1)` (기본 OFF, `--hint-calib`).

### `--speak` 훅 (기본 OFF)

- `--speak` 를 **명시할 때만** 승인 음절마다 stderr에 `WKHUSH_SPEAK syl id=0 t=0.360 votes=0` 한 줄을 쓰고, stderr가 터미널이면 짧은 BEL(`\a`)을 울린다. stdout은 `--speak` 유무와 **바이트 단위로 동일**하다(파이프 안전).
- 실제 속삭임 TTS는 플랫폼 어댑터 자리다 (Android `SpeakTool` 프로토, Windows SAPI/Beep, macOS `say`). 이번 프로토타입은 훅 줄까지만 구현·검증했고, Android 앱 어댑터는 `ExecTool.runWasm` → `WkhushSpeakBridge` → 기존 `SpeakTool` `speak` 경로로 이 줄을 속삭임 톤 프리셋으로 발화하도록 배선했다(JVM 단위 테스트만, 실기기 미측정).

### `--self-echo` — 자기 목소리 인지·태그(`[wkhush 목소리]`)·제거 (기본 OFF)

말로 낸 자기 목소리를 다시 알아듣고 태그를 붙여 제거하는 기능의 프로토타입이다.
`--speak` 가 (가상의 TTS 어댑터를 통해) 내보낸 **wkhush 자기 목소리**가 방 에코(20~400 ms 지연·감쇠·간단 반사)로 마이크에 되돌아오면,
그것을 인지해 **`[wkhush 목소리]`**(JSONL `kind:"self_voice"`, `source:"wkhush_voice"`, `self_suppressed:true`)로 태그만 남기고
사용자 음절 전사(`kind:"syllable", status:"active"`)에서는 **제거**한다. 재발명 없이 기존 C ABI·파이프·`wk_tables()` 8밴드를 재사용한다.

**동작 (메모리 전용 — 파일·경로·PII·원음 저장 0)**
1. **참조 마커 링버퍼** (`self_voice.hpp`, 슬롯 64개 고정 링): `--speak` 훅이 발화할 때 그 목소리 토큰의 PCM 참조 창(최대 640 ms)과 10 ms마다의 8밴드 특징·에너지를
   **메모리 링**에 기록한다. 디스크에 쓰지 않는다. 실제 TTS 어댑터는 방금 합성한 PCM 창을 같은 `add_reference()` 로 넘기면 된다.
2. **지연 정규화 상관**: 입력 10 ms 특징 이력을 참조마다 지연 20~400 ms(10 ms 격자, ±1 프레임 셔플)로 스캔해
   (a) 로그 RMS 엔벨로프 상관 ≥ 0.55, (b) 8밴드 스펙트럼 코사인 ≥ 0.80, (c) 감쇠 게인 0.04~1.50 을 통과한 후보를 찾고,
   (d) 표본 정확 파형 상호상관(±10 ms 세밀 탐색)으로 최적 지연을 확정한다 — 파형 상관 ≥ 0.70, 미설명 에너지 `1-wcorr²` ≤ 0.50.
3. **대조 검증(false suppress 방지)**: 사용자 음절 이벤트가 검출 구간 안에 있어도, 그 이벤트 주변 160 ms 창(참조는 구간 밖에서 0)의
   국소 파형 상관이 0.65 미만이거나 미설명 에너지가 0.55 초과하면 **사용자 발화로 보고 그대로 유지**한다. 겹친 다른 목소리는 절대 오제거하지 않는다.
4. **태그 출력**: 검출마다 1회 `self_voice` 행(또는 텍스트 모드 `[mm:ss.mmm] [wkhush 목소리] ref=… lag=…ms sim=… wcorr=…`).
   사용자 음절로 분류된 행은 `self_voice` 태그로 대체되어 `kind:"syllable", status:"active"` 로 나가지 않는다. 검출 구간 안의 기존 에코·기각·템포 행도 태그로 흡수한다.

**JSONL 자가음성 확장 (기본 8키 + 4키, `--self-echo` 일 때만)**

```json
{"seq":0,"ts_ms":440,"source":"wkhush_voice","kind":"self_voice","track_id":"wk:self:1000","echo_suppressed":false,"tempo_delta":0.000,"status":"ignored","self_suppressed":true,"self_lag_ms":140.0,"self_sim":1.000,"self_ref":1000}
```

| 키 | 정의 |
|---|---|
| `self_suppressed` | `true` 는 `kind:"self_voice"` 행뿐(사용자 전사에서 제거됨). 다른 행은 `false` |
| `self_lag_ms` | 검출한 루프백 지연(ms). 다른 행은 0.0 |
| `self_sim` | 특징 정합 점수 0..1 (0.45·엔벨로프 상관 + 0.55·스펙트럼 코사인). 다른 행은 0.000 |
| `self_ref` | `self_voice` 행이 가리키는 참조(발화) id 정수, 아니면 `null` |

- 텍스트 모드 태그는 `[wkhush 목소리]` (UTF-8). JSONL은 ASCII만 유지한다.
- 신규 C ABI 이벤트 `WK_CAPI_EV_SELF_VOICE = 5`(기존 echo 필드 재사용: `parent_t`=발화 시각, `delay_ms`=지연, `sim`=점수, `wcorr`, `gain`, `id`=참조 id)와
  `wk_pipe_set_self_voice(pipe, 1)` / `wk_runner_set_pipe_self_voice(h, 1)` 로 호스트에서도 켤 수 있다 (기본 OFF → 기존 8키 그대로).
- 실시간 스트림에서는 검출이 끝날 때까지(최대 1.10 s) 코어 이벤트를 버퍼링한 뒤 분류해 순서대로 출력한다. `--fast` 합성 검증에는 벽시계 지연 없음.

**무음 합성 루프백 검증 (폰 스피커·마이크 호출 0 — 전부 메모리 합성)**

`self_voice_scenarios.hpp` 가 wkhush 목소리 토큰(결정적 합성)·사용자 목소리 토큰(다른 포먼트·높은 피치)을 만들어 지연·감쇠·반사 루프백을 메모리에서 합성한다.

| 케이스 | 시나리오 | 결과 (실측) |
|---|---|---|
| ① 깨끗한 자기 목소리 루프백 | `self_loop_060` (τ=60 ms, 6 ms 반사) | 12/12 태그 · 자기 제거율 **100%** · 검출 지연 **60.0 ms** (오차 0.0 ms) · 사용자 활성 음절 0 |
| ① | `self_loop_140` (τ=140 ms, 8 ms 반사) | 12/12 태그 · **100%** · **140.0 ms** (0.0 ms) · 사용자 활성 0 |
| ① | `self_loop_250` (τ=250 ms, 10 ms 반사) | 12/12 태그 · **100%** · **250.0 ms** (0.0 ms) · 사용자 활성 0 |
| ② 자기+사용자 교대 | `self_mix_alternate` (τ=140 ms) | 10/10 자기 태그·제거 · 사용자 10/10 유지 · **오제거 0/10 (0.0%)** |
| ② 자기+사용자 겹침 | `self_mix_overlap` (τ=140 ms, 사용자 음절이 자기 꼬리에 겹침) | 10/10 자기 태그 · 자기 경계 5/5 제거 · 사용자 경계 5/5 유지 · **오제거 0/5 (0.0%)** · 지연 정확 8/10, 최대 오차 19.9 ms |
| ③ 순수 사용자 발화 (자기 0, 참조 6개 존재) | `self_user_only` | 자기 태그 **0** · 사용자 12/12 활성 · **오제거 0/12 (0.0%)** · 특징 후보 45개 전부 파형 대조에서 기각 |
| ③' 마른 사용자 발화 + `--speak` | `train_clean` (참조 24개 생성, 루프백 0) | 자기 태그 **0** · 사용자 24/24 유지 · 특징 후보 141개 전부 파형 대조에서 기각 |

### 빌드 · 테스트 (Linux x86_64 실측)

```sh
CXX="zig c++" ./build.sh              # -> wkhush, wk_wkhush_contract_test, wk_self_voice_contract_test, wk_phase0_contract_test
./wk_wkhush_contract_test              # C++ 파이프/지문 계약 테스트
./wk_self_voice_contract_test          # C++ 자기 목소리 계약 테스트 (케이스 ①②③)
./wk_phase0_contract_test              # C++ 음절 t₀ 계약 테스트 (온셋 FFT·혼합보호·정렬·3,600초 스트레스)
python3 tests/test_wkhush_cli.py       # CLI 계약 테스트 (무인자 안전: 바이너리 없으면 skip exit 0)
```

| 검사 | 결과 |
|---|---|
| `wk_wkhush_contract_test` | **230 checks, 0 failed → PASS** (기본 OFF 8키·<=158 B, 지문 20키, 기본 8키 값 동일, `echo_parent` 11/11, 새 러너 재현성, `tempo_adapt` 9검사: 기준 합성 바이트 동일·170 ms 빠른 합성 24/24 회복·PLL 배율 1.0/0.55) |
| `wk_self_voice_contract_test` | **38 checks, 0 failed → PASS** (케이스 ①τ 3종·②교대/겹침·③순수 사용자, 셀프 파이프 스키마 8+4키·기본 OFF 8키 회귀) |
| `wk_phase0_contract_test` | **71 checks, 0 failed → PASS** (임펄스/온셋 IPC·mixed_guard·aligned_residual, 지연 반사/배경 사인/노이즈, t₀ 정렬 시간 이동 불변(+1 ms/+2 ms), `onset_fft_count == emitted syllables`, 3,600초 스트레스 힙 0·µs/onset) |
| `tests/test_wkhush_cli.py` | **259 checks, 0 failed → PASS** (기존 + `--phase0` 16 + `--tempo-adapt` 62: 기준 합성 바이트 동일·텍스트 모드 불변·170 ms 빠른 합성 24/24 회복·결정성·8+12+4키 결합, ABI 4) |
| 기존 회귀 | `wk_pipe_contract_test` 105/0 PASS · `wk_jni_contract_test` PASS · `wk_reset_carry_test` PASS · `check_pipe_fixtures.py` 82행 errors 0 · 패리티 972/972 불일치 0 (코어 기본 경로 무변경) |
| CLI 처리 시간 (`--fast`, 프로세스 기동 포함) | `train_clean` 8.66 s 오디오 → 최소 **35.6 ms** (RTF 0.0041, 약 243× 실시간); 지문 ON도 35.6 ms로 동일 |
| 무페이싱 루프 10초 (`--synth loop --fast`, SIGINT 종료) | 33,307.30 s 오디오 → **3,331× 실시간**, 134,096행, 크래시 0, `ended=1` |
| Windows x64 CI (`script_selftest`, windows-latest, mingw g++) | **이 스택 PR에서 재확인 PASS**: `build.sh`가 `wkhush.exe`·`wk_wkhush_contract_test`·`wk_self_voice_contract_test` 빌드 OK, 221/0 · **37/0** PASS, `tests/test_wkhush_cli.py` **157/0** PASS(posix 전용 SIGINT 검사 6개만 skip) |
| Security Scan (`workflow_dispatch`, 이 브랜치) | **success** — TruffleHog · Gitleaks · Tracked name check 모두 success (로컬 `private-name-check.py`: files=4584 hits=0) |

결과 JSON: `results/wkhush_self_voice_contract.json` (PR #1522), `results/wkhush_cli_contract.json` (#1505 기록), `results/wkhush_phase0_contract.json` · `results/wkhush_phase0_bench.json` (음절 t₀ 이 PR).
5개 플랫폼 빌드/문서 매트릭스는 [`PLATFORMS.md`](PLATFORMS.md) 참조
(Linux x86_64 호스트 실측 · Windows x64 CI 빌드/계약 테스트 · Android arm64-v8a NDK 가이드 · macOS 가이드 · Web/미니앱).

## 음절 t₀ (Syllable T-zero) — Event-Triggered Onset FFT · Mixed Guard Band

> **실험 기본 지표로 승격됨 (2026-12-29, #8098)**: 벤치·실험 출력(`bench stress` / `bench phase0` / `bench capi` / `wk_phase0_contract_test`)과 연구 기본 지표는
> **음절 t₀(ms) · IPC · mixed_guard · t₀ 정렬 잔차(`aligned_residual`) · `onset_fft_count`** 를 **기본 ON** 으로 낸다.
> 기존 `wkhush --shorthand --jsonl` 스키마 v1(8키) · 패리티 **972/972** · 기존 **221/0** 계약 테스트는 **그대로 보존**한다(기본 OFF 경로 무변경, JSONL 키는 `--phase0` 옵트인).

### 무엇인가

- **음절 t₀ (Syllable T-zero)**: 음절 온셋이 공통 위상 0에서 출발한 시각을 스트림 시각(ms)으로 역추정한 값이다.
- **Event-Triggered Onset FFT**: 10 ms hop마다 전대역 FFT를 돌리지 않고, 기존 θ-PLL + Lattice가 **음절 온셋을 확정한 순간(승인 음절 1개당 정확히 1회)** 에만 512-pt 전대역 Hann FFT 1회를 수행한다.
  카운터 `onset_fft_count`가 승인 음절 수와 정확히 같음(`ratio=1.000`)을 계약 테스트로 증명한다. (기본 경로의 8밴드 에너지용 hop FFT·패리티 972/972는 그대로다.)
- **IPC (`ipc`, 0..1)**: 전대역 위상 정합도. 확정된 IPC 연구 스칼라와 같은 정의다: `|mean_{k∈P} exp(j(φ[k+D]−φ[k]))|`, D=2, rel=0.08, min_pairs=3, floor −55 dBFS.
- **Mixed Guard Band (`mixed_guard`, 0..1)**: 추정한 t₀ 위상 모델에서 크게 벗어나는 대역의 에너지 비중.
- **음절 t₀ 정렬 잔차 (`aligned_residual`, rad)**: `φ_aligned[k] = wrap(φ[k] + 2π·k·t₀/N)` 영점 위상 정렬 뒤 공통 위상 `φ₀`(에너지 가중 원형 평균) 대비 잔차의 에너지 가중 평균.
  `mixed_guard`는 잔차 `|wrap(φ_aligned[k]−φ₀)| > π/6`(30°) 인 빈의 에너지 비중이다.

### 계산 (온셋당 512-pt FFT 1회 · 고정 버퍼 · 힙 할당 0 · 실시간 LLM 0)

1. θ-PLL 경계 프레임(20 ms) 중심에 놓인 512 샘플 창을 롤링 링 버퍼에서 복사 → Hann 윈도 → FFT.
2. 인접 빈 위상차 `Δφ[k]=φ[k+1]−φ[k]`의 에너지 가중 원형 평균 → 선형 위상 기울기 → 창 안 원점 `d` 샘플, `t0_ms = (W+d)/16` (스트림 시각 ms).
3. 같은 스펙트럼으로 IPC(D=2)와 `φ_aligned[k] = wrap(φ[k]+2π·k·d/N)` → `φ₀` → `aligned_residual`(rad), `mixed_guard`(>π/6 에너지 비중).
4. 추정 불가(무음/단일 순음/저에너지)는 `valid=false`: `t0_ms=0, ipc=0, mixed_guard=1, aligned_residual=3.142(π)`.

### `--phase0` (ASCII 영문 플래그, `--jsonl` 필수, 기본 OFF)

`wkhush --shorthand --jsonl --phase0`는 기본 8키 뒤에 `t0_ms`, `ipc`, `mixed_guard`, `aligned_residual` 4키를 붙인다(스칼라만, 고정 소수 포맷·비유한값 0 보정).
`--fingerprints`(12키)·`--self-echo`(4키)와 조합하면 각각 그 뒤에 붙는다. 비음절 행(`rejected`/`echo_suppressed`/`tempo_hint`/`self_voice`/`ended`)은 온셋 FFT를 하지 않으므로 네 키가 `0.0/0.000`이다.

```json
{"seq":0,"ts_ms":360,"source":"wk-shorthand","kind":"syllable","track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,"status":"active","t0_ms":350.0,"ipc":0.785,"mixed_guard":0.736,"aligned_residual":1.489}
```

stderr 둘째 줄: `wkhush-phase0: onset_fft=24 syllables=24 ratio=1.000`. C ABI에서는 `WkRunnerConfig.phase0=1` + `wk_runner_set_pipe_phase0(h, 1)` (또는 `wk_pipe_set_phase0(pipe, 1)`)로 켠다.

### 실측 (x86_64 Linux, zig c++ 0.17.1 `-O3 -ffp-contract=off`, 2026-12-29)

| 검사 | 결과 |
|---|---|
| 순수 합성 임펄스 (d=100/255/300/400) | IPC **1.000** · mixed_guard **0.000** · aligned_residual 0.000 rad · t0_ms = 임펄스 샘플 시각(오차 ≤0.02 ms) · `φ_aligned[k]`가 전 대역에서 `φ₀`로 붕괴(max 편차 1.4e-13 rad) |
| 순수 온셋 클릭 (2 kHz 1주기, 8샘플) | IPC **1.000** · mixed_guard **0.013** · aligned_residual 0.041 rad · t0_ms = 버스트 무게중심 |
| 임펄스 + 5 ms 지연 반사(0.6) | IPC 0.847 · mixed_guard **0.823** · aligned_residual 1.538 rad |
| 임펄스 + 440 Hz 배경 사인(0.06) | IPC 0.990 · mixed_guard **0.454** · aligned_residual 0.472 rad |
| 화이트 노이즈 | IPC 0.227 · mixed_guard 0.865 · aligned_residual 1.481 rad |
| **음절 t₀ 정렬 시간 이동** (+1 ms / +2 ms, 16/32 샘플) | dt0 = **1.000000 / 2.000000 ms** (오차 <1e-14) · max\|Δφ_aligned\| = **3.3e-13 / 5.0e-13 rad** — 같은 임펄스를 이동해도 t₀ 정렬 후 `φ_aligned`가 같은 원점으로 수렴 |
| `train_clean` (866 hop) | `onset_fft_count` **24** == 활성 음절 행 24 (ratio **1.000**) — hop마다 돌면 866회일 것을 24회로 |
| `train_tau140` (에코 포함) | `onset_fft_count` **23** == accepted 23 (에코 11·raw 35는 온셋 FFT 미실행, 에코 행 phase0 키 0) |
| `wk_phase0_contract_test` | **71 checks, 0 failed → PASS** |
| 3,600초 스트레스 (N=5 echo=1) | 360,000 hop · accepted **4,909** · `onset_fft_count` **4,909** (ratio 1.000) · 힙 할당 **0** · overflow **0** · 크래시 0 · **~1.53 s (≈2,300× 실시간)** · **µs/onset ≈ 7–12 µs** (phase0 OFF 대비 추가분, 전체 예산 ≈ 320 µs/onset) · ipc_mean 0.726 · mixed_guard_mean 0.763 · aligned_residual_mean 1.323 rad |
| 기본 OFF/패리티 | `wk_wkhush_contract_test` **230/0** · `test_wkhush_cli.py` **259/0** · 파이썬 기준본 패리티 **972/972** · 무플래그 JSONL 8키 불변 (ABI 4 변경은 `WkRunnerConfig` 끝 `tempo_adapt` 필드 1개 append-only, 기본 0) |
| WASM | `build_wasm.sh` 재빌드 OK (`wk_shorthand_bench.wasm` 176,613 B) · Node 24 `node:wasi` `all` PASS (capi·stress·phase0 PASS) |
| ABI | **ABI 4** (append-only): ABI 3의 `t0_ms/ipc/mixed_guard/aligned_residual`, `phase0`, `onset_fft_count` + `WkRunnerConfig` 끝 `tempo_adapt`; C# 미러 `AbiVersion = 4`, CLI 0.3.1 |

- `bench phase0 --seconds 3600`: `results/wkhush_phase0_bench.json` · `wk_phase0_contract_test --out results/wkhush_phase0_contract.json`.
- `bench stress`도 기본으로 `phase0=true`라 `[stress]` 줄과 JSON에 `onset_fft`, `ratio`, `ipc_mean`, `mixed_guard_mean`, `aligned_residual_mean`, `t0_ms_mean`가 들어간다. `bench capi`도 phase0를 켜고 C ABI 이벤트의 4스칼라와 `onset_fft_count` 일치를 검사한다. **`parity` 경로는 기본 OFF(phase0=false) 그대로**다.

### `--tempo-adapt` (ASCII 영문 플래그, 기본 OFF)

고정 20 ms 프레임 θ-PLL의 세 시간 창(엔벨로프 평활 3프레임=60 ms, 피크 불응기 5프레임=100 ms, 최소 게이트 연속 4프레임=80 ms)은 200 ms 기준 음절 주기(10프레임)에 맞춰져 있어, 1.5×–2× 배속이나 빠른 발화에서 이웃 음절 피크를 억제한다. `--tempo-adapt`(C ABI `WkRunnerConfig.tempo_adapt=1`)는 PLL이 스스로 추적한 음절 주기 `t_ema_frames_`로 배율 `s = clamp((t_ema_frames_/10)^2, 0.55, 1.0)`을 계산해, 켜져 있을 때만 세 창을 줄인다:
- 엔벨로프 평활: 3프레임(s=1.0) → 2프레임(s≥0.75) → 1프레임(s<0.75)
- 피크 불응기: `round(5·s)` 프레임, 2..5
- 최소 게이트 연속: `round(4·s)` 프레임, 2..4

기준 주기(200 ms) 이상이면 s=1.0이라 동작이 기본 경로와 비트 단위로 같다(`train_clean` 0.34 s 합성은 출력 행 바이트 동일). 기본 OFF 경로·패리티 27필드·기존 계약 테스트는 무변경이다.

**실제 사람 음성 검증 (2026-12-29, 공개 음원 2종, 호스트 Linux x86_64, `wkhush 0.3.1` ABI 4)**
- 입력: ① CCC 39c3 "How To Minimize Bugs in Cryptography Code" MP3 → 16 kHz 모노 앞 240 s 절단 ② 미국 의회도서관 Citizen DJ `loc-jukebox-popular` 공개 도메인 85트랙 연결(1,295.534 s). 각 1×/1.5×/2×는 `ffmpeg atempo`(피치 보존)로 만들었다.
- 지표: 확정 음절(active) `t0_ms` 목록을 배속 배율로 1× 타임라인으로 되돌려 greedy 1:1 매칭(±50 ms) P/R/F1 — dot앱 댓글의 "t₀ 자기일관성 F1 (1× 기준, 50ms)"와 같은 정의로 기준 코드가 댓글 수치를 재현했다(baseline .774/.585 vs 댓글 .7377/.5632, lattice .604/.410 vs .5754/.3771 — CCC 240 s 절단 기준).

| 입력 / 설정 | 1.5× F1 OFF→ON | 2× F1 OFF→ON | 후보 수 1× / 1.5× / 2× (OFF) | 후보 수 (ON) |
|---|---:|---:|---|---|
| CCC 240 s `baseline_echo_off` | .774 → **.830** | .585 → **.758** | 928 / 744 / 607 | 1216 / 1035 / 870 |
| CCC 240 s `lattice5_echo_on` (기본) | .604 → **.731** | .410 → **.623** | 536 / 395 / 337 | 641 / 604 / 489 |
| LOC 85트랙 `baseline_echo_off` | .714 → **.758** | .535 → **.673** | 6107 / 4495 / 3508 | 9511 / 7171 / 5779 |
| LOC 85트랙 `lattice5_echo_on` (기본) | .590 → **.617** | .334 → **.525** | 1693 / 1449 / 1160 | 1873 / 1691 / 1532 |

- 2× 정밀도(precision)도 올랐다: CCC baseline .740→.909, lattice .531→.720; LOC lattice .411→.583.
- 상세 결과: `results/wkhush_tempo_adapt_validation.json`.
- **한계**: 독립 수작업 onset 정답(recall/false split-merge) 없이 1× 대비 자기일관성만 측정했다. 후보 수 증가는 1× 빠른 구간에서도 발생하며(고정 200 ms 창이 억제하던 피크 회복) 진짜 시작음인지 오탐인지는 수작업 기준 대조가 필요하다. `base`/`lattice` 어느 쪽이 정답에 가까운지는 판단하지 않는다. `train_clean` 0.34 s 외 합성(`train_tau140` 등)은 200 ms보다 짧은 간격이 있어 `--tempo-adapt`에서 행이 달라진다.

### `--hint-calib` (옵트인 speaker_hint bc2 격자 재보정, 기본 OFF)

`--fingerprints` 의 `speaker_hint` 는 승인 음절의 러닝 평균 `bc1`/`bc2` 를 4bit×4bit 격자 `(q1<<4)|q2` 로 양자화한 익명 세션 태그다. 기존 `q2 = round((m2+12)*2)` 는 러닝 평균 `bc2` 를 `[-12,-4]` 로 가정했는데, 실제 말/음악에서는 러닝 평균이 그보다 높아 **99–100% 행이 `q2=15` 로 포화**(상위 4비트만 살고 하위 4비트가 죽음)했다. `--hint-calib`(파이프 옵션 `wk_pipe_set_hint_calib`/`wk_runner_set_pipe_hint_calib`)은 `q2` 격자만 `q2 = round((m2+5.2)*2.5)` — 0.4 간격 16칸, 중심 `-5.2 + 0.4k`, 범위 `[-5.4,+1.0]` — 로 바꾼다. `q1` 격자와 다른 모든 키는 그대로다. 기본 OFF 경로는 종전과 **바이트 단위로 동일**하다.

**실제 음원 실측 (2026-12-29, `wkhush 0.3.1` ABI 4, 호스트 Linux x86_64, `--fingerprints [--hint-calib] --fast`)**
- 입력: CCC 39c3 강연 앞 240 s 및 전체 2,403 s, LOC `loc-jukebox-popular` 공개 도메인 85트랙 1,295.534 s; 각 `baseline_echo_off` · `lattice5_echo_on`(기본). 지표는 active 음절 행의 `speaker_hint` 분포.
- 격자 근거: 6런 풀링 러닝 평균 `bc2` 백분위 p0–p99.9 = `-5.14..+1.08`(최댓값 `+1.61`은 첫 프레임 과도값), 60 s 이후 정상 상태 `-4.79..-1.97` → 16칸×0.4로 `[-5.4,+1.0]` 커버.

| 입력 / 설정 | `q2=15` 포화 OFF→ON | distinct hint OFF→ON | `q2` 코드(16) OFF→ON | top share OFF→ON | 엔트로피(bits) OFF→ON |
|---|---:|---:|---:|---:|---:|
| CCC 240 s `baseline_echo_off` | 99.68% → **0.21%** | 10 → **21** | 2 → **10** | 68.9% → **53.0%** | 1.12 → **2.09** |
| CCC 240 s `lattice5_echo_on` | 100.0% → **0.37%** | 6 → **20** | 1 → **12** | 88.9% → **52.9%** | 0.58 → **2.23** |
| CCC 2,403 s `baseline_echo_off` | 99.97% → **0.02%** | 10 → **21** | 2 → **10** | 80.2% → **54.9%** | 0.75 → **1.74** |
| CCC 2,403 s `lattice5_echo_on` | 99.12% → **0.04%** | 7 → **22** | 2 → **13** | 71.8% → **38.6%** | 0.93 → **2.33** |
| LOC 85트랙 `baseline_echo_off` | 100.0% → **0.00%** | 7 → **20** | 1 → **8** | 95.5% → **43.0%** | 0.33 → **1.87** |
| LOC 85트랙 `lattice5_echo_on` | 100.0% → **0.00%** | 7 → **18** | 1 → **5** | 86.2% → **54.5%** | 0.71 → **1.93** |
| **6런 평균** | **99.80% → 0.11%** | **7.8 → 20.3** | **1.5 → 9.7** | **81.9% → 49.5%** | **0.74 → 2.03** |

- OFF 6런 출력은 변경 전(PR #1580) 빌드와 `cmp` **바이트 동일**. ON에서 `speaker_hint` 외 다른 키가 달라진 행 **0/6런**.
- 상세 결과: `results/wkhush_hint_calib_validation.json`.
- **한계**: 격자 상·하한은 공개 실음원 2종(강연 1인 + 음악 85트랙)의 러닝 평균 분포에서 나온 것으로, 그 범위 밖 화자(매우 낮은/높은 평균 `bc2`)는 이전처럼 가장자리로 포화한다(의도된 클램프). `speaker_hint` 는 여전히 익명 세션 태그 프로토타입이며 신원이 아니다. 첫 1–2행(첫 프레임 과도값)은 새 격자에서도 상단 칸에 들어간다(평균 0.11%).

## 정직한 한계

- 모든 RTF/메모리는 **호스트 x86_64 컨테이너 수치**다. Android NDK/ART 실기기 수치는 이 환경에 NDK 가 없어 측정하지 않았다.
- 3,600초 스트림은 2.2초 합성 루프를 반복한 것(Python/JS 스트레스와 같은 방식)이며, 실제 FLEURS 1시간 녹음이 아니다.
- `synth` 명령의 합성기는 Python/JS 와 같은 수식이지만 PRNG(xorshift vs mulberry32)가 달라 합성 자체 카운트(예: echo 11 vs 12)는 참고용이다. **패리티 판정은 Python 이 만든 raw 6개(`parity` 명령)로만** 했다.
- JS 속도는 Node 18.4(PyPI `nodejs-bin`)를 작업 공간에 풀어 3회 중 최소값으로 쟀다. 첫 실행은 JIT 예열로 느리고, 예열 후에는 약 2배 차이다.
- `TempoHinter`(1 B 델타 템포 힌트)는 JS WKCore 와 동일하게 포함했고 패리티 27필드에는 포함되지 않는다.
- Python/JS/C++ 기준본 파일·실데이터는 읽기만 했다(원본 불변).
- 파이프/JNI/C# 검증의 한계: JNI 브리지는 **호스트 스텁 `tests/jni_stub/jni.h`** 로 컴파일·계약 테스트했다. Android NDK 실 `jni.h` +
  ART 실기기 실행은 이 컨테이너에 NDK 가 없어 측정하지 않았다. C# 브리지는 .NET SDK 가 없어 컴파일하지 않았다(헤더 필드 순서를 1:1 로 옮긴 검수용).
- Kotlin 어댑터는 실제 계약 소스 8개 파일을 그대로 컴파일했으나, Android 워커 그래프에 있는 `DictationWorkerTiming`·
  `DictationBacklogMonitor`·`OfflineDictationPipeline.Observation` 모양만 `ContractStubs.kt` 로 대체했다. 앱 UI/아카이브/IME/실제
  마이크 경로에는 아직 연결하지 않았고(기본 경로 무변경), 실기기 화면 검증은 하지 않았다.
- `wkhush` CLI는 **Linux x86_64 호스트**와 **Windows x64 CI(`script_selftest`, mingw g++)** 에서 빌드·계약 테스트를 거쳤다.
  Android NDK arm64-v8a · macOS 실빌드와 C# 브리지 컴파일(.NET 없음)은 하지 않았고, 같은 소스·같은 CMake 타깃을 쓰는
  가이드만 두었다(PLATFORMS.md).
- `--speak` 는 **stderr 훅 줄(+TTY BEL)** 까지의 프로토타입이며 실제 속삭임 TTS(모바일/데스크톱 음성)는 어댑터 몫이다. Android 어댑터(`WkhushSpeakBridge`)는 `--speak`가 명시된 `exec wkhush` 실행이 끝난 뒤 stderr 훅 줄을 기존 `SpeakTool` TTS로 보낸다(실시간 스트리밍 중 발화·실기기 재생은 미측정).
- `--self-echo` 는 **무음 합성 루프백**으로만 검증했다(폰 스피커·마이크 실재생 0). wkhush 자기 목소리는 합성 토큰(결정적 wkhush 음성 대역)이고, 실제 TTS 목소리·실기기 스피커-마이크
  루프백 지연 분포·실방 잔향에서는 보정이 필요하다. 참조 마커는 메모리 링(64슬롯)에만 있어 장시간 스트림에서는 오래된 참조가 덮어써진다(지연 검출 창 20~400 ms 밖이면 불필요).
  겹침 시 사용자 보호는 국소 파형 대조 기반의 보수적 휴리스틱이며, 겹침이 심하면 자기 목소리 일부를 놓칠 수 있다(오제거보다 미검출을 택함).
- `--fingerprints` 12키는 기존 이벤트·8밴드 에너지에서 뽑은 **프로토타입 스칼라**다. `bc[1..6]`은 r10 산식 그대로지만 단일 경계 프레임 값(발화 평균 토큰 아님),
  `vtl_est`·`speaker_hint`·`noise_mask`는 보정·검증 전 프록시이며 화자 식별·의학적 추정·인식률 주장이 아니다. `--hint-calib` 으로 보정한 것은 `speaker_hint` 의 `bc2` 격자뿐이며, 그 범위도 공개 실음원 2종의 러닝 평균 분포에서 유도한 것이다.
- ABI를 2로 올렸다(`WkCapiEvent` 끝에 `bc[6]`, `vtl_est` 추가); `results/bench_all.json`의 `abi_version: 1`은 그 저장 기록 당시 값이다.
- **ABI 3**에서 `WkCapiEvent` 끝에 `t0_ms/ipc/mixed_guard/aligned_residual`, `WkRunnerConfig` 끝에 `phase0`, `WkRunnerStats` 끝에 `onset_fft_count`를 추가했다(append-only). 기본 OFF 경로·패리티 27필드는 무변경이다.
- **ABI 4**에서 `WkRunnerConfig` 끝에 `tempo_adapt`(1)만 추가했다(append-only, 기본 0). `WkCapiEvent`·`WkRunnerStats`·기본 경로·패리티 27필드는 무변경이다.
- **음절 t₀(phase0)의 한계**: `t0_ms`·`ipc`·`mixed_guard`·`aligned_residual`은 합성 임펄스/온셋/반사/사인/노이즈 단위 테스트와 `train_clean`·`train_tau140`·3,600초 합성 스트림에서만 검증한 **진단 스칼라**다. 실제 사람 음성(FLEURS 등)에서의 잔차 분포·오플래그율·인식률 영향은 측정하지 않았다. 합성 모음(`train_clean` 등)은 위상이 무작위인 지속 하모닉이라 t₀가 창 중심(≈이벤트−10 ms)으로, `mixed_guard`는 0.35–0.99로 나온다 — 이 값은 "첫 어택의 임펄스성"을 판단하는 신뢰도이지 음절 인식 정답이 아니다. 3,600초 스트레스의 `µs/onset`(7–12 µs 추가분, 전체 ≈320 µs/onset)은 호스트 x86_64 수치이며 모바일에서는 미측정이다. `t0_ms`는 스트림 절대 시각(ms)이고 추정 불가 시 0, `mixed_guard`는 1, `aligned_residual`은 π(3.142)이다.

## Releases

`RELEASE_VERSION` is the release marker. When a push to `main` changes it, the `wkhush builds` workflow builds all legs,
checks that the built program reports that version, and publishes the prerelease `wkhush-v<version>` (never "latest") with
`SHA256SUMS`. To release, set `kWkhushVersion` and `RELEASE_VERSION` to the same value and write that version's lines in
`RELEASE_NOTES`. An existing tag or release is
never changed.

If the publish step fails:

- **HTTP 403 "Resource not accessible by integration"**: `main` got a workflow change after the released commit, and the
  run's token may not make a tag there. A re-run fails the same way. Merge a change to `RELEASE_VERSION` that keeps the
  version (add an empty line): the new run releases the new head of `main`.
- **"STOP: a release for ... exists"** with a draft on the Releases page: `gh` removes its draft when an upload fails, but a
  cancelled or timed-out job can leave one. Delete the draft, then re-run the failed job.
- **"STOP: the tag ... exists"** and no release: check what the tag points to. To release that commit again, delete the
  tag, then re-run the failed job.

### v0.3.2 live provisional resonance candidates

See [RESONANCE_CANDIDATES.md](RESONANCE_CANDIDATES.md) for the additive live acoustic candidate bank, C ABI query interface, unchanged legacy NDJSON and validation scope.

## 2026-12-30 현황 — 실측 추적 · 열린 PR · 놓친 것(Gaps)

> 이 절은 2026-12-29~30 WK-Hush 1024의 검증 완료분(머지)과 검수 대기분(OPEN PR)을 한눈에 추적한다. 모든 수치는 **호스트 x86_64 + 합성 입력 또는 공개 음원(일반 발화·음악)** 실측이며, **실제 사람 속삭임 WER·음절 정확도 %와 폰 ARM 실시간 연결은 아직 미측정**이다. 상세 기록은 [연구일지](../whisper-domain/RESEARCH_JOURNAL.md).

### 머지 완료 (main)
- **1,024트랙** `#1581`(carries `#1579`): 1,024×30초=30,720초 오디오를 4스레드 5.080 s wall(**6,048×**)·1스레드 13.389 s(2,294×), peak RSS **151.6 MB**, 루프 중 힙 할당 **0**, overflow 0.
- **`--tempo-adapt`** `#1585`(carries `#1580`, ABI 4): CCC 240 s 2× F1 .585→.758(baseline)·.410→.623(lattice), LOC 85트랙 2× .334→.525(lattice). 1× 대비 자기일관성이며 수작업 onset 정답 아님.
- **`--hint-calib`** `#1590`(carries `#1586`): `q2=15` 포화 6런 평균 **99.80% → 0.11%**, 고유 힌트 7.8→20.3, `bc2` 격자 `[-5.4,+1.0]`(0.4 간격). 기본 OFF.
- **음절 t₀ `--phase0`** `#1541`(ABI 4): 3,600초 accepted 4,909 == onset_fft 4,909(ratio 1.000), 힙 0, ~2,300×; 임펄스 시간 이동 dt0 1.000000/2.000000 ms(오차 <1e-14).
- **`--self-echo`** `#1522`: 무음 합성 루프백 자기 제거 100%, 오제거 0/10·0/5, 계약 38/0.
- **v0.3.2 live provisional resonance/rhythm** `#1614`: 확정 음절 투표·ABI 4·NDJSON stdout 무변경, 합성 72비교·이전 NDJSON 963행 바이트 동일.
- **폰 `wkhush.wasm` ABI 4 교체(wkpkg, 2026-12-30 01:10~01:25 KST)**: wasm **187,305 B**(sha256 `1155f323…`), 이전 ABI 2는 `.bak` 보존. 실기기 `capi` ABI v4 PASS, 무인자 `exec wkhush`(3,600초 stress+phase0) **3.613 s = 996.46× 실시간**, allocs 0·overflow 0·crash 0·accepted 4,909.
- **WK15OBS1 read-only advisory** `#1618` + v0.3.2 검수 3건: `auto_accept 0`, `productQualified=false`·`productionAlignment=null` 유지, JVM 10/10.
- **Rank15 `main_pool.sqlite` Release v1** `#1635`: 태그 `rank15-main-pool-v1-20261230`, **114,575행**, gzip **28,335,015 B**, 합성 99.77% + Google FLEURS `ko_kr` 파생 스케치 **260행(0.23%, CC-BY-4.0)**, 원음 없음.
- **물리 속삭 합성기 v1 `#1620` → v2 `#1630`**(`experiments/wkhush-phys-whisper-synth/`): 11,172 한글·`priority.csv` 가중·혼동 16그룹·화자지문 7프로파일, 22/22 PASS.
- **실기 트래커/관측 수집** `#1627`·`#1628`: Silero와 무관한 ABI 4 트래커 입력(숫자만, p95 ≤50.12 µs/20 ms), Silero 이전 유계 Rank15 코드 수집(자동 확정 0).

### 열린 검수 PR (미머지)
- **`#1651`** `--lowfreq-guard`(4차 버터워스 ~500 Hz HPF → SNR 0 dB에서 voiced 0→**100%**, whisper 0→**93.8%**, +5 dB 25/12.5→100/93.8%) · `--whisper-onset`(무성 100–140 ms 모음 1/4→**4/4**). 기본 OFF.
- **`#1652`** 합성기 v3: ㅐ/ㅔ 분리·받침 코다 4범주·`--weight-mode factorized`·`--preset whisper-multitempo`, 30/30 PASS.
- **`#1654`** `--ortho`(coda 2b + hell 1b + voice 2b): **Top-3 축소는 기각**(ㅏ/ㅓ 97.2→2.8% 붕괴, `dur` 1b는 변별 0으로 폐기), 기존 8밴드 Top-5 유지 + ortho 5b → MI 2.92→3.64 bit, 참조 tokab **222/222**, 받침 유무 100%, murmur 100%, hell 이중모음 24/24, voiced↔whisper 100%, 3,600초 **2,246×**(allocs 0).
- **`#1660`** 합성기 v4(#1652 스택): 남·여·아이·노인 5군집 + 성도 길이·입술·비강·`--wall-loss` 구강벽 손실, 39/39 PASS. **진행 중.**
- **`#1661`** 논문·연구일지 2026-12-29~30 업데이트 + Gaps 체크리스트(문서 4파일, OPEN).
- **`#1665`** synth v2.1 실사람 보정(head `cb41f1a6`, `#1662`/`#1660` 스택): FLEURS `ko_kr` 24문장에서 v2의 과적합(+11.3%)을 적발하고 Y1(F0 floor −0.5 st·여성 210 Hz·H1/H2 1.35/1.1·F6 5.5 kHz·release 90 ms)로 사람 2,297.4 dB²(v2 대비 −9.1%, 개선 23/24; base 대비 +1.2%), `--wall-loss 0.4` 동반 2,153.5(base 대비 −5.1%). Edge 문장 2,822.1(−4.0% vs v2), gTTS·18항목은 의도된 후퇴. 계약 137/0·CLI 331/0·WASM PASS, 기본 OFF 36클립 SHA 동일.
- **`#1672`** 합성기 v5 자음 조음 로커스 전이 + 조음동화 + `stt-natural` 프리셋(`#1660` 스택, head `c7a1d53d`): 일반 STT 6모델에서 v3 최고 단어 exact 16.7%(Whisper turbo)·pure_whisper 0%(자연 Edge-TTS 75–100%)→ v5는 faster-whisper small 빈 출력 78→49%·단어 jCER 0.902→0.745 개선, turbo 단어 exact 11.1→0%·sherpa jCER 0.781→0.964 악화. 47/47 PASS.
- **`#1678`** Rank15 verified-hit 관측 계약·멀티답 정렬 스펙(head `adc83388`, OPEN): exact 부분 인덱스 `confirmed_exact_search`·72질의 디스크 p95 36.818→0.0457 ms. 단 `confirmed-pair` 필터의 first-mover 멀티답 은폐(쇰 1회 확정 후 3답 은폐)가 재현됐고, `speed=2` 근사 recall@24 77.29%·갤러리 22.33% distance=0 동률. 3계층 read-only 조인(official / exp_<agent> / local_owner + `error_notebook`)·`uint16` bit 15 `non_t0_resonance`는 연구일지에 보충 스펙으로 기록(미구현).

### 2026-12-30 오후 추가 실측
- **실사람 잔차 검증(v2→v2.1)**: Google FLEURS `ko_kr` 24문장(남 12/여 12, CC-BY-4.0, 원음 미커밋). v2(`a81fd40`)는 18항목 Edge 54쌍 −23.2%였지만 사람 24문장 **+11.3%(2,269.4→2,526.7 dB²)** 로 부분 과적합. `ΔdB = ref − synth` 부호 오인 정정으로 **F5 3.3 kHz 유지·F6 5.5 kHz**. v2.1 사람 **2,297.4(−9.1% vs v2, 23/24)**, Edge 문장 2,822.1(−4.0%), gTTS 3,439.0·18항목 1,892.0(후퇴). 사람에게도 유효했던 것: 3.2 kHz+ 유성 배음 확장 0.00020→0.00032(사람 0.00033), HNR 10.45(사람 10.17), 기식 게이팅 무해.
- **일반 STT 6모델·v5 A/B**: 위 `#1672` 참고. 6모델 = faster-whisper tiny/base/small int8, whisper.cpp large-v3-turbo q4_0, sherpa-onnx ko zipformer int8, vosk small-ko.
- **Band 0(성대음) 제외 유사검색 `B2_drop7_rank`**(읽기 전용 A/B): Band 0을 빼고 남은 7밴드 상대 순서를 재정렬. eSpeak pool 3,256음절에서 whisper→voiced **top1 3.09→21.28%(×6.9)·top5 11.72→49.55%(×4.2)·recall@24 26.70→70.89%(×2.66)**, whisper speed=2 top1 0.94→10.97%(×11.7)·recall@24 15.55→51.10%. voiced→voiced 무회귀가 아니라 상승(top1 51.52→63.62%, top5 83.49→94.53%). `wkhush synth` 114음절 whisper→voiced top1 14.91→28.32%. **distance=0 충돌 그룹 308그룹·632라벨 변화 0**, 고유 토큰 2,934/3,256 동일, 단 top-1 tie 17.3→26.5% → 동률 포함 멀티답 후보 필수. 저장 비용 **+14.49 MiB**(원본 8밴드 보존 + `frames_no_band0` +9.73 MiB + 부분 인덱스 +4.75 MiB). 대조 B1 mask0·C dw0.25는 하락, B2s 집합은 과병합(947쌍·최대 24답)으로 기각. **실제 사람 voiced↔whisper 교차 검증은 미측정**.
- **대량 합성 배치 수집**: 74음절 × 135조건 = 10,360클립을 25.3초에 생성·적재. 검출률 45.91%(clean 81.02%·snr15 55.77%·snr5 0.93%), 고유 Rank15 토큰 8,170·`main_pool` 대비 신규 **8,169(99.99%)**, 멀티답 충돌 675그룹(최대 12라벨; clean 참조조건은 받침 중화 동음 3그룹뿐), 조건 1개 변경 시 Levenshtein 0.75~0.80 → 파생 인덱스 필요성 근거.
- **선행 연구 대비 독창성(Novelty) 점검**: 네 축(ordinal/subband-rank 지문 · F0 없는 속삭임 인식/물리 합성 · 0바이트 t₀/비트 플래그 음절 인덱스 · 3계층 read-only 조인+오답노트·멀티답 보존)의 개별 요소는 선행 연구·표준 기능이 있으나(Haitsma & Kalker 2002, Wang 2003, Itoh et al. 2001, Vestman et al. 2018, Klatt 1980, Bello et al. 2004/2005, McGraw et al. 2016, Mangu et al. 2000, SQLite ATTACH 문서 등), 이 네 축을 하나의 온디바이스·비신경망·결정론적 파이프라인으로 묶은 사례는 검색 범위 내 미발견. 상세 표는 [연구일지 → 선행 연구 대비 독창성](../whisper-domain/RESEARCH_JOURNAL.md).

### 놓친 것 (Gaps) — 미측정·미구현
- 실제 사람 **속삭임 WER·음절 정확도 % 미측정**(다화자 남/여/연령대 교차 실음원 포함). FLEURS `ko_kr` 24문장은 일반 낭독 잔차 검증(v2.1)일 뿐 인식 정확도가 아니다.
- **Band 0 제외 파생 인덱스·3계층 read-only 조인·오답노트·`uint16` bit 15 플래그 미구현** — Band 0 A/B는 합성 실측뿐(사람 voiced↔whisper 교차 미측정), `#1678`은 `confirmed-pair` 필터의 first-mover 멀티답 은폐가 재현됨.
- 폰 실시간 받아쓰기에 `wkhush`/`WK15OBS1` advisory **미연결**(`productQualified=false`); 폰 wasm은 bench(stress/phase0/capi) 경로만 확인, CLI 플래그 미노출.
- ARM 실기기에서 `--lowfreq-guard`/`--whisper-onset`/`--ortho` **지연·배터리 미측정**(호스트 x86_64 + 합성 수치만).
- 파열 받침 조음 위치(`각/갇/갑`, 22.2%)·중화 동음(0%) 구별 불가.
- `speaker_hint` 1바이트(4+4 bit) 정보량 한계 — 거친 스타일 근사만, 정밀 화자 복제·식별 불가.
- `--ortho` 0 dB 저역 노이즈 일치 50.0%(기본 Top-5 85.6%보다 낮음)·VTLN 0.85 붕괴(1.8–7.2%).
- C++20 `synth_korean.hpp`(오프라인 프롬프트 읽기 + `--speaker-hint`/`--ortho-voice` 라운드트립 + `--pitch-track`) 미구현, 일반 STT 교차 검증 진행 중.
- 열린 검수 PR 10건(`#1634`·`#1637`·`#1638`·`#1643`·`#1644`·`#1649`·`#1651`·`#1652`·`#1654`·`#1660`) 머지 대기, `#1613` Draft CI `numpy` 미가드 잔여, 번들 `gh` CLI 로그인 브리지 미구현, `wkadb` PR-C 미구현.
