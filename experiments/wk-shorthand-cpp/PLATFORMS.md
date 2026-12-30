# `wkhush` 멀티플랫폼 빌드/문서 매트릭스

`wkhush` CLI는 **`experiments/wk-shorthand-cpp/` 코어(헤더 3개 + C ABI 2파일 + 파이프 1파일)를 그대로
감싸는 얇은 실행 파일**이다. 플랫폼마다 소스는 같고 컴파일러/래퍼만 다르다.

> 공식 명칭 **`WK-Hush 1024`** — Wisdom Kernel Hush Shorthand 1024 Tracker · 위즈덤커널 허쉬 속삭속기 1024 트래커 (`wkhush`는 CLI 실행 파일 이름)

| 플랫폼 | 형태 | 이번 PR에서 한 것 | 상태 |
| --- | --- | --- | --- |
| Linux `x86_64` | `wkhush` CLI (`C++20 -O3`) | 실제 빌드 + 계약 테스트 PASS | **실측 완료** |
| Android `arm64-v8a` | NDK `wkhush` 실행 파일 + `libwk_shorthand_jni.so` + Kotlin 어댑터 | CMake 타깃/NDK 명령 추가, 문서화 | 빌드 가이드 (NDK 없음, 미빌드) |
| Windows `x64` | `wkhush.exe` + C# P/Invoke (`WkShorthandNative.cs`, ABI 4) | CI `script_selftest`(windows-latest, mingw g++ 15.2.0)에서 `build.sh`로 전 타깃+`wkhush.exe` 빌드 OK, `wk_wkhush_contract_test` 221/0 PASS, `test_wkhush_cli.py` 102/0 PASS(SIGINT 6개만 skip). C# 브리지 ABI 3 반영·MSVC 명령 문서화 | **CLI 빌드/테스트 CI 완료** · C# 미컴파일 (.NET 없음) |
| macOS `arm64 / x64` | `wkhush` CLI (`clang++ -std=c++20`) | 같은 소스(`unistd.h` isatty 분기) + CMake, 명령 문서화 | 미빌드 (macOS 호스트 없음) |
| Web / 오프라인 미니앱 | `wk-shorthand-local.html` + 피클 미니앱 `🤫 wkhush` | 기존 웹 분석기/미니앱 유지, CLI와 같은 JSONL 계약 문서화 | 기존 완료 (변경 없음) |

> 정직한 범위: 이 컨테이너에는 Linux x86_64 + `zig c++`(0.17.1, clang 프런트엔드)만 있다.
> **Windows x64는 PR의 CI `script_selftest`(windows-latest, mingw g++ 15.2.0)가 `build.sh`로 `wkhush.exe`·
> `wk_wkhush_contract_test`를 빌드하고 `tests/test_wkhush_cli.py` 계약 테스트를 실행**해 PASS를 확인했다
> (SIGINT 테스트만 posix 전용이라 skip). Windows에서 stdin PCM이 CRT 텍스트 모드로 손상되던 문제는
> `_setmode(_O_BINARY)`로 고쳤다. Android NDK · C#(.NET) · macOS 호스트에서는 **빌드/실행하지 않았고**,
> 아래 명령은 같은 소스·같은 CMake 타깃을 그대로 쓰는 재현 가이드다. 실기기 수치(지연·배터리·TTS)는 측정하지 않았다.

---

## 공통 소스

