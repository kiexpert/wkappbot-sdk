# wk_host/1 trace.span · profile_mark · mandatory_span 사양

상태: **v1 (2026-12-29)** · 스키마 `wk_host.trace.span/1` · 추적: #1432 · 선행: #1551 (`wk_host/1` JSONL RPC 경계)

`wk_host/1` RPC 경계(`experiments/wk-host-rpc-v1/`) 위에 얹는 **커널 레벨 프로파일링 트레이스**다.
고정 크기 링버퍼(`TraceRing`) 하나에 **전 계층·전 쓰레드가 같은 단조 시계(µs)** 로 스팬을 남기고,
게스트가 트레이스를 꺼(`enabled:false`)도 **강제 추적 구간(`mandatory_span`)은 무조건 기록**한다.
스팬에는 **구조 메타데이터만** 들어간다 — 인자 값·요청/응답 본문·비밀값·전사 본문 **0 B**.

이 디렉터리는 사양서 + 레퍼런스 구현(`trace_ring.mjs`) + 계약 테스트(`test_trace_ring.mjs`)만 담는다.
기존 앱 동작 변경은 0이고, `wk_host_rpc.mjs`는 선택 옵션 `{ trace }` 한 곳만 최소 연결했다.

---

## 1. 스팬 (immutable v1 record)

고정 필드 순서 `SPAN_FIELDS` — 이 아홉 개 외의 키는 절대 없다.

```json
{"seq":12,"tid":0,"span_id":9,"parent_id":8,"name":"http.fetch","start_us":18422310,"dur_us":4213,"status":"ok","mandatory":true}
```

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `seq` | integer ≥ 1 | 링버퍼 전역 **단조 증가** 일련번호. wrap-around 뒤에도 계속 증가한다(재사용 없음). |
| `tid` | integer ≥ 0 | 쓰레드 식별자. 기본값은 `node:worker_threads`의 `threadId`(메인 0). 호출자가 `opts.tid`로 지정할 수 있다. |
| `span_id` | integer ≥ 1 | 스팬 고유 번호(단조 증가). |
| `parent_id` | integer 또는 null | 같은 `tid`의 열린 부모 스팬 `span_id`. 루트면 `null`. |
| `name` | string | 스팬 이름. `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$` 이고 **16자 이상 연속 영숫자 런이 없어야** 한다. 어기면 `"invalid"`로 저장(원문은 남기지 않는다). |
| `start_us` | integer ≥ 0 | 단조 시계 시작 시각(마이크로초). |
| `dur_us` | integer ≥ 0 | 지속 시간(마이크로초). `profile_mark`는 0. |
| `status` | string | 닫힌 집합 `SPAN_STATUSES = ["ok","error","denied","cancelled"]`. 그 밖의 값은 `"ok"`로 정규화. |
| `mandatory` | boolean | 강제 추적 구간이면 `true`(OFF여도 기록됨). |

### 단일 시간축

- 기본 시계 `monotonicUs()` = `Math.round(performance.now() * 1000)` — 프로세스 단조 시계(µs). 벽시계(`Date.now`)가 아니다.
- 같은 `TraceRing`에 들어가는 모든 스팬(모든 `tid`)이 **같은 축** 위에 있다. `start_us`·`dur_us`로 계층 간 시간 비교가 가능하다.
- 테스트/임베더는 `{ clock }` 옵션으로 시계를 주입할 수 있다(같은 µs 단위 계약).

### 비밀값·본문 0 B (구조적 보장)

- API는 인자·본문·헤더 값을 받지 않는다. `startSpan(name, opts)`의 `opts`에서 읽는 것은 `tid`·`parent_id`·`mandatory` 뿐이고, 나머지 필드(`args`·`value`·`payload` 등)는 **무시**한다.
- `name`은 위 문자 규칙 + 긴 영숫자 런 거부로 정규화한다(토큰 모양 문자열 → `"invalid"`).
- `status`는 닫힌 집합으로 정규화한다.
- 따라서 비밀값·URL·전사 본문·응답 본문은 스팬 JSONL 어디에도 들어갈 수 없다. `wk_host_rpc.mjs` 연결에서도 `name`은 고정 이름(`gate.check`·`vault.inject`·`http.fetch`)만 쓴다.

