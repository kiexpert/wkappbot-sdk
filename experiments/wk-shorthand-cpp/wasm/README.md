# WK Shorthand C++20 Core — wasm32-wasi 빌드 (`wkhush.wasm`)

같은 C++20 코어(`bench.cpp` + `wk_shorthand_capi.cpp` + `wk_shorthand_pipe.cpp`)를 **wasm32-wasi**로 빌드한다.
코어 헤더·`capi`·`pipe` 소스는 **wasm 전용 수정 0**이고, `bench.cpp`에만 `#if` 가드 3곳이 들어간다.
음절 t₀(Syllable T-zero, phase0) `Phase0Analyzer` 추가 후 재빌드(`-O3`, strip)는 **176,613 바이트(172.5 KiB)** 다(이전 164,647 B에서 +11,966 B).

## bench.cpp의 `#if` 가드 3곳 (코어 로직 무변경)

| 위치 | 내용 | 이유 |
|---|---|---|
| `multi_track_engine.hpp` include / `cmd_multi` | `#ifndef WK_NO_MULTI` … `multi` 명령은 에러 JSON stub | wasm32-wasi libc++에 `<thread>` 없음 |
| `operator new` | `__wasm__`에선 `std::abort()` | libc++ 예외 런타임(`__cxa_throw`) 없음, `-fno-exceptions` |
| `read_status_kb` (`/proc/self/status`) | `__wasm__`에선 0 반환 | WASI에 `/proc` 없음 (호스트/노드 RSS로 측정) |

## 빌드

```sh
# zig 0.17.1(clang 프런트엔드) 기준. ZIG=/path/to/zig 로 지정하거나 PATH의 zig 사용.
ZIG=/path/to/zig ./build_wasm.sh
```

| 산출물 (`build/`, gitignore됨) | 바이트 | KiB | gzip -9 | 비고 |
|---|---:|---:|---:|---|
| **`wk_shorthand_bench.wasm`** | **176,613** | **172.5** | 65,097 (63.6 KiB) | `-O3 -Wl,--strip-all`, CLI 벤치 (`version/capi/synth/parity/stress/phase0/all`) |
| `wk_shorthand_bench_os.wasm` | 160,977 | 157.2 | 60,792 (59.4 KiB) | `-Os` 크기 최적화 |
| `wk_shorthand_capi_reactor.wasm` | 110,311 | 107.7 | 46,306 (45.2 KiB) | `-mexec-model=reactor`, C ABI만 (`wk_runner_*` export 13개) |

- 컴파일 플래그는 `build.sh`와 같은 `-O3 -std=c++20 -ffp-contract=off -fno-exceptions` (+ `-DWK_NO_MULTI --target=wasm32-wasi -Wl,--strip-all`).
- `-ffp-contract=off` 는 FMA 축약으로 인한 부동소수 1비트 차이를 막아 Python 기준본과의 패리티를 지키는 용도다.
- 빌드된 `wk_shorthand_bench.wasm`의 sha256은 `dd59510c3b221ce354d9c85dd6b73df4060886b1c216626635db352b0bf34943` (phase0 추가 후; 이전 `3bf31cf5…`).
- 음절 t₀(Syllable T-zero) 기본 지표로 `all`에 `phase0` 단계가 추가됐고, Node 24 `node:wasi` `all` 실측(이 호스트): stress 3600s 2.07 s(1,743×), phase0 3600s on 2.07 s/off 1.98 s (µs/onset 18.1), capi ABI v3 PASS, 종료 0.
- wasm import는 `wasi_snapshot_preview1` **13개**뿐이다: `args_get`, `args_sizes_get`, `clock_time_get`, `fd_close`, `fd_fdstat_get`, `fd_fdstat_set_flags`, `fd_prestat_get`, `fd_prestat_dir_name`, `fd_read`, `fd_seek`, `fd_write`, `path_open`, `proc_exit`.

## 실행

두 실행기 모두 같은 wasm 바이트를 돌린다.