| 파일 | 역할 |
| --- | --- |
| `tools/wkhush_cli.cpp` | CLI 본체 (`--shorthand --jsonl --fingerprints --phase0 --tempo-adapt --hint-calib --ortho --speak --self-echo`, stdin/WAV/RAW/synth 입력, SIGINT, fail-closed 파싱) |
| `wk_shorthand_capi.h/.cpp` | C ABI (ABI 4: `WkCapiEvent` 끝에 `t0_ms/ipc/mixed_guard/aligned_residual`, `WkRunnerConfig` +`phase0`/`tempo_adapt`, `WkRunnerStats` +`onset_fft_count`), `WK_CAPI_EV_SELF_VOICE`, `wk_runner_set_pipe_fingerprints`/`_self_voice`/`_phase0`/`_hint_calib`, 옵트인 `--ortho` additive (`wk_runner_set_ortho`/`_pipe_ortho`/`flush_ortho`/`ortho_count`/`last_ortho` + `WkOrthoToken`, ABI 4 구조체 무변경) |
| `wk_shorthand_pipe.h/.cpp` | NDJSON 파이프 (기본 8키) + 옵트인 지문 확장 12키 + 옵트인 자가음성 확장 4키 (`self_suppressed`, `self_lag_ms`, `self_sim`, `self_ref`) + 옵트인 **음절 t₀(Syllable T-zero)** 확장 4키 (`t0_ms`, `ipc`, `mixed_guard`, `aligned_residual`) + 옵트인 **직교 토큰 `--ortho`** 확장 4키 (`ortho_coda`, `ortho_hell`, `ortho_voice`, `ortho_bits`) + 옵트인 `--hint-calib` speaker_hint `bc2` 격자 재보정(기본 OFF) |
| `self_voice.hpp` | Self-Echo Suppressor (참조 마커 메모리 링, 20~400 ms 지연 정규화 상관, 파형 대조·국소 우세 검증) |
| `self_voice_scenarios.hpp` | 무음 합성 루프백 시나리오 6종 (폰 스피커·마이크 호출 0) |
| `lattice_runner.hpp`, `theta_pll_bezier.hpp`, `synth.hpp`, `ortho_token.hpp` | 기존 C++20 코어 (8밴드 에너지에서 `bc[1..6]`·`vtl_est`만 추가 계산, 기존 수치 불변) + `Phase0Analyzer` **음절 t₀** (옵트인·온셋당 512-pt FFT 1회·고정 버퍼·힙 할당 0) + `OrthoAnalyzer` **직교 토큰** (옵트인·고정 버퍼·스텝 중 힙 할당 0, `ortho_token.hpp`) |

---

## 1) Linux `x86_64` — 실측 완료

```sh
# g++/clang++ 가 있으면 그대로, 이 컨테이너는 zig c++ 를 썼다.
CXX="zig c++" ./build.sh           # -> ./wkhush, ./wk_wkhush_contract_test, ./wk_self_voice_contract_test, ./wk_phase0_contract_test 등
./wk_wkhush_contract_test          # C++ 파이프/지문 계약 테스트
./wk_self_voice_contract_test      # C++ 자기 목소리 계약 테스트 (무음 합성 루프백 케이스 ①②③)
./wk_phase0_contract_test          # C++ 음절 t₀(Syllable T-zero) 계약 테스트 + 3,600초 스트레스
./wk_ortho_token_contract_test     # C++ 직교 음절 토큰(coda/hell/voice) 계약 테스트 + 3,600초 스트레스
python3 tests/test_wkhush_cli.py   # CLI 계약 테스트 (stdin/WAV/SIGINT/fail-closed 포함)
```

CMake:

```sh
cmake -S . -B build && cmake --build build --target wkhush wk_wkhush_contract_test
```

실행 예:

```sh
./wkhush --shorthand --synth train_clean --fast
./wkhush --shorthand --jsonl --synth train_clean --fast | jq .kind
./wkhush --shorthand --jsonl --fingerprints --synth train_tau140 --fast > out.jsonl
./wkhush --shorthand --jsonl --phase0 --synth train_clean --fast              # 음절 t₀ 4키
./wkhush --shorthand --jsonl --ortho --synth train_clean --fast               # 직교 토큰 4키 (coda/hell/voice/bits)
./wkhush --shorthand --jsonl --speak --synth loop          # Ctrl+C 까지 실시간, speak 훅은 stderr
./wkhush --shorthand --jsonl --speak --self-echo --synth self_loop_140 --fast   # [wkhush 목소리] 태그
./wkhush --shorthand --speak --self-echo --synth self_loop_140 --fast           # 텍스트 [wkhush 목소리]
./wkhush --shorthand --jsonl --wav speech16k.wav --fast
arecord -f S16_LE -r 16000 -c 1 -t raw | ./wkhush --shorthand --jsonl --stdin
```