---

## 2. 고정 크기 링버퍼 (`TraceRing`)

- 생성자에서 `capacity`(기본 `DEFAULT_CAPACITY = 1024`, `1..MAX_CAPACITY(65536)` 밖/비정수면 기본값)만큼 슬롯 객체를 **한 번만** 할당한다(`allocations` 게터 = `capacity` 고정, 스팬 기록 중 슬롯 추가 할당 0).
- 기록은 다음 슬롯(`#head`)에 **제자리 덮어쓰기**. 가득 차 있으면 가장 오래된 스팬을 덮어쓰고 `dropped_spans`를 1 올린다.
- 불변식: `count + dropped_spans === total_spans(seq)`, `count ≤ capacity`, `snapshot()`의 `seq`는 엄격 증가.
- `snapshot()`은 가장 오래된 것부터 최신 순으로 **복사본**을 돌려준다(원본 변조 불가). `toJsonl()`은 그 복사본의 JSONL.
- `reset()`은 저장 창·열린 스택만 비운다. `seq`·`span_id`는 단조 유지.

### API 표 (`trace_ring.mjs`)

```js
import { TraceRing, MANDATORY_SPANS, SPAN_FIELDS, TRACE_SCHEMA, isMandatorySpan, monotonicUs } from './trace_ring.mjs';

const ring = new TraceRing({ capacity: 1024, enabled: true, clock: monotonicUs, tid: 0 });
```

| 멤버 | 동작 |
| --- | --- |
| `new TraceRing({capacity?, enabled?, clock?, tid?})` | `enabled` 기본 `true`. `clock` 기본 `monotonicUs`. `tid` 기본 현재 `threadId`. |
| `startSpan(name, opts?)` / `beginSpan(...)` | 스팬 시작 → 핸들 `{span_id, name, tid, mandatory, end(status?)}`. **OFF + 비강제면 공유 동결 `NOOP_HANDLE` 반환(분기 1개, O(1), 할당 0)**. |
| `handle.end(status?)` | 스팬 종료·기록. 두 번째 호출은 `false`(멱등). `status` 기본 `"ok"`. |
| `span(name, fn, opts?)` | async 헬퍼: `await fn(span_id)` 성공 `ok`, 예외 `error` 후 재던짐. |
| `spanSync(name, fn, opts?)` | 동기 헬퍼(같은 규칙). |
| `mark(name, opts?)` | **`profile_mark`**: 현재 단조 시각의 0-duration 스팬(`dur_us:0`, `status:"ok"`). OFF + 비강제면 `null`. |
| `enabled` (get/set), `configure({enabled})` | 게스트 요청 토글. `false`여도 강제 구간은 기록된다. |
| `snapshot()` / `toJsonl()` | 저장 창의 복사본 배열 / JSONL 문자열. |
| `summarizeByThread()` | `{ [tid]: { tid, count, total_us, max_us, avg_us } }` — 저장 창 기준, `avg_us` 소수 3자리 반올림, `tid` 오름차순. 빈 링은 `{}`. |
| `capacity` `count` `seq` `total_spans` `dropped_spans` `allocations` | 읽기 전용 카운터. |
| `reset()` | 창·스택 비움(`seq`/`span_id` 유지). |

`opts`: `{ tid?, parent_id?, mandatory? }`.
- `parent_id`를 생략하면 **같은 `tid`의 현재 열린 스팬**(LIFO 스택 top)이 부모가 된다. `parent_id: null`을 명시하면 루트 강제.
- `tid`를 주면 그 쓰레드 스택을 따로 쓴다(쓰레드 간 부모 섞임 없음).
- 스팬이 ON으로 시작했어도 종료 시점에 OFF이고 비강제면 기록하지 않는다(스택은 정리).

---

## 3. 강제 추적 구간 (`mandatory_span`)