```sh
# 1) Node 24 내장 node:wasi (호스트 실측에 사용)
node wasm/run_node_wasi.mjs <parity 폴더> parity --dir /work --out /work/wasm_parity.json

# 2) 13-import JS 심 (node:wasi 없이 동작 — Node --permission 처럼 node:wasi가 막힌 환경용)
cd <parity 폴더>          # 이 폴더가 /work
node /path/to/experiments/wk-shorthand-cpp/wasm/run_wasi_shim.js version capi synth parity stress:3600
#   결과: <cwd>/wasm_parity.json, wasm_stress_3600.json, wasm_capi.json ... (WK_WASM=경로로 wasm 지정)

# 패리티 채점 (두 방법 공통)
python3 tools/compare_parity.py <parity 폴더>/py_ref.json wasm_parity.json --json-out wasm_parity_report.json
```

- `<parity 폴더>`는 `tools/compare_parity.py` 형식의 `py_ref.json` + raw 6개(`train_clean`, `train_tau140`, `vowel_a170`, `train_long70`, `real_clip_0`, `real_clip_1`).
- `run_wasi_shim.js`는 내장 모듈(`node:fs`, `node:path`)만 쓰는 단일 파일 8,169 B이며, `{a,b}` 꼴 중괄호-콤마 리터럴이 0개라 폰 하네스 게이트(brace expansion / 8 KiB)를 그대로 통과한다.
  8 KiB·리터럴 제한은 폰 게이트 사정이므로 이 파일을 편집할 때 지켜야 한다.
- 같은 파일을 안드로이드 앱의 `exec <name>`이 `$HOME/bin/<name>.wasm` 실행 코드로 임베드해 쓴다(`android-appbot/app/build.gradle.kts`가 `assets/wasm/run_wasi_shim.js`로 스테이징). 그때는 파일 끝에 `wkWasiRun(wasmPath, prog, args)` 호출을 덧붙이면 `main()`은 돌지 않고(`if (require.main === module)` 가드) 그 한 번의 실행만 `@@ENV` 줄 없이 guest stdout을 그대로 내보내고 guest 종료 코드를 돌려준다.
  게스트 argv는 `[prog, ...args]`, preopen `/work`는 현재 폴더이며 `path_open`은 그 폴더 밖(접두사가 같은 다른 폴더 포함)을 `EACCES`로 거부한다.
- 폰(Android arm64, Node 24.24.0)은 `node --permission`으로 기동되어 `node:wasi`가 `ERR_ACCESS_DENIED (WASI)`로 막혀 `run_wasi_shim.js`로 실행했다(같은 wasm 바이트·같은 WASI ABI).

## 실측 결과 (2026-12-29, 같은 세션 기준)

### 1) 패리티 — `972/972`, 불일치 0

| 실행기 | 기록 | runs | checks | mismatched | 합계 처리 | 평균 RTF | × 실시간 |
|---|---|---:|---:|---:|---:|---:|---:|
| 호스트 Node 24.24.0 `node:wasi` | `results/wasm_parity_report.json` | 36 | 972 | 0 | 355.822 ms | 0.000504 | **1,985×** |
| 폰 arm64 Node 24.24.0 + JS 심 | `results/phone_parity_report.json` | 36 | 972 | 0 | 633.563 ms | 0.000897 | **1,115×** |
| 네이티브 x86_64 -O3 (같은 세션 재측정) | `results/native_parity_report.json` | 36 | 972 | 0 | 255.533 ms | 0.000362 | 2,764× |

- 입력: raw 6개 × 설정 6개 = 36런 × 27필드 = 972 체크, 오디오 합 706.32초.
- wasm `parity` 출력 JSON은 타이밍 필드를 뺀 나머지가 **네이티브 C++20 출력과 완전히 동일**하다(호스트·폰 모두).
- `capi` 셀프테스트: PASS (events=38: syl 24 echo 11 rej 0 hints 3; accepted 24, raw 35, n_theta_frames 433, peak_tracks 6) — 네이티브와 동일 JSON.
- `synth`: wasm JSON == 네이티브 JSON (타이밍 제외). 3종×7설정 합 143.64초 오디오 → 네이티브 58.3 ms(2,465×), wasm 호스트 84.5 ms(1,699×), wasm 폰 184.7 ms(778×).

### 2) 속도 — 패리티 6×6 세트 (706.32초 오디오, 36런)