---

## 2) Android `arm64-v8a` — NDK 가이드 (미빌드)

`CMakeLists.txt`의 `wkhush` 실행 타깃은 `if(ANDROID)` 밖에 있어 NDK 툴체인에서도 그대로 빌드된다.
JNI 라이브러리(`libwk_shorthand_jni.so`)와 Kotlin 어댑터는 기존 브리지(`wk_shorthand_jni.cpp`,
`bridges/jni/WkShorthandNative.kt`, `bridges/kotlin/ShorthandPipeAdapter.kt`)를 쓴다.

```sh
cmake -S experiments/wk-shorthand-cpp -B build-android \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24
cmake --build build-android --target wkhush wk_shorthand_jni
adb push build-android/wkhush /data/local/tmp/wkhush
adb shell "chmod +x /data/local/tmp/wkhush && /data/local/tmp/wkhush --shorthand --jsonl --synth train_clean --fast"
```

- 앱내 스트리밍은 `libwk_shorthand_jni.so` + `ShorthandPipeAdapter` (기존 경로) 그대로.
- `--fingerprints` 12키는 `wk_runner_set_pipe_fingerprints(h, 1)` 한 줄로 켠다 (JNI 브리지에는 아직 노출 안 함).
- `--hint-calib`(`speaker_hint` `bc2` 격자 재보정)는 `wk_runner_set_pipe_hint_calib(h, 1)` 한 줄로 켠다(기본 OFF, JNI 브리지 미노출).
- `--ortho`(직교 음절 토큰: `ortho_coda`/`ortho_hell`/`ortho_voice`/`ortho_bits`, dur 비트 없음)는 `wk_runner_set_ortho(h, 1)` + `wk_runner_set_pipe_ortho(h, 1)` 로 켠다(기본 OFF, JNI 브리지 미노출, ABI 4 구조체 무변경).
- `--speak` 훅(Android): CLI는 `WKHUSH_SPEAK syl id=… t=… votes=…` 줄을 stderr로 보낸다.
  앱 어댑터는 `ExecTool.runWasm` → `WkhushSpeakBridge` → 기존 `SpeakTool.kt`(`speak` 도구, `TextToSpeech.speak`)로
  이 줄을 받아 속삭임 톤 프리셋(rate 0.85 · pitch 0.90 · volume 0.35)으로 발화한다. `--speak`를 명시한 실행에서만 동작하고
  기본 OFF이며, JVM 단위 테스트(`WkhushSpeakBridgeTest`)만 거쳤고 실기기 스피커 재생은 미측정이다.
- 한계: NDK 실 `jni.h`/ART 실기기 빌드·지연·배터리는 미측정(이 컨테이너에 NDK 없음).

---

## 3) Windows `x64` — mingw/MSVC + C# P/Invoke

- **CI 실측**: `script_selftest`(windows-latest, mingw g++ 15.2.0)에서 `bash build.sh`가 `wkhush.exe` 와
  `wk_wkhush_contract_test` 포함 전 타깃을 빌드했고, C++ 계약 테스트 **221/0 PASS**, `python tests/test_wkhush_cli.py`
  계약 테스트 **102/0 PASS** (base/fp/text/speak/오류/WAV/stdin; posix 전용 SIGINT 검사 6개만 Windows에서 skip).
- C++ CLI는 `_WIN32`에서 `stdin/stdout`을 `_O_BINARY`로 열어 raw PCM과 NDJSON `\n`을 바이트 그대로 다룬다.

C++ CLI (`wkhush.exe`):

```bat
cl /nologo /std:c++20 /O2 /EHsc /I. tools\wkhush_cli.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp /Fe:wkhush.exe
wkhush.exe --shorthand --jsonl --synth train_clean --fast
```