- 고정 집합 `MANDATORY_SPANS = ["gate.check", "asr.decode", "vault.inject", "http.fetch"]`.
- 판정: `isMandatorySpan(name)` **또는** 호출자가 `opts.mandatory === true`를 준 경우.
- **게스트가 `enabled:false`를 요청해도 강제 구간은 항상 기록**된다. OFF에서 일반 스팬은 공유 `NOOP_HANDLE`로 O(1) 스킵.
- `mark()`도 같은 규칙을 따른다(예: OFF에서 `mark("http.fetch")`는 기록, `mark("ui.tick")`은 `null`).
- 강제 기록되는 스팬도 **이름·tid·span_id·parent_id·start_us·dur_us·status만** 담는다 — 인자·비밀값·본문은 여전히 0 B.

---

## 4. `wk_host_rpc.mjs` 최소 연결 — 선택 옵션 `{ trace }`

```js
import { TraceRing } from '../wk-host-trace/trace_ring.mjs';
import { RpcHost } from './wk_host_rpc.mjs';

const trace = new TraceRing({ capacity: 1024 });
const host = new RpcHost({ policy, secrets, trace });   // trace 미전달 시 기존 동작 100% 동일
```

`trace`(=`beginSpan`을 가진 객체; `TraceRing`이면 충분)를 넘기면 다음이 **자동 `mandatory_span`** 으로 기록된다.

| 시점 | 스팬 이름 | `status` |
| --- | --- | --- |
| `#route`의 권한 게이트 판정(협상 여부·버전·cap·부여·op 검사) | `gate.check` | 통과 `ok` / 거부 `denied` |
| `vault.inject` 내장 처리 | `vault.inject` | `ok` / `denied` / `error` |
| `http.fetch` 내장 처리(비동기) | `http.fetch` | `ok` / `denied` / `error` |

- 핸드셰이크(`host`/`hello`·`negotiate`)와 `fs.kv`·핸들러 위임 프리미티브(`exec.run`·`speak.say`·`ui.render.render`)는 자동 스팬이 없다(게스트가 `TraceRing`으로 직접 계층 스팬을 열 수 있다).
- **기존 동작 무변경**: `trace` 미전달·`null`·`beginSpan` 없는 객체 → 이전과 100% 동일. 감사 JSONL은 그대로 `dispatch()` 당 정확히 1줄, `seq` 1..N 연속, `AUDIT_FIELDS` 순서 불변. 트레이스는 감사 `seq`와 별개의 `seq`를 쓴다.
- 트레이스는 감사 필드(`decision`·`arg_bytes` 등)나 인자 값을 복사하지 않는다.
- 트레이스 코드가 끼어도 반환 값·에러 코드 매핑(`RpcError`/`ERR_INTERNAL`)은 동일하다.

---

## 5. 계약 테스트 (`test_trace_ring.mjs`, Node 24, 외부 의존 0)

```sh
node test_trace_ring.mjs
# -> {"suite":"wk_host_trace_ring","node":"v24.24.0","v8":"13.6.233.17-node.66","schema":"wk_host.trace.span/1","pass":147,"fail":0,"failures":[]}
```

| 절 | 내용 |
| --- | --- |
| 0 | ABI 표면: 스키마 이름·`SPAN_FIELDS` 순서·`MANDATORY_SPANS` 고정 집합·`SPAN_STATUSES`·`isMandatorySpan`·`NOOP_HANDLE` 동결 |
| 1 | 링버퍼: capacity 미달/가득/1회 wrap/다회 wrap, `dropped_spans` 정확도, `count+dropped=total`, `seq` 단조, 슬롯 할당 고정(`allocations === capacity`), 스냅샷 격리·필드 순서, 비정상 capacity 폴백 |
| 2 | OFF vs 강제: OFF 일반 스팬 공유 `NOOP_HANDLE`(동결)·`spanSync`/`span` 반환값 유지·`mark` skip, OFF여도 4대 강제 이름 + `{mandatory:true}` + `mark` 강제 기록, ON/OFF 토글 후에도 `seq` 단조, 종료 시점 OFF 스팬 스킵, `mark`(profile_mark) 부모 연결·`beginSpan` 별칭·기본 `tid` |
| 3 | 비밀값·본문 0 B: 비밀값을 `name`으로 줘도 `"invalid"` 정규화, `status` 정규화, `opts.args`/`value`/`payload` 무시, 스팬 키는 9개뿐, JSONL에 비밀값·본문·키 0 |
| 4 | 중첩·쓰레드: `parent_id` 3단 중첩·형제·루트, `tid` 격리, `cancelled`·`error` 상태, `span`/`spanSync` 예외 재던짐, `end` 멱등, 명시 `parent_id`/`tid` |
| 5 | 시간축: 기본 단조 µs 정수, 자식 구간이 부모 구간 안, 쓰레드 간 같은 축, `monotonicUs()` |
| 6 | `summarizeByThread()`: `tid`별 `count/total_us/max_us/avg_us`, 반올림, 키 순서, wrap-around 창 기준, 빈 링 `{}` |
| 7 | `wk_host_rpc.mjs` 연결: `trace` 없음 기준선·감사 `seq` 1..N, `trace` 전달 시 `gate.check`/`vault.inject`/`http.fetch` 자동 강제 스팬(통과 `ok`/거부 `denied`), 감사 필드·`seq` 무훼손, 트레이스에 감사 필드/비밀값/본문/별칭 0, **OFF(`enabled:false`)에서도 RPC 강제 스팬 기록**, 잘못된 `trace` 옵션 무시, 핸들러 오류 매핑 유지, 단일 감사 기록 지점 정적 검사 |

