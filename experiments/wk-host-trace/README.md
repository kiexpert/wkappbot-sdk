# wk_host/1 trace.span · profile_mark · mandatory_span 고정 링버퍼

`wk_host/1`(#1551 `experiments/wk-host-rpc-v1/`) 위에 얹는 **커널 레벨 프로파일링 트레이스**다.
고정 크기 링버퍼(`TraceRing`)에 전 계층·전 쓰레드가 **단조 시계 µs** 로 스팬을 남기고,
게스트가 `enabled:false`를 요청해도 **강제 추적 구간(`mandatory_span`)** 은 무조건 기록한다.
스팬은 구조 메타데이터뿐이다 — **비밀값·인자·본문 0 B**. 사양 전문은 [`TRACE_SPEC.md`](./TRACE_SPEC.md).

- 기존 앱 동작 변경 **0** — `experiments/wk-host-trace/` 순수 추가 + `wk_host_rpc.mjs` 선택 옵션 `{ trace }` 최소 연결.
- 외부 의존 **0**, **Node 24** ESM. `.wasm` 0개.

## 파일

| 파일 | 내용 |
|---|---|
| `TRACE_SPEC.md` | v1 사양 — 스팬 9필드(`seq, tid, span_id, parent_id, name, start_us, dur_us, status, mandatory`), 단일 단조 µs 축, 링버퍼 계약, 강제 구간, `{ trace }` 연결, API 표, **C# 코어 내장 로드맵(1안 C# `struct`+`ArrayPool` / 2안 C++20 링버퍼+`extern "C"` C ABI+C# P/Invoke 1줄, `WkShorthandNative.cs` 패턴)**, 한계 |
| `trace_ring.mjs` | 레퍼런스 구현: `TraceRing` 고정 크기 링(생성자 1회 슬롯 할당, 제자리 덮어쓰기, `dropped_spans`, OFF O(1) 공유 `NOOP_HANDLE`), `mandatory_span` 고정 집합 `gate.check/asr.decode/vault.inject/http.fetch`, `mark()`(profile_mark), `summarizeByThread()`, `snapshot()`/`toJsonl()` |
| `test_trace_ring.mjs` | Node 24 계약 테스트 **147 체크** (모의 HTTP 서버 포함, 비밀값·본문 마커는 런타임 생성) |

## 검증

```sh
node test_trace_ring.mjs
# -> {"suite":"wk_host_trace_ring","node":"v24.24.0","v8":"13.6.233.17-node.66","schema":"wk_host.trace.span/1","pass":147,"fail":0,"failures":[]}

node ../wk-host-rpc-v1/test_wk_host_rpc.mjs
# -> {"suite":"wk_host_rpc",...,"pass":193,"fail":0,"failures":[]}
```

- 검증 환경: Node **v24.24.0** (V8 13.6.233.17-node.66).
- `bash scripts/public-safety-scan.sh experiments/wk-host-trace` → `PUBLIC-SAFETY HITS 0`
- `python3 scripts/private-name-check.py experiments/wk-host-trace --owner kiexpert --hash 754961bb6a5574dd` → `hits=0`
- `wk_host_rpc.mjs` 쪽도 같은 스캔 0 hits · 기존 `test_wk_host_rpc.mjs` 193/193 무훼손.

## 계약 테스트 범위 (요약)

| 절 | 내용 |
|---|---|
| 0 | 스키마·`SPAN_FIELDS` 순서·`MANDATORY_SPANS` 고정 집합·`SPAN_STATUSES`·`isMandatorySpan`·`NOOP_HANDLE` 동결 |
| 1 | 링버퍼 wrap-around·`dropped_spans` 정확도·`count+dropped=total`·`seq` 단조·슬롯 할당 고정·스냅샷 격리·비정상 capacity 폴백 |
| 2 | OFF 일반 스팬 공유 `NOOP_HANDLE` O(1) 스킵 vs `mandatory_span`(4대 이름·`{mandatory:true}`·`mark`) 강제 기록, ON/OFF 토글, `mark`(profile_mark)·`beginSpan` 별칭·기본 `tid` |
| 3 | 비밀값·인자·본문 0 B: `name` 토큰 정규화(`"invalid"`), `status` 정규화, `opts` 페이로드 무시, 9필드뿐 |
| 4 | `parent_id` 3단 중첩·형제·루트, `tid` 격리, `cancelled`/`error`, `span`/`spanSync` 예외 재던짐, `end` 멱등, 명시 `parent_id`/`tid` |
| 5 | 단일 단조 µs 시간축: 정수, 자식 구간 ⊂ 부모 구간, 쓰레드 간 같은 축 |
| 6 | `summarizeByThread()`: `tid`별 `count/total_us/max_us/avg_us`, 반올림, wrap 창 기준, 빈 링 |
| 7 | `wk_host_rpc.mjs` `{ trace }`: `gate.check`/`vault.inject`/`http.fetch` 자동 강제 스팬, 감사 `seq`·필드 무훼손, 트레이스에 비밀값·본문·별칭 0, OFF에서도 강제 스팬, 잘못된 `trace` 옵션 무시, 핸들러 오류 매핑 유지, 단일 감사 기록 지점 정적 검사 |

## 한계

- 레퍼런스 프로토타입이다 — 앱 런타임(안드로이드)은 아직 호출하지 않고 로컬 Node 24에서만 검증했다.
- **C# 코어 내장 로드맵(TRACE_SPEC 6절)은 설계만** 있고 구현 코드는 없다(1안 C# `struct`+`ArrayPool` / 2안 C++20 고정 링버퍼+기존 실시간 소트/병합 훅+`extern "C"` C ABI+`WkShorthandNative.cs` 패턴 P/Invoke). .NET SDK가 없어 C# 컴파일은 하지 않았다.
- 부모 연결은 `tid`별 LIFO 스택 기반(같은 `tid`의 완전 비동기 동시 중첩은 `opts.parent_id` 명시).
- `summarizeByThread()`는 현재 저장 창 기준. 링버퍼는 프로세스 메모리 안에만 있다(영속화·회전 없음).

추적: #1432 · 선행: #1551
