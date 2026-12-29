# wk-kernel-bus — 4버스 + 결정론적 `replay` 타임머신 사양

상태: **v1 (2026-12-29)** · 스키마 `wk_kernel.bus/1` · 이벤트 `wk_kernel.bus.event/1` · 재현 `wk_kernel.replay/1` · 추적: #1432
선행: `wk_host/1` (#1551, `experiments/wk-host-rpc-v1/`) · `wk_host.trace.span/1` (#1571, `experiments/wk-host-trace/`) · `wkhush` Self-Echo Suppressor (`experiments/wk-shorthand-cpp/self_voice.hpp`) · `wk-shorthand-cpp` C++20/C# 패턴 (#1487)

위즈덤커널 미니 OS의 남은 네 버스 — `audio.mix`(마이크/사운드믹서) · `input.bus`(입력기) · `pty.session`(터미널) · `timer.watch`(시간) — 를 **하나의 가상 시계·하나의 이벤트 원장** 위에 올리고, 그 원장에서 버그 순간을 **같은 `seq`·같은 `mono_us`로 다시 재현(`seek`/`step`/`replay`)** 하는 결정론적 타임머신을 정의한다.

이 디렉터리는 사양서 + 레퍼런스 구현(`kernel_bus.mjs`) + 계약 테스트(`test_kernel_bus.mjs`)만 담는다. 외부 의존 **0**, **Node 24** ESM. 기존 앱 동작 변경은 **0**이고 어떤 앱 런타임도 아직 이 버스를 호출하지 않는다.

**재발명 0** — 기존에 확정된 경계를 그대로 연결한다.

| 이미 있는 것 | 이 사양에서의 역할 |
| --- | --- |
| `wk_host/1` JSONL 프레임 (`experiments/wk-host-rpc-v1/`) | 버스 연산 하나 = 원장 한 줄. **모르는 필드는 항상 무시**, 닫힌 오류 코드, 응답 키 고정 정신을 따른다. |
| `wk_host.trace.span/1` (`experiments/wk-host-trace/`) | 같은 단조 µs 축(`mono_us`)과 `tid`. 버스 원장은 트레이스와 같은 시간축 위에 놓인다(별도 시계 없음). |
| `wkhush` Self-Echo Suppressor (`self_voice.hpp`) | `audio.out` 기준신호 루프백(`tapReference`)은 그 참조 마커 링버퍼의 **입력원**이다. 지연 0의 기준신호를 같은 `mono_us`로 준다. |
| `wk-shorthand-cpp` C ABI + `WkShorthandNative.cs` (#1487) | C# 코어 내장 로드맵의 `extern "C"` + P/Invoke 1:1 미러 패턴(6절). |
| `ExecTool` 30초 하드캡 | `pty.session` 스트림은 이 캡을 깨는 장시간 세션 계약(4.3절). |

---

## 1. 이벤트 레코드 (`wk_kernel.bus.event/1`)

원장 한 줄은 **정확히 일곱 필드**, 이 순서다. 그 밖의 키는 절대 없다.

```json
{"seq":12,"tid":0,"mono_us":18422310,"bus":"audio.mix","op":"frame","payload_hash":"3f2a…64hex","redacted":false}
```

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `seq` | integer ≥ 1 | 원장 전역 단조 증가, 빈틈 없음(`+1`). 링 용량 초과로 오래된 줄이 밀려나도 `seq`는 되돌아가지 않는다. |
| `tid` | integer ≥ 0 | 쓰레드 식별자. `createKernelBus({ tid })` 기본값, 무효값은 `0`. |
| `mono_us` | integer ≥ 0 | 단조 가상 시계의 마이크로초. 원장 안에서 **비감소**다. |
| `bus` | string | 닫힌 집합 `["audio.mix","input.bus","pty.session","timer.watch"]`. |
| `op` | string | `^[a-z][a-z0-9_.-]{0,31}$`. 버스별 연산 이름(4절). `input.bus`에서는 입력 `kind`(`key`/`text`/`fill`)가 곧 `op`다. |
| `payload_hash` | string | 64자 소문자 hex (`sha256`). 페이로드 지문일 뿐 **원문은 0 B**. |
| `redacted` | boolean | `true` = **비밀값/민감 필드가 마스킹된 뒤** 해시됐다(원문이 지문에도 영향을 주지 않음). |

### 1.1 비밀값 · 원음 · 전사 본문 0 B (구조적 보장)

- 레코드 객체에는 `payload`·`value`·`text`·`data` 같은 필드가 **아예 없다**. 원문이 들어갈 자리가 없다.
- `payload_hash` = 정규 JSON(`canonicalJson`, 키 정렬) 또는 원시 바이트의 `sha256` 지문이다.
  - **음성 원음**(`audio.mix.frame`/`output`)과 **터미널 출력/입력**(`pty.session.output`/`write`)은 원시 바이트의 `sha256`만 남는다 — 원음/본문 바이트 0 B.
  - **전사 본문**(`input.bus` `text`), 키보드 키, `wkweb` `fill` 값도 지문만 남는다 — 본문 0 B.
  - **뮤트 중 마이크 프레임**은 원음 해시조차 남기지 않는다 — 길이와 `{muted:true}` 구조만 지문에 넣는다.
- `pty.session`의 `write`·`output` 지문은 **바이트 수만**(`{bytes:n}`)의 해시다. 키가 한 글자씩 들어오면 내용 해시로 비밀번호를 되읽을 수 있기 때문이다.
- **비밀값은 해시 전에 마스킹한다.** `secret:true` 또는 `vault` 별칭이 붙은 입력은 전달 사본과 지문용 페이로드 모두에서 `key/text/value`가 `"[redacted]"`로 치환된 뒤 해시된다 → **같은 구조의 서로 다른 비밀값은 같은 `payload_hash`** (지문으로 비밀값을 추측할 수 없다), `redacted:true`.
- `redacted:false`인 이벤트도 페이로드 원문은 레코드에 없다(지문만).

### 1.2 원장 API

| 멤버 | 동작 |
| --- | --- |
| `bus.record()` | 원장의 **복사본** 배열(가장 오래된 것부터). 변조해도 내부 원장 불변. |
| `bus.jsonl()` | `record()`의 JSONL 문자열(줄 하나 = 이벤트 하나). |
| `bus.seq` / `bus.recordCount` / `bus.droppedRecords` | 마지막 `seq` / 현재 저장 줄 수 / 밀려난 줄 수 |
| `createKernelBus({ record_capacity? })` | 기본 `8192`줄. 가득 차면 가장 오래된 줄을 버리고 `droppedRecords`를 올린다(`seq` 유지). |
| `bus.summary()` | 라이브 운영 상태 집계(8.3절) — replay가 같은 모양을 재도출한다. |

---

## 2. 결정론적 가상 시계 (`createVirtualClock`)

```js
const clock = createVirtualClock({ start_us: 0 });
```

- 시간 단위는 **정수 마이크로초(µs)**. 벽시계(`Date.now`)를 쓰지 않는다. `nowUs()`가 유일한 시간원이다.
- **이산 사건 스케줄러**: `schedule(due_us, fn)`는 `(due_us, 등록 순서)` 오름차순으로 발화한다. 시간이 같은 두 타이머는 **먼저 등록한 쪽**이 먼저다.
- `advance(delta_us)` / `advanceTo(target_us)`는 `now..target` 구간의 모든 타이머를 기한 순서대로 발화하며, 각 콜백 안에서 `clock.nowUs() === 그 기한(due_us)`다. 콜백이 같은 시각에 새 타이머를 걸면 그 시각에 이어서 발화한다.
- `cancel(id)`는 대기 타이머를 지운다. `pending()`은 대기 수.
- `seekTo(us)`는 **타이머를 발화하지 않고** 시각만 옮긴다(재현 전용). 뒤로 가는 이동(`advanceTo`/`seekTo` < now)은 `ERR_CLOCK_BACKWARD`.
- 과거 기한 예약(`due_us < now`)은 `ERR_CLOCK_PAST`. 음수·비정수 인자는 `ERR_CLOCK_ARG`.
- `advance` 반환값: `{ from_us, to_us, fired }`.

`timer.watch`와 `pty.session` 타임아웃은 **같은 시계 하나**를 공유한다. 그래서 "10분 뒤 PTY 타임아웃 → 100ms 뒤 타이머 재시도" 같은 사건도 한 축에서 순서가 고정된다.

---

## 3. 게이트 — 단일 권한 경계

```js
const bus = createKernelBus({ clock, gate: ({ bus, op, tid, meta }) => true | false | { allow } });
```

- 게이트는 리소스를 건드리기 **전에** 불린다. `meta`에는 구조 정보만 온다(소비자 이름·세션 번호·`source`/`kind` 등). **페이로드·비밀값·원문은 절대 전달되지 않는다.**
- `false`/`{allow:false}`/예외(던지면 **fail-closed**) → 호출은 `{ ok:false, err:"gate_denied" }`를 돌려받고, **소비자·구독자·세션·타이머 호출 0**, **레코드 0**(`seq`/원장 불변).
- 해제(`unsubscribe`/`unsubscribe_out`/`untap_ref`)·타이머 `cancel`·PTY `onData`(`op:"on_data"`)·`screen`(`op:"screen"`)도 게이트를 지난다.
- `gate` 미지정 = 전부 허용. 게이트가 거부한 연산은 하위 상태를 하나도 바꾸지 않는다.
- 뮤트(`audio.mix`)도 게이트를 지난다 — 소프트 뮤트 스위치(`audio.mute`)와 하드 권한 경계(`gate`)가 겹치는 이중 방어다.

---

## 4. 4버스 계약

공통 규약: 모든 API는 동기 반환 `{ ok:true, … }` 또는 `{ ok:false, err:"<code>" }`. 모르는 옵션/필드는 **무시한다(에러 0)**. `tid`는 버스 옵션을 쓰고, 원장의 `mono_us`는 호출 순간의 가상 시계다.

### 4.1 `audio.mix` — 마이크 1회 오픈 → N소비자 팬아웃 + 기준신호 루프백

| 연산(op) | API | 내용 |
| --- | --- | --- |
| `open` | `bus.audio.openInput({ source? = "mic" })` | **`audio.in` 1회 오픈.** 이미 열려 있으면 `{ok:false, err:"audio_in_already_open"}`. `source`는 토큰 정규화(무효 문자열 → `"unknown"`). |
| `close` | `bus.audio.closeInput()` | `audio.in` 닫기. 닫힌 뒤 `push`는 `audio_in_not_open`. |
| `subscribe` | `bus.audio.subscribe(consumer, onFrame)` → `{ok, consumer, unsubscribe}` | 소비자 등록(이름 토큰, 중복 = `consumer_exists`). 소비자는 호출 순서대로 fanout된다. |
| `unsubscribe` | `bus.audio.unsubscribe(consumer)` | 해제. |
| `frame` | `bus.audio.push(frame, opts?)` | 마이크 프레임(문자열·`ArrayBufferView`·`ArrayBuffer`·수 배열). 모든 활성 소비자에게 **같은 `frame_seq`·같은 `mono_us`·같은 `data`** 를 준다. 반환 `{ok, frame_seq, delivered, muted, consumers, errors}`. |
| `mute` / `unmute` | `bus.audio.mute(reason?)` / `bus.audio.unmute()` | **단일 뮤트 킬스위치.** `muted === true`면 `push`는 누구에게도 전달하지 않는다(`delivered:0`). 전환(변경)된 호출만 기록한다. |
| `output` | `bus.audio.output(signal)` | **`audio.out`** 재생 신호. 출력 구독자(`subscribeOutput`)와 기준신호 탭(`tapReference`)에 같은 순간에 전달. |
| `subscribe_out` / `unsubscribe_out` | `bus.audio.subscribeOutput(consumer, onSignal)` / `unsubscribeOutput(consumer)` | 스피커로 나가는 `audio.out` 구독자. |
| `tap_ref` / `untap_ref` | `bus.audio.tapReference(consumer, onRef)` / `untapReference(consumer)` | **기준신호 루프백 탭.** `onRef({ ref_seq, output_seq, mono_us, delay_us:0, bytes, data })`. |

**불변식**
- **1회 오픈·N소비자**: `audio.in`은 한 번만 열고, 구독자는 제한 없이 늘릴 수 있으며 늦게 붙은 소비자는 **이후 프레임만** 받는다. 구독 순서가 fanout 순서다.
- **지연 0급 `self-echo` 기준신호**: `output(signal)` 한 번이 출력 구독자 호출과 함께 **같은 `mono_us`·`delay_us:0`** 으로 `ref_taps`에 신호 원본을 준다. 하드웨어 루프백 지연(20~400ms)만 기기 쪽에 남고, 버스는 "무엇을 언제 냈는가"의 기준을 **시간차 0**으로 확보한다. `wkhush` Self-Echo Suppressor의 참조 마커 링버퍼가 이 `(mono_us, output_seq, signal)`을 그대로 받는다.
- **단일 뮤트**: `muted` 불리언 하나가 모든 `audio.in` 소비자를 동시에 끊는다. 뮤트 중에는 원음 해시도 남기지 않는다. `audio.out`(스피커)은 별개 경로다(필요하면 게이트 `op:"output"`로 막는다).
- 소비자 하나가 예외를 던져도 나머지는 계속 받는다(`errors`에 이름).
- `frame`/`output`은 `bytes.length > 0`이어야 하고 아니면 `empty_frame` / `empty_signal`, 타입 오류는 `bad_frame` / `bad_signal`.
- 레코드: `open/close/subscribe/…` 구조 이벤트는 `payload_hash`(정규 JSON), `frame`은 원시 바이트 `sha256`(뮤트 프레임은 구조 해시), `output`은 신호 바이트 `sha256`. 전부 `redacted:false`.

### 4.2 `input.bus` — 키보드 + `wkhush` + `wkweb fill` 단일 입구

| 연산(op) | API | 내용 |
| --- | --- | --- |
| `key` | `bus.input.send({ source:"keyboard"｜"wkhush"｜"wkweb", kind:"key", key, … })` | 키 하나. |
| `text` | `bus.input.send({ source, kind:"text", text })` | 텍스트 입력(`wkhush` 속삭임 전사 포함). |
| `fill` | `bus.input.send({ source, kind:"fill", target, value, secret?, vault? })` | `wkweb fill`. `secret:true` 또는 `vault:"<alias>"`면 **비밀값 마스킹**. |
| `subscribe` / `unsubscribe` | `bus.input.subscribe(consumer, fn)` / `unsubscribe(consumer)` | 모든 입구가 같은 구독자 목록·같은 `seq`로 흐른다. |

**불변식**
- **단일 입구**: 입력의 길은 `input.send(entry)` 하나뿐. `source ∈ ["keyboard","wkhush","wkweb"]`, `kind ∈ ["key","text","fill"]`. 소스·종류가 다르면 바로 `bad_source`/`bad_kind`이고 구독자 0 호출. `op`는 `kind`다.
- 허용 필드: `target`·`key`·`text`·`value`(문자열만, 아니면 `bad_field`). 그 밖의 모르는 필드는 **무시**하고 전달·기록하지 않는다.
- **vault 주입 마스킹**:
  - `secret:true` 또는 `vault` 별칭(토큰)이면(그 밖의 truthy `secret`·비정상 타입 `vault`도 안전하게 마스킹) `key/text/value`를 `"[redacted]"`로 바꾼 사본을 구독자에게 주고, 같은 마스킹 페이로드로 `payload_hash`를 계산하며, 레코드는 `redacted:true`.
  - 원본 비밀값은 **단 하나의 주입점** `bus.input.setVaultSink(({source,kind,target,alias}, secret) => …)`로만 전달된다(구독자·레코드·지문·게이트에 0 B). 싱크가 없으면 마스킹된 이벤트만 흐른다.
  - 서로 다른 비밀값이라도 구조가 같으면 `payload_hash`가 같다(마스킹 후 해시).
  - 비밀 플래그가 없는 일반 입력은 `redacted:false`, 본문은 지문만 남는다(전사 본문 0 B).
- 게이트 `meta`는 `{ source, kind }`뿐 — 값이 전달되지 않는다.

### 4.3 `pty.session` — 30초 캡을 깨는 장시간 스트림 + ANSI 1화면 + 안전 회수

| 연산(op) | API | 내용 |
| --- | --- | --- |
| `spawn` | `bus.pty.spawn({ cols?=80, rows?=24, timeout_us?, cmd? })` → `{ok, session_id, cols, rows, timeout_us}` | 세션 생성. `cols` 1..500, `rows` 1..200으로 클램프. `timeout_us`(정수 ≥ 0)면 가상 시계에 회수 타이머를 건다. |
| `write` | `bus.pty.write(id, data)` | PTY 입력(문자열/바이트). `{ok, bytes}`. |
| `output` | `bus.pty.output(id, chunk)` | PTY 출력 스트림(문자열/UTF-8 바이트). **30초 제한 없음** — `clock`이 아무리 흘러도 세션이 살아 있으면 계속 받는다. `{ok, chunk_seq, bytes, delivered}`. |
| `exit` | `bus.pty.exit(id, code=0)` | 정상 종료. 타임아웃 타이머 취소, 종료 콜백 `{code, reason:"exit"}`, 화면 스냅샷은 남긴다(1화면 열람용). |
| `kill` | `bus.pty.kill(id)` | 강제 종료·회수(reason `"killed"`). |
| `timeout` | (자동) | `timeout_us` 경과 시 자동: 종료 콜백 `{code:null, reason:"timeout"}`, **세션·화면·리스너 전부 회수**. |
| — | `bus.pty.onData(id, fn)` / `bus.pty.onExit(id, fn)` | 스트림/종료 리스너. 반환 `{ok, unsubscribe}`. |
| — | `bus.pty.session(id)` / `bus.pty.screen(id)` | 메타 `{state, cols, rows, chunks, bytes, exit_code, reason}` / `{lines, cursor}`. |

**ANSI 1화면**: 세션마다 `cols × rows` 문자 격자를 유지하고 출력 청크를 먹일 때마다 갱신한다.
- 지운다/무시한다: SGR(`ESC[…m`), 모드(`ESC[?…h/l`) 등 커서·화면과 무관한 CSI. 화면 문자열에는 ESC 바이트가 없다.
- 반영한다: 인쇄 문자(코드포인트 1칸), `\r`, `\n`, `\b`, `\t`, 줄바꿈·스크롤, 커서 이동(`H`/`f`/`A`/`B`/`C`/`D`/`G`/`d`), 화면/줄 지우기(`J` 0/1/2/3, `K` 0/1/2), 저장/복원(`s`/`u`).
- OSC/DCS 문자열과 `ESC ( B` 류는 버리고, 청크 경계에서 끊긴 이스케이프·UTF-8은 이어 붙인다. CSI 인자가 256자를 넘으면 그 시퀀스는 버린다.
- `screen(id)`는 후행 공백을 지운 `lines`(행 수 고정)와 `cursor:{row,col}`을 준다.

**안전 회수**
- `exit`는 타임아웃 타이머를 취소한다(`clock.pending()`이 줄어든다). 종료된 세션의 `output`/`write`는 `session_not_running`, 리스너 0 호출.
- `timeout`/`kill`은 세션 객체·화면·리스너를 **모두 버리고** `reclaimed`로 옮긴다. 이후 `session`/`screen`/`output`/`write`는 `session_reclaimed`, 데이터/종료 콜백은 추가 호출 0, 타이머 잔여 0.
- 모르는 세션은 `no_such_session`. 종료 콜백은 세션당 정확히 1회.
- 레코드: `write`/`output`은 바이트 수 `{bytes:n}`의 해시(본문·내용 지문 0), `spawn`은 `{cols,rows,timeout_us,cmd}` 해시, `exit`는 `{session_id,code}` 해시.

### 4.4 `timer.watch` — 결정론적 가상 시계 마감·폴링·재시도 루프

| 연산(op) | API | 내용 |
| --- | --- | --- |
| `watch` | `bus.timer.watch(spec, handler?)` | `spec`: `{ after_us(필수), id?, repeat_us?, retries?, backoff_us?, max_backoff_us? }`. 반환 `{ok, id, due_us}`. |
| `fire` | (자동) | 기한 도달 시 `handler({id, attempt, due_us, mono_us, retries_left})` 호출 + 레코드 `fire`. |
| `cancel` | `bus.timer.cancel(id)` | 대기 취소 → 레코드 `cancel`. 모르는 id는 `no_such_timer`. |
| `done` | (자동) | 반복도 재시도도 끝난 원샷 타이머의 자연 종료 레코드. |

**계약**
- 기한은 `now + after_us`(µs). `advance`/`advanceTo`가 기한 순서대로 정확히 그 시각(`mono_us === due_us`)에 발화한다. 같은 기한은 등록 순서.
- **폴링**: `repeat_us > 0`이면 매 발화 후 `due + repeat_us`로 다시 걸어 `cancel`/`handler → "stop"`까지 반복한다.
- **재시도**: `handler`가 `"retry"`를 반환하면 `attempt <= retries`인 동안 재예약: 지연 = `backoff_us × 2^(attempt-1)`(µs), `max_backoff_us`가 있으면 그 상한으로 자른다. `"stop"` 또는 다른 반환/소진이면 종료(`done`). 총 시도 = `retries + 1`. 핸들러 예외는 "다른 반환"과 같고, 시간 인자·기한은 안전 정수여야 한다.
- `spec.id`는 토큰(기본 `t1`,`t2`…). 활성 중복 id는 `timer_exists`, 잘못된 인자는 `bad_timer`.
- 게이트는 등록(`op:"watch"`, `meta:{id}`) 시점에 판정한다. 거부되면 타이머·기록 0, `gate_denied`.

---

## 5. `createKernelBus` · `replay` — 결정론적 타임머신

```js
import { createVirtualClock, createKernelBus, replayTimeline } from './kernel_bus.mjs';

const clock = createVirtualClock();
const bus = createKernelBus({ clock, gate, tid: 0, record_capacity: 8192 });

// … 4버스 사용 …
const events = bus.record();                        // 원장 (7필드만)
const result = bus.replay(events, handlers, opts);  // === replayTimeline(events, handlers, opts)
```

### 5.1 `replay(events, handlers, opts)` 계약

```js
const r = replayTimeline(events, handlers, { from_seq?, to_seq?, initial_state? });
// r = {
//   schema: "wk_kernel.replay/1",
//   steps, from_seq, to_seq,          // 처리한 이벤트 수 · 첫 seq · 마지막 seq
//   clock_end_us,                     // 마지막 처리 이벤트의 mono_us
//   events_hash,                      // 정규화 이벤트 7필드 배열의 sha256
//   state_hash,                       // sha256(canonicalJson(state))
//   outputs,                          // 핸들러 반환값들(결정적 순서)
//   state,                            // { counts, last_seq, ...핸들러가 채운 것 }
// }
```

- **검증 후 재생**: 각 이벤트에서 7필드 타입·닫힌 집합을 검사(`ERR_REPLAY_EVENT`, 모르는 여분 필드는 무시), `seq`는 직전 `+1`(`ERR_REPLAY_SEQ`), `mono_us`는 비감소(`ERR_REPLAY_CLOCK`). 배열이 아니면 `ERR_REPLAY_EVENTS`.
- **가상 시계로 재현**: 새 `createVirtualClock()`을 만들어 이벤트마다 `clock.seekTo(ev.mono_us)`로 시각을 맞춘 뒤 핸들러를 부른다. 핸들러가 보는 `ctx.clock.nowUs()`는 그 이벤트의 `mono_us`다 — 실제 경과 시간과 무관하게 **같은 순서·같은 시각**이 재현된다.
- **`seek` / `step`**: `from_seq`(그 seq 이상부터) · `to_seq`(그 seq 이하까지)로 버그 순간 경계를 잘라낸다. `steps`/`outputs`/`state`는 잘린 창 기준, `events_hash`는 정규화한 전체 이벤트 기준.
- **`handlers`**: 함수 `(event, ctx)` 하나 또는 `{ [bus]: (event, ctx) }` 맵. `ctx = { clock, state, index }`. 핸들러는 `ctx.state`를 직접 갱신할 수 있고 반환값은 `outputs`에 들어간다. `undefined` 반환은 `null`.
- **기본 폴드**: `state.counts[`${bus}.${op}`]` 증가와 `state.last_seq` 갱신은 항상 수행된다.
- **결정론 증명(계약 테스트 8절)**: 같은 시퀀스로 만든 원장을 두 번 재생한 결과 `JSON.stringify(r1) === JSON.stringify(r2)` **바이트 동일**. 또한 이벤트만으로 상태를 재도출하는 리듀서(`summaryReducer`)의 결과가 **라이브 `bus.summary()`와 완전히 같다** — "같은 입력 시퀀스로 버그 순간 동일 상태 도출".
- 입력 `events` 배열/객체는 **변조하지 않는다**(동결된 배열도 재생 가능).

### 5.2 `bus.summary()` — 라이브 상태와 재도출 가능한 모양

```json
{"seq":37,
 "audio":{"input_open":true,"muted":false,"subscribers":1,"out_subscribers":1,"ref_taps":1,
          "frames":4,"delivered_total":5,"outputs":1,"refs":1},
 "input":{"subscribers":1,"key":1,"text":1,"fill":1,"masked":1,"delivered_total":6},
 "pty":{"active":0,"opened":3,"writes":1,"chunks":3,"exits":1,"timeouts":1,"kills":1},
 "timer":{"active":0,"watches":2,"fires":4,"cancels":1,"dones":1}}
```

이 모양은 원장의 `(bus, op, redacted)` 순서만으로 **유일하게 재도출**된다(테스트 8.7). 즉 버스 상태는 원장의 함수다 — 같은 `seq`·같은 `mono_us`까지 맞추면 같은 상태가 나온다.

---

## 6. `C#` 코어 + `C++20` 링버퍼/실시간 소트 내장 로드맵

이 PR은 **Node 24 레퍼런스 구현**만 있다. 앱/데스크톱 코어 내장은 아래 두 안을 따른다(설계만, 컴파일 코드 없음 — 이 컨테이너에 .NET SDK가 없다).

### 6.1 레코드 레이아웃 (48 B 고정, 슬롯 제자리 덮어쓰기)

| 오프셋 | 크기 | 필드 |
| --- | --- | --- |
| 0 | 4 | `seq` (uint32) |
| 4 | 2 | `tid` (uint16) |
| 6 | 1 | `bus` (uint8 enum) |
| 7 | 1 | `op` (uint8 enum; 상위 비트 `0x80` = `redacted`) |
| 8 | 8 | `mono_us` (int64) |
| 16 | 32 | `payload_hash` (256-bit) |

합계 **정확히 48 B**. 문자열 `op`는 컴파일 타임 연산 표의 enum 인덱스로 접고, JSONL 직렬화 때만 문자열로 편다.

`record_capacity = 8192` → 약 384 KiB 고정. 핫 패스에서 이벤트당 힙 할당 0.

### 6.2 1안 — C# 관리 코어 (`WkKernelBusCore.cs`)

- `readonly record struct WkBusEvent` + `ArrayPool<WkBusEvent>.Shared.Rent(capacity)` **생성자 1회 대여**, `head` 순환 인덱스로 제자리 덮어쓰기(`dropped` 카운터, `seq` 단조).
- 시간원 `TimeProvider`(추상) — 기본 `Stopwatch.GetTimestamp()` 기반 µs, 테스트/재현은 `VirtualTimeProvider` (2절과 같은 이산 사건)
- 팬아웃 `System.Threading.Channels`(단일 라이터·N리더) 또는 고정 콜백 슬롯 배열; `muted` `volatile bool` 하나.
- 가상 시계 스케줄러: `PriorityQueue<TimerEntry, (long dueUs, long order)>` — 기한·등록 순서 결정론.
- replay: `ReadOnlySpan<WkBusEvent>` 순회 + `TimeProvider` seek + 상태 리듀서 델리게이트.

### 6.3 2안 — C++20 네이티브 코어 + `extern "C"` + C# P/Invoke (`WkShorthandNative.cs` 패턴, #1487)

- **파일**: `wk_kernel_bus.hpp`(헤더 온리 C++20) · `wk_kernel_bus_capi.h/.cpp`(얇은 `extern "C"` ABI) · `bridges/csharp/WkKernelBusNative.cs`(`[DllImport("wk_kernel_bus", CallingConvention = CallingConvention.Cdecl)]` 1:1 미러).
- **링버퍼**: 고정 용량 `struct WkBusEvent` 트리형 원형 버퍼(캐시라인 64 B 정렬, 48/64 B 슬롯) + 세대 카운터. **기존 `experiments/wk-shorthand-cpp/theta_pll_bezier.hpp`의 127칸 원형/rebase 단조 deque**와 `multi_track_engine.hpp`의 **트랙별 SPSC 락프리 링**을 그대로 재사용(재발명 0).
- **실시간 소트**: 가상 시계 타이머 기한 순서를 `std::make_heap`/`push_heap`/`pop_heap` min-heap(또는 기한 버킷 + 단조 deque 병합)으로 유지, `advance`가 `(due_us, order)` 결정론으로 pop. 마이크 fanout은 고정 구독자 슬롯 배열 순회(락 0).
- **ABI(예)**: `wk_kernel_bus_create(capacity)`, `wk_kernel_bus_open_input`, `push`, `mute/unmute`, `output`, `input_send`, `pty_spawn/write/output/exit/kill`, `timer_watch/cancel`, `advance(delta_us)`, `record_snapshot(out, cap)`, `replay(events, n, reducer_id)`, `destroy`.
- **해시**: SHA-256은 앱 코어에 이미 있는 구현을 쓰고, 레퍼런스는 `node:crypto`.
- **마이그레이션 단계**: Phase 1(이 PR, Node 24 계약) → Phase 2(C++20 코어 + C ABI + C# P/Invoke, 계약 테스트 패리티) → Phase 3(Android Kotlin JNI 호스트, 기본 OFF 옵트인 — `wkadb`/`wkweb` Kotlin 호스트와 같은 형태).

---

## 7. 오류 코드

`KernelBusError.code`(프로그래밍/재생 오류, 예외):
`ERR_DATA` · `ERR_CLOCK_ARG` · `ERR_CLOCK_PAST` · `ERR_CLOCK_BACKWARD` · `ERR_REPLAY_EVENTS` · `ERR_REPLAY_EVENT` · `ERR_REPLAY_SEQ` · `ERR_REPLAY_CLOCK` · `ERR_REPLAY_STATE`.

`{ ok:false, err }`(버스 연산):
`gate_denied` · `audio_in_already_open` · `audio_in_not_open` · `bad_consumer` · `bad_handler` · `consumer_exists` · `no_such_consumer` · `bad_frame` · `empty_frame` · `bad_signal` · `empty_signal` · `bad_input` · `bad_source` · `bad_kind` · `bad_field` · `bad_timeout` · `bad_data` · `bad_chunk` · `empty_chunk` · `no_such_session` · `session_reclaimed` · `session_not_running` · `bad_timer` · `timer_exists` · `no_such_timer`.

---

## 8. 계약 테스트 (`test_kernel_bus.mjs`, **234 체크**)

| 절 | 내용 |
| --- | --- |
| 0 | 스키마 상수·4버스 이름·7필드 순서·exports·정규 JSON·sha256 |
| 1 | 가상 시계: 정수 µs, 기한 순서·동시 기한 등록 순서, 콜백 안 `nowUs()==due`, 과거/뒤로/음수 거부, 취소, 콜백 내 재예약, `seekTo` |
| 2 | `audio.mix`: 1회 오픈(2회째 거부), N소비자 fanout(지연 구독자 포함), 단일 mute 킬스위치·idempotent, `audio.out` + 참조 루프백 `delay_us:0`·같은 `mono_us`·같은 신호, 닫/재오픈, 원음 마커 0 B, payload_hash hex64, 구독 해제 |
| 3 | `input.bus`: keyboard/wkhush/wkweb 단일 입구·공통 seq, 모르는 필드 무시, 전사 본문 0 B, secret 마스킹(subscriber `[redacted]` · vault sink만 원본), **다른 비밀값 = 같은 해시**, alias, 잘못된 source/kind/field/null 거부 시 0 호출, unsubscribe |
| 4 | `pty.session`: spawn/onData/onExit, 스트림 청크 순서, ANSI 1화면(SGR 소거·커서 이동·wrap·scroll·K·2J), **600초 경과에도 생존(30초 캡 없음)**, write/output 본문 0 B, exit 후 거부, 타임아웃 회수(4999/5000 경계·`session_reclaimed`·콜백 0·타이머 0), exit이 타임아웃 취소, kill 회수 |
| 5 | `timer.watch`: after_us 필수, 정확한 기한 발화, one-shot `done`, 기한 순서·동시 기한 등록 순서, repeat 폴링+cancel, retry 지수 백오프(50→100)와 소진, 게이트 거부 0 호출 |
| 6 | 게이트: `frame`/`text`/`spawn` 거부 시 소비자·구독자·세션 호출 0 + 레코드 0, 허용 연산 정상, 게이트 ctx에 비밀값 0, ctx 키 `bus,op,tid,meta`, 예외 게이트 fail-closed, `{allow:true}` |
| 7 | 원장 위생: 7필드 순서, seq 연속, mono_us 비감소, 도메인 검증, jsonl 줄 수, `record()` 복사본, `record_capacity` 드롭, `tid` 옵션·기본 시계 |
| 8 | **replay**: 시나리오 원장(4버스·마스킹·뮤트·타임아웃·재시도)에서 2회 재생 **바이트 동일**, `state_hash`=sha256(canonical state), **replay 상태 == 라이브 `bus.summary()`**, `bus.replay` 미러, `from_seq` seek·`to_seq` step·창 재생, bus별 핸들러 맵, seq 구멍/시각 역행/잘못된 이벤트 거부, 여분 필드 무시·해시 동일, 동결 입력 불변, 핸들러가 보는 가상 시계 = 각 `mono_us` |
| 9 | 모르는 필드 무시(모든 API) + 레코드에 여분 필드 0 |
| 10 | 적대적 리뷰 회귀: 비정상 타입 `secret`/`vault` 마스킹, fanout 중 구독 추가, 청크에 걸친 CSI·UTF-8, OSC/DCS, 타이머 핸들러 취소·예외·안전 정수, 해제/취소/PTY 읽기 게이트, 창 밖 순서 검증 |

---

## 9. 정직한 한계

- 정상 `exit`한 PTY 세션은 화면 열람용으로 남고 해제 호출이 없어 버스가 살아 있는 동안 메모리를 쓴다.
- **레퍼런스 프로토타입**이다: Android 앱 런타임은 이 버스를 호출하지 않고 로컬 Node 24에서만 검증했다. 실제 마이크 PCM·실제 PTY 프로세스·실제 스레드 스케줄러는 없다(가상 시계 이산 사건만).
- `replay`는 **지문(`payload_hash`)과 `(bus, op, redacted)`만** 갖고 재생한다. 원문을 다시 먹이는 것이 아니라, 같은 순서·같은 시각으로 핸들러(리듀서)를 다시 돌려 상태를 도출한다. 상태 재도출은 이벤트 스트림의 함수로 설계된 버스 상태(집계)에 대해 증명했고, 임의 앱 내부 상태의 완전 재구성은 그 앱이 reducer를 제공해야 한다.
- `payload_hash`는 원문이 아니라 sha256 지문이다. 비밀값은 해시 전에 마스킹하지만, 비밀이 아닌 저엔트로피 텍스트의 지문은 사전 대입으로 추측될 수 있다(비밀 플래그를 붙이면 마스킹된다).
- ANSI 화면은 1코드포인트 = 1칸(한글·이모지 폭 2칸 미지원), 스크롤 영역(`ESC[r`)·대체 화면(`?1049h`)·OSC 제목 등은 무시한다.
- 원장은 프로세스 메모리 안에만 있다(영속화·회전 없음, 용량 초과 시 오래된 줄 드롭).
- **C# 코어 + C++20 링버퍼/실시간 소트(6절)는 설계만** 있고 구현·컴파일 코드는 없다(.NET SDK 부재).
- 실제 실시간(비가상) 모드에서의 스레드 안전성은 이 프로토타입 범위 밖이다(쓰레드별 버스 인스턴스 또는 2안 C++20 SPSC 링).

추적: #1432 · 선행: #1551 (`wk_host/1`) · #1571 (`trace.span/1`) · #1487 (`wk-shorthand-cpp`)