기존 `experiments/wk-host-rpc-v1/test_wk_host_rpc.mjs` **193/193** 도 그대로 PASS다.

---

## 6. C# 코어 내장 로드맵 (WKAppBot 코어 = C#, 기존 실시간 소트/병합 = C++)

WKAppBot 코어는 **C#**이고, 주인님이 이미 만들어 둔 실시간 소트/병합기는 **C++20**이다. 이 사양(`wk_host.trace.span/1`)을 코어에 내장하는 길은 두 가지이며, 어느 쪽이든 **스키마·필드 순서·불변 조건은 이 문서 그대로**다(재발명 0).

### 공통 불변 조건 (1안·2안 모두)

- **쓰레드별(`tid`) 단조 시계(`monotonic µs`)**: 모든 `tid`가 같은 프로세스 단조 축을 쓴다. C#은 `Stopwatch.GetTimestamp() * 1_000_000 / Stopwatch.Frequency`(Windows `QueryPerformanceCounter`, Linux `clock_gettime(CLOCK_MONOTONIC)`, macOS `mach_absolute_time` 기반 — 벽시계 `DateTime.UtcNow` 금지). C++은 `std::chrono::steady_clock`(또는 같은 OS 단조 원시계)을 µs로 환산. `start_us`·`dur_us`는 정수 µs.
- **강제 추적 구간(`mandatory_span`)**: 고정 집합 `gate.check` · `asr.decode` · `vault.inject` · `http.fetch`(필요 시 `{mandatory:true}`). 게스트가 `enabled:false`를 요청해도 **무조건 기록**하고, 일반 스팬은 OFF에서 **분기 1개 O(1) 스킵**(공유 no-op 핸들).
- **비밀값·원음·전사 본문 0 B**: 스팬에는 `seq, tid, span_id, parent_id, name, start_us, dur_us, status, mandatory` **9필드만**. 금고 비밀값·오디오 PCM(원음)·전사 본문·URL·인자는 어떤 계층에서도 스팬에 넣지 않는다. `name`은 고정 문자셋 + 16자 이상 영숫자 런 거부(`invalid`), `status`는 `ok/error/denied/cancelled` 닫힌 집합.
- **고정 크기 링버퍼**: 생성 시 1회 할당, 제자리 덮어쓰기, 기록 중 할당 0, `dropped_spans` 정확, `seq`/`span_id` 단조, `count + dropped_spans === total_spans`.
- **쓰레드별 뷰**: `summarizeByThread()` = `tid`별 `count / total_us / max_us / avg_us`. 부모 연결은 `tid`별 열린 스팬 스택(또는 명시 `parent_id`).

### 1안 (초경량) — C# `struct` + 고정 링버퍼(`ArrayPool`)

C# 코어 안에서만 도는, 네이티브 산출물 0의 기본 내장안.

