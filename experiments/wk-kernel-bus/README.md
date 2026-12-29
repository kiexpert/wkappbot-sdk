# wk-kernel-bus — 4버스 + 결정론적 `replay` 타임머신

위즈덤커널 미니 OS의 네 버스 **`audio.mix`(마이크/사운드믹서) · `input.bus`(입력기) · `pty.session`(터미널) · `timer.watch`(시간)** 를 하나의 가상 시계·하나의 이벤트 원장 위에 올린 사양 + Node 24 레퍼런스다.
원장 한 줄은 **`{seq, tid, mono_us, bus, op, payload_hash, redacted}` 일곱 필드뿐** — 비밀값·원음·전사 본문 **0 B**.
같은 입력 시퀀스를 가상 시계로 **seek/step/replay** 해 버그 순간의 **동일 상태를 바이트 동일하게** 재도출한다(2회 재생 결과 바이트 동일 · replay 상태 == 라이브 `bus.summary()`).

- 기존 앱 동작 변경 **0** — `experiments/wk-kernel-bus/` 순수 추가. 외부 의존 **0**, **Node 24** ESM.
- **재발명 0** — `wk_host/1` JSONL 경계(#1551) · `wk_host.trace.span/1` 단조 µs 축(#1571) · `wkhush` Self-Echo 참조 마커 링버퍼(`self_voice.hpp`) · `wk-shorthand-cpp` C ABI/C# P/Invoke 패턴(#1487)을 그대로 연결한다.

## 라인업 — 위즈덤커널 전체

| 이름 | 계층 | 하는 일 | 형태 · 위치 | 상태 |
| --- | --- | --- | --- | --- |
| `wk_host/1` | 능력 호스트 경계 | 모든 능력 호출을 한 가지 모양의 불변 JSONL RPC로 통일(버전·권한 협상, 모르는 필드 무시, 단일 감사) | `experiments/wk-host-rpc-v1/` (`wk_host_rpc.mjs`) | #1551 머지 · 레드팀 F-02 #1554/#1568 |
| `wkpkg` | 배포 · 관리 | `exec <name>`가 실행할 `.wasm` 원자적 설치·업데이트·롤백·검증 | `experiments/wkpkg/` (Node 24 CLI) | #1549 머지 · F-01/F-07 #1568 |
| `ui.render/v1` | 화면 | 선언형 UI 슬롯 스키마·검증기·렌더러(APK 재설치 0) | `experiments/wk-ui-slot/` + Android `UiSlotHost` Kotlin | #1550·#1562 머지 · F-03~F-05 #1568 |
| `wkweb` (`web`) | 웹 · 앱 공통 `a11y` | `a11y` 정규 노드를 본체로 CDP·Android를 같은 5동사(`open/find/click/fill/state`)로 | `experiments/wkweb/` + Kotlin `WkwebHost.kt` | #1566 머지 · Kotlin #1569 검수 |
| `trace.span` (`wk_host.trace.span/1`) | 프로파일링 | 고정 링버퍼 스팬(`seq, tid, span_id, parent_id, name, start_us, dur_us, status, mandatory`) · OFF여도 강제 구간 기록 | `experiments/wk-host-trace/` (`trace_ring.mjs`) | 검수 PR #1571 |
| `wkhush` | 입력 · 음성 | 온디바이스 속삭속기 C++20 코어·CLI(`--speak` · self-echo 기준 마커 링) | `experiments/wk-shorthand-cpp/` | 0.3.1 배포 |
| `wkadb` | 기기 제어 (포커스리스) | 무선 ADB · Shizuku 정책·명령 계획·금융앱/포커스 가드 | `experiments/wkadb-wasm/` (WASM 게스트 + 호스트 어댑터) | 프로토 |
| **`wk-kernel-bus`** | **커널 4버스 + 시간** | **`audio.mix` · `input.bus` · `pty.session` · `timer.watch` + 결정론적 `replay` 타임머신** | **`experiments/wk-kernel-bus/` (Node 24 ESM)** | **이 PR** |

## 파일

| 파일 | 내용 |
|---|---|
| `SPEC.md` | v1 사양 — 이벤트 7필드·프라이버시 불변식, 가상 시계, 게이트, 4버스 계약(`audio.mix` 팬아웃·단일 뮤트·기준신호 루프백 / `input.bus` 단일 입구·vault 마스킹 / `pty.session` 30초 캡 없는 스트림·ANSI 1화면·안전 회수 / `timer.watch` 마감·폴링·재시도), `replay`(seek/step), 상태 재도출, **C# 코어 + C++20 링버퍼/실시간 소트(`extern "C"` P/Invoke) 내장 로드맵**, 한계 |
| `kernel_bus.mjs` | 레퍼런스 구현: `createVirtualClock`, `createKernelBus({clock, gate, tid, record_capacity})` → `bus.audio/input/pty/timer` + `record()/jsonl()/summary()/replay()`, `replayTimeline`, `canonicalJson`, `sha256Hex`. 외부 의존 0 |
| `test_kernel_bus.mjs` | Node 24 계약 테스트 **233 체크** (40여 시나리오: 팬아웃·뮤트·기준신호, 비밀값 0 B, PTY 600초 생존·ANSI·회수, 타이머 기한 순서·재시도, 게이트 0 호출, **replay 2회 바이트 동일·라이브 상태 동치**) |
| `README.md` | 이 문서 — 3줄 요약 + 라인업 · 파일 · 검증 · 테스트 범위 |

## 검증

```sh
node experiments/wk-kernel-bus/test_kernel_bus.mjs
# {"suite":"wk_kernel_bus","node":"v24.24.0","v8":"13.6.233.17-node.66","schema":"wk_kernel.bus/1",
#  "record_schema":"wk_kernel.bus.event/1","replay_schema":"wk_kernel.replay/1","pass":233,"fail":0,"failures":[]}

bash scripts/public-safety-scan.sh experiments/wk-kernel-bus     # PUBLIC-SAFETY HITS 0
python3 scripts/private-name-check.py . --owner kiexpert --hash 754961bb6a5574dd   # hits=0
```

- 검증 환경: Node **v24.24.0** (V8 13.6.233.17-node.66), 외부 패키지 0, `.wasm` 0.
- 테스트의 비밀값·마커 문자열은 전부 런타임 합성 상수이며 파일에 실제 비밀 리터럴 0.

## 계약 테스트 범위 (233 체크)

| 절 | 내용 |
|---|---|
| 0 | 스키마 상수·`BUS_NAMES`(4)·`RECORD_FIELDS` 7필드 순서·exports·정규 JSON·`sha256Hex` |
| 1 | 가상 시계: 정수 µs, 기한 순서·동시 기한 등록 순서, 콜백 안 `nowUs()==due`, 과거/뒤로/음수 거부, 취소, 콜백 내 재예약, `seekTo` |
| 2 | **`audio.mix`**: `audio.in` 1회 오픈(2회째 거부)·N소비자 fanout(늦은 구독자)·단일 mute 킬스위치·idempotent·`audio.out` + 기준신호 루프백(`delay_us:0`·같은 `mono_us`·같은 신호)·닫/재오픈·원음 마커 0 B·payload_hash hex64·구독 해제 |
| 3 | **`input.bus`**: keyboard/wkhush/wkweb 단일 입구·공통 seq·모르는 필드 무시·전사 본문 0 B·**secret 마스킹**(구독자 `[redacted]` · vault sink만 원본)·**다른 비밀값 = 같은 해시**·alias·오류 시 0 호출·unsubscribe |
| 4 | **`pty.session`**: spawn/onData/onExit·청크 순서·ANSI 1화면(SGR 소거·커서 이동·wrap·scroll·`K`·`2J`)·**600초 경과 생존(30초 캡 없음)**·입출력 본문 0 B·exit 후 거부·타임아웃 회수(4999/5000 경계·`session_reclaimed`·콜백 0·타이머 0)·exit이 타임아웃 취소·kill 회수 |
| 5 | **`timer.watch`**: 정확한 기한 발화·one-shot `done`·기한 순서·동시 기한 등록 순서·repeat 폴링+cancel·retry 지수 백오프(50→100)와 소진·게이트 거부 0 호출 |
| 6 | **게이트**: `frame`/`text`/`spawn` 거부 시 소비자·구독자·세션 호출 0 + 레코드 0·ctx `bus,op,tid,meta`·비밀값 0·예외 fail-closed·`{allow:true}` |
| 7 | **원장 위생**: 7필드 순서·seq 연속·mono_us 비감소·도메인·jsonl 줄 수·`record()` 복사본·`record_capacity` 드롭·`tid`·기본 시계 |
| 8 | **`replay`**: 4버스 시나리오 원장에서 2회 재생 **바이트 동일**·`state_hash`=sha256(canonical state)·**replay 상태 == 라이브 `bus.summary()`**·`from_seq` seek·`to_seq` step·창 재생·bus별 핸들러 맵·seq 구멍/시각 역행/잘못된 이벤트 거부·여분 필드 무시·동결 입력 불변·핸들러가 보는 가상 시계 == 각 `mono_us` |
| 9 | 모든 API의 모르는 필드 무시 + 레코드에 여분 필드 0 |
| 10 | 적대적 리뷰 회귀: 비밀 플래그 비정상 타입·fanout 중 구독·청크에 걸친 이스케이프/UTF-8·타이머 핸들러·게이트 누락·창 밖 순서 검증 |

## 한계 (요약, 전문은 SPEC 9절)

- Node 24 레퍼런스 프로토타입이다 — Android 앱 런타임은 아직 호출하지 않고, 실제 마이크 PCM·실제 PTY 프로세스는 없다(가상 시계 이산 사건).
- `replay`는 `payload_hash`와 `(bus, op, redacted)`만으로 같은 순서·시각에 핸들러(리듀서)를 다시 돌려 상태를 재도출한다(원문 재주입 아님).
- ANSI 화면은 1코드포인트 = 1칸(폭 2칸 문자·스크롤 영역·대체 화면 미지원).
- C# 코어 + C++20 링버퍼/실시간 소트(SPEC 6절)는 **설계만** 있고 구현은 없다(.NET SDK 부재).

추적: #1432 · 선행: #1551 (`wk_host/1`), #1571 (`trace.span/1`), #1487 (`wk-shorthand-cpp`)