| 구현 | 총 처리 시간 | 평균 RTF | × 실시간 | 기준 대비 |
|---|---:|---:|---:|---:|
| 네이티브 C++20 -O3 (x86_64, 같은 소스) | 255.5 ms | 0.000362 | 2,764× | 1.00× |
| **wasm (Node 24.24.0 `node:wasi`)** | **355.8 ms** | **0.000504** | **1,985×** | 1.39× 느림 |
| JS WKCore (`wk-core.js`, Node 24.24.0, 3회 중 최소) | 529.8 ms | 0.000750 | 1,333× | 2.07× 느림 |

샘플별(ms, 6설정 합):

| 샘플 | 오디오 | 네이티브 | wasm | JS(Node 24) |
|---|---:|---:|---:|---:|
| train_clean | 8.66 s | 17.72 | 33.34 | 59.96 |
| train_tau140 | 8.66 s | 24.26 | 33.95 | 52.60 |
| vowel_a170 | 3.20 s | 9.21 | 12.32 | 17.41 |
| train_long70 | 70.20 s | 146.64 | 199.07 | 290.08 |
| real_clip_0 | 13.56 s | 27.97 | 37.44 | 53.33 |
| real_clip_1 | 13.44 s | 29.73 | 39.71 | 56.39 |

### 3) `stress` 3,600초 연속 스트림 (360,000 hop, N=5 + Echo Shadow)

| 실행 | lattice | RTF / × 실시간 | µs/hop | baseline | 기록 |
|---|---:|---|---:|---:|---|
| 네이티브 x86_64 (같은 세션) | 1.560 s | 0.000433 / 2,308× | 4.33 | 1.381 s / 2,607× | `results/native_stress_3600.json` |
| **wasm 호스트 Node 24 (콜드)** | **1.995 s** | **0.000554 / 1,804×** | **5.54** | 1.892 s / 1,902× | `results/wasm_stress_3600.json` |
| wasm 호스트 반복 3회 | 1.999 / 2.032 / 2.012 s | 1,771–1,809× | 5.6 | 1.869–1.926 s | (동일) |
| **wasm 폰 arm64 Node 24.24.0** | **3.389 s** | **0.000941 / 1,062×** | **9.41** | 3.225 s / 1,116× | `results/phone_stress_3600.json` |

- 네 실행 모두 accepted 4,909 · echo 1,637 · rejected 6,544 · raw 13,090 · `heap_allocs_during_steps=0` · `overflow=0` · `ok=true` 로 동일.
- wasm 3,600초 스트림 메모리: wasm 선형 메모리 21.4 MB, 호스트 Node RSS 약 56 MB, 단계 중 힙 할당 0.
- 참고(기존 README 단독 측정, 부하 적은 시점): 네이티브 1.155 s / 3,116×. 같은 세션 비교가 위 표다.
- wasm 내부 타이밍은 WASI `clock_time_get`(호스트 hrtime) 기준이며 호스트 wall 시간과 일치했다.

## 정직한 한계

- `multi`(100트랙 × 4스레드 `std::thread` 팬아웃)는 wasm 빌드에서 제외된다(`-DWK_NO_MULTI`, stub 응답). zig wasi libc++에 `<thread>`가 없고 Node WASI도 wasi-threads `thread_spawn`을 구현하지 않는다.
- wasm `stress`의 `peak_rss_kb` 등 RSS 필드는 0이다(측정 불가; 위 메모리는 호스트 RSS/선형 메모리 기준).
- 폰 수치는 이 컨테이너가 아니라 **Android arm64 실기기(r1762, Node 24.24.0)** 에서 폰 Node `--permission` 환경 + JS 심으로 잰 것이다. 호스트는 `node:wasi` 내장 구현으로 쟀다.
- 타이밍 수치는 같은 세션/x86_64 4 vCPU 컨테이너의 싱글 스레드 값이며 부하에 따라 몇 % 흔들린다(재검증 시 네이티브 2,667× · wasm 2,024×).
- wasm 산출물은 바이너리이므로 **Git에 커밋하지 않는다**(`build/` 및 루트 `.gitignore`의 `*.wasm`). `build_wasm.sh`로 재생성한다.