- **스팬 = 관리 `struct`(blittable, 참조 필드 0)**:
  ```csharp
  // WkTraceSpan.cs — mirror of SPAN_FIELDS (wk_host.trace.span/1)
  [StructLayout(LayoutKind.Sequential)]
  public struct WkTraceSpan
  {
      public long seq;            // monotonic, never reused
      public int tid;             // Environment.CurrentManagedThreadId (process-wide)
      public long span_id;
      public long parent_id;      // 0 = root (wire: null)
      public WkTraceSpanName name; // fixed id/enum for mandatory names; short UTF-8 span name otherwise
      public long start_us;       // Stopwatch.GetTimestamp() -> µs, one monotonic axis
      public long dur_us;
      public byte status;         // 0 ok, 1 error, 2 denied, 3 cancelled
      public byte mandatory;      // 1 = recorded even when enabled:false
  }
  ```
- **링버퍼**: `ArrayPool<WkTraceSpan>.Shared.Rent(capacity)`로 슬롯 배열을 한 번만 빌리고(`IDisposable`에서 `Return`) `head/count/seq/dropped` 인덱스로 제자리 덮어쓰기. 기록 경로에서 `new`·LINQ·박싱 0. `seq`·`span_id`는 `Interlocked.Increment`.
- **OFF 경로**: `if (!enabled && !mandatory) return WkTraceHandle.Noop;` — 공유 `readonly struct` no-op(분기 1개, 할당 0).
- **강제 구간**: `WkTrace.MandatorySpan(TraceNames.GateCheck, ...)` / `TraceNames.AsrDecode` / `TraceNames.VaultInject` / `TraceNames.HttpFetch`는 `enabled`를 읽지 않고 기록.
- **쓰레드 뷰**: `[ThreadStatic]`(또는 `ThreadLocal<int>`) 열린 스팬 스택, `SummarizeByThread()`는 `Dictionary<int, WkTraceThreadSummary>` → `count/total_us/max_us/avg_us`.
- 장점: 외부 의존 0, 관리 코드만으로 AOT/트리밍 친화, 플랫폼별 산출물 0, C# 코어에 바로 내장. 단점: C++ 엔진과 버퍼 공유는 불가(마샬링 필요).

### 2안 (초고속/통합) — C++20 고정 링버퍼 + 기존 실시간 소트/병합 훅 → `extern "C"` C ABI → C# P/Invoke 1줄

주인님의 **기존 C++20 실시간 소트/병합기**와 같은 링버퍼를 공유하는 통합안. 소트/병합은 재발명하지 않고 **이미 있는 훅에 trace 이벤트만 꽂는다**.

- **C++20 측**: `WkTraceRing`(고정 용량, `std::array`/단일 `new[]` 1회, `head/count/seq/dropped`, `std::atomic<uint64_t>` seq) + `monotonic_us()`(`steady_clock`). 기존 실시간 소트/병합기의 훅 지점에서 `wk_trace_begin/wk_trace_end`를 호출하고, `gate.check`·`asr.decode`·`vault.inject`·`http.fetch`는 `mandatory=true`로 강제 기록. `enabled:false`여도 강제 구간은 기록.
- **C ABI (`extern "C"`, `CallingConvention.Cdecl`, 헤더 `wk_trace_capi.h`)** — 플랫폼별 `.dll`(Windows) / `.so`(Linux·Android) / `.dylib`(macOS)로 빌드:
  ```c
  // wk_trace_capi.h — wk_trace_c/1 (field-for-field mirror of wk_host.trace.span/1)
  typedef struct WkTraceSpanC {
      uint64_t seq; int32_t tid; uint64_t span_id; int64_t parent_id; /* -1 = root */
      char name[64]; uint64_t start_us; uint64_t dur_us;
      uint8_t status; uint8_t mandatory;
  } WkTraceSpanC;

  void*    wk_trace_create(uint32_t capacity, int enabled);
  void     wk_trace_destroy(void* ring);
  void     wk_trace_set_enabled(void* ring, int enabled);
  uint64_t wk_trace_span_begin(void* ring, const char* name, int32_t tid, int64_t parent_id, int mandatory);
  void     wk_trace_span_end(void* ring, uint64_t span_id, uint8_t status);
  uint32_t wk_trace_snapshot(void* ring, WkTraceSpanC* out, uint32_t max);
  uint64_t wk_trace_dropped(const void* ring);
  uint64_t wk_trace_monotonic_us(void);
  ```
  (오디오 PCM·전사 포인터·비밀값을 받는 인자는 이 ABI에 없다 — **0 B 불변을 시그니처로 강제**.)