CMake (Visual Studio 2022 x64):

```powershell
cmake -S . -B build-win -G "Visual Studio 17 2022" -A x64
cmake --build build-win --config Release --target wkhush
```

C# P/Invoke 브리지: `bridges/csharp/WkShorthandNative.cs` (ABI 4 반영).
- `WkCapiEvent`에 `bc1..bc6`, `vtl_est`(ABI 2) + `t0_ms`, `ipc`, `mixed_guard`, `aligned_residual`(ABI 3), `WkRunnerConfig.tempo_adapt`(ABI 4), `AbiVersion = 4`.
- `wk_pipe_set_fingerprints(p, enabled)`, `wk_pipe_fingerprints_enabled(p)`,
  `wk_runner_set_pipe_fingerprints(h, enabled)` P/Invoke 추가.
- `wk_pipe_set_hint_calib(p, enabled)`, `wk_pipe_hint_calib_enabled(p)`,
  `wk_runner_set_pipe_hint_calib(h, enabled)` P/Invoke 추가(ABI 구조체 변경 없음).
- `new WkShorthandPipeSession(fingerprints: true)` 로 지문 행을 켠다(기본 OFF);
  `hintCalib: true` 면 `speaker_hint` 의 `bc2` 격자를 재보정한다(기본 OFF).
- 네이티브 라이브러리 이름 `wk_shorthand` (예: `wk_shorthand.dll` — 같은 3개 소스를
  `add_library(wk_shorthand SHARED wk_shorthand_capi.cpp wk_shorthand_pipe.cpp)` 로 빌드하고 export 정의 추가).
- `--speak` 훅(Windows): CLI는 같은 `WKHUSH_SPEAK` stderr 줄을 낸다; 콘솔/서비스 호스트가
  `Console.Beep` 또는 SAPI `System.Speech` 로 연결하는 자리다 (미구현).
- 한계: 이 컨테이너에는 MSVC/.NET SDK가 없어 **컴파일하지 않았다** (헤더 필드 순서를 1:1로 맞춘 검수용).

---

## 4) macOS `arm64 / x64` — clang++ (미빌드)

```sh
clang++ -O3 -std=c++20 -pthread -ffp-contract=off -I. \
  -o wkhush tools/wkhush_cli.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp
./wkhush --shorthand --jsonl --synth train_clean --fast
```

또는 `cmake -S . -B build-mac && cmake --build build-mac --target wkhush`.
소스의 POSIX 분기(`<unistd.h>`, `isatty`, `sigaction`)는 macOS에서 그대로 컴파일된다.
- `--speak` 훅(macOS): 같은 stderr 줄을 `say -v Whisper` 등으로 연결하는 자리(미구현).
- 한계: macOS 호스트가 없어 미빌드. `-ffp-contract=off`는 기존 패리티 보존용이다.

---

## 5) Web / 오프라인 미니앱 (기존 완료)

| 구성 | 경로 | 관계 |
| --- | --- | --- |
| 단일 오프라인 HTML 분석기 | `tools/wk-shorthand-local/wk-shorthand-local.html` | 같은 θ-PLL+lattice+echo 로직(JS), 합성/파일 분석. 외부 요청 0 |
| 미니앱 `🤫 wkhush` | `miniapps/wk-shorthand/index.html` (로컬, 미공개) | HTML 버전을 앱 화면으로 띄움(합성/파일 모드) |
| CLI | `wkhush --shorthand --jsonl` | 데스크톱·파이프용. 웹은 바이너리가 아니라 HTML/미니앱이 대응 |

NDJSON 계약(기본 8키 + 옵트인 지문 12키)은 웹 분석기의 이벤트 스키마와 같은 필드 이름
(`kind`, `ts_ms`, `tempo_delta`, `echo_suppressed`)을 쓴다. 웹에서 CLI 바이너리를 빌드하지는 않는다.