- **C# 코어 P/Invoke 1줄** — `experiments/wk-shorthand-cpp/bridges/csharp/WkShorthandNative.cs`(#1487)의 같은 패턴(`const string Lib`, `[DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]`, `[StructLayout(LayoutKind.Sequential)]` 미러 구조체)을 그대로 따른다:
  ```csharp
  private const string WkTraceLib = "wk_trace_native";
  [DllImport(WkTraceLib, CallingConvention = CallingConvention.Cdecl)]
  private static extern ulong wk_trace_span_begin(IntPtr ring, [MarshalAs(UnmanagedType.LPUTF8Str)] string name, int tid, long parentId, int mandatory);
  ```
- **재발명 0**: 실시간 소트/병합 C++20 구현·네이티브 로더(`WkShorthandNative.cs` 패턴)·링버퍼 계약(`trace_ring.mjs`의 `TraceRing`)을 그대로 재사용한다. C# 쪽은 같은 인터페이스(`ITraceRing`) 뒤에서 1안 ↔ 2안을 바꾼다(스키마 동일).
- 장점: C++ 엔진·C# 코어가 같은 링버퍼를 공유(제로 복사 스냅샷, 훅 오버헤드 최소), 실시간 소트/병합과 시간축 정합. 단점: 플랫폼별 네이티브 빌드·배포 필요(기존 `.dll`/`.so`/`.dylib` 산출물 경로 재사용).

### 선택 기준

- **먼저 1안**을 C# 코어에 내장해 `wk_host.trace.span/1`을 기본 제공하고, C++20 실시간 소트/병합 엔진 통합 시점에 같은 `ITraceRing` 인터페이스 뒤에서 **2안**으로 교체한다. 어느 쪽이든 `wk_host_rpc.mjs` 연결부의 `gate.check`/`vault.inject`/`http.fetch` 강제 스팬과 `summarizeByThread()` 뷰, 비밀값·원음·전사 0 B 불변은 동일하다.

---

## 7. 정직한 한계

- **레퍼런스 프로토타입**이다: 앱 런타임(안드로이드)은 아직 이 링버퍼를 호출하지 않고 로컬 Node 24에서만 검증했다. 순수 JS이며 WASM·워커를 쓰지 않는다.
- `tid`는 호출자가 주는 값(`worker_threads.threadId` 기본)이다. 실제 OS/커널 쓰레드 id를 자동으로 읽지는 않는다.
- 부모 연결은 `tid`별 LIFO 스택 기반이다. 한 `tid`에서 `await` 도중 다른 스팬이 끼어드는 완전 비동기 동시성은 `opts.parent_id`로 명시 지정해야 정확하다.
- `summarizeByThread()`는 **현재 저장 창(window)** 의 스팬만 집계한다(덮어써진 과거 스팬은 `dropped_spans`로만 남는다).
- 링버퍼는 프로세스 메모리 안에만 있다(파일 영속화·스트리밍 내보내기·회전은 범위 밖).
- 테스트의 `pass` 수는 구현·케이스가 늘면 달라진다. 정확한 수치는 실행 출력으로 확인한다.
- 저장소에 기존 `ProfileMark`/`profile_mark`/`trace` 규약이 없어(전체 grep 0건) 이 사양이 v1 규약을 새로 정한다. `profile_mark`는 `TraceRing#mark()`(0-duration 스팬)로 대응한다.
- **6절 C# 코어 내장 로드맵(1안 C# `struct`+`ArrayPool` / 2안 C++20 링버퍼+`extern "C"` C ABI+C# P/Invoke)은 설계 로드맵이며 이 PR에는 구현 코드가 없다.** .NET SDK가 이 환경에 없어 C#은 컴파일·실측하지 않았다.

추적: #1432 · 선행: #1551 · 이슈: #8856 / #8868 / #8877 (지시 원문)
