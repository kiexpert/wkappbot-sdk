# wk_host/1 — 단일 불변 JSONL RPC 경계 사양 (ABI 무관)

상태: **v1 확정(불변)** · 2026-12-29 · 추적: #1432 · 선행: #1534 (`experiments/wk-host-net-wasm/`, `wk_host/0`)

`wk_host/1`은 게스트(또는 어떤 호출자든)와 호스트 사이의 **모든 능력 호출을 한 가지 모양의 JSONL RPC 프레임**으로 통일하는 경계다.
WASM 선형 메모리 ABI·import 표·바이너리 핀 같은 `wk_host/0`의 ABI 결합을 이 계층에서 **제거**한다(ABI 무관).
호출자는 한 줄 JSON을 쓰고, 호스트는 한 줄 JSON으로 답한다. 버전과 권한은 **호출 전 핸드셰이크**로 협상하며, 모르는 필드는 **항상 무시**한다.

이 디렉터리는 사양서 + 레퍼런스 구현(`wk_host_rpc.mjs`) + 계약 테스트(`test_wk_host_rpc.mjs`) + `#1534` 호환 어댑터(`compat_wk_host_0.mjs`)만 담는다. 기존 앱 동작 변경은 0이다.

---

## 1. 프레임 (immutable v1 wire contract)

### 요청 (호출자 → 호스트) — JSON 한 줄

```json
{"v":1,"id":7,"cap":"http.fetch","op":"fetch","args":{"method":"GET","url":"https://api.github.com/repos/acme/widgets"}}
```

| 필드 | 타입 | 필수 | 규칙 |
| --- | --- | --- | --- |
| `v` | integer ≥ 1 | 예 | 프레임 버전. 핸드셰이크 뒤에는 **협상된 버전과 정확히 같아야** 한다. |
| `id` | integer 또는 string(1..64자) | 예 | 상관 식별자. 응답에 그대로 돌아온다. |
| `cap` | string | 예 | `^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$`. 6대 프리미티브 이름 또는 핸드셰이크 전용 `host`. |
| `op` | string | 예 | 같은 문자 규칙. `cap` 아래의 동작 이름. |
| `args` | object | 아니오(생략 = `{}`) | 동작 인자. 배열·null·비객체는 `ERR_FRAME`. |

### 응답 (호스트 → 호출자) — JSON 한 줄, 키 순서 고정 `v, id, ok, result, err`

```json
{"v":1,"id":7,"ok":true,"result":{"status":200,"bytes":123,"body":"{...}"},"err":null}
{"v":1,"id":7,"ok":false,"result":null,"err":{"code":"ERR_UNSUPPORTED_CAP","message":"unknown_capability","scope":"cap"}}
```

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `v` | 1 | 호스트가 말하는 프로토콜 버전(항상 `1`). |
| `id` | integer/string/null | 요청의 `id`. 프레임을 못 읽었으면 `null`. |
| `ok` | boolean | 성공 여부. |
| `result` | any | `ok=true`일 때만 값, 실패 시 `null`. |
| `err` | null 또는 object | 실패 시 `{code, message, ...detail}`. `code`는 `ERR_*` 문자열. 성공 시 `null`. |

### 불변 규칙 (v1에서 절대 바뀌지 않는다)

1. **모르는 필드 자동 무시 (에러 0)** — 봉투(top-level), `args`, 중첩 객체(`vault[]` 항목 등) 어디에든 v1이 모르는 필드가 있어도 **무시하고 정상 처리**한다. 이 필드 때문에 `ERR_*`가 나오지 않는다.
2. **모르는 `cap`/`op`는 깔끔한 거부** — 크래시·예외 던짐·프로세스 종료 없이 `ok=false`, `err.code="ERR_UNSUPPORTED_CAP"`을 돌려준다. `err.scope`가 `"cap"`(모르는 capability)인지 `"op"`(아는 capability의 모르는 op)인지 알려준다.
3. **응답 키는 다섯 개뿐** — 호스트는 `v, id, ok, result, err` 외의 필드를 응답에 추가하지 않는다.
4. **비밀값은 선을 넘지 않는다** — 어떤 응답의 `result`·`err`·감사 로그에도 금고 비밀값이 없다. 값은 호스트 안에서만 존재하고, 나가는 헤더에 붙는 순간에만 쓰인다.
5. **v1은 동결** — 깨지는 변경은 오직 새 버전(`v:2`)으로만. v1에 필드를 **추가**하는 변경은 선택 필드로만 가능하며, 구버전 호출자는 규칙 1로 그 필드를 무시한다.

---

## 2. 핸드셰이크 (`hello` / `negotiate`)

능력 호출 전에 **반드시** 한 번 핸드셰이크를 한다. 핸드셰이크도 같은 프레임 모양을 쓴다(`cap:"host"`, `op:"hello"` 또는 별칭 `op:"negotiate"`).

```json
{"v":1,"id":1,"cap":"host","op":"hello","args":{"supported_versions":[1],"declared_caps":["http.fetch","vault.inject"]}}
```

응답:

```json
{"v":1,"id":1,"ok":true,"result":{
  "selected_version":1,
  "supported_versions":[1],
  "declared_caps":["http.fetch","vault.inject"],
  "granted_caps":["http.fetch","vault.inject"],
  "refused_caps":[],
  "ops":{"http.fetch":["fetch"],"vault.inject":["inject"]},
  "audit_format":"wk_host.rpc.audit/1"
},"err":null}
```

### 입력 (`args`)

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `supported_versions` | integer[] (1 이상) | 호출자가 아는 프로토콜 버전. 비었거나 정수가 아니면 `ERR_FRAME`. |
| `declared_caps` | string[] | 호출자가 쓰겠다고 선언한 capability. 생략 = `[]`. 배열이 아니면 `ERR_FRAME`. 중복은 무시(첫 등장만 유지), 형식이 틀린 항목은 버린다. |

미지 필드(예: `client`, `trace_id`)는 무시한다.

### 버전 협상

- 호스트 지원 버전: `[1]` (`HOST_SUPPORTED_VERSIONS`).
- 교집합의 **최댓값**을 `selected_version`으로 고른다.
- 미래 호출자가 `v:2` 봉투로 `supported_versions:[2,1]`을 보내도 → `selected_version:1`로 **내려서 협상**된다. 핸드셰이크 봉투의 `v`는 정수 ≥ 1이면 받는다(이후 프레임은 협상 버전으로 고정).
- 교집합이 없으면(예: `[2]`만) → `ok=false`, `err.code="ERR_UNSUPPORTED_VERSION"`, `err.supported_versions:[1]`. 세션은 성립하지 않으며 실패한 재협상은 기존 세션도 무효화한다(기본 DENY, fail-closed).
- 핸드셰이크 성공 이후의 프레임은 `v === selected_version`이어야 한다. 다른 `v`(예: `v:2`)는 `ERR_VERSION`으로 깔끔히 거부한다.

### 권한 협상 (default DENY)

- 호스트 정책 `policy.capabilities`에 **객체로 존재하는** capability만 호스트가 내줄 수 있다(`allowed_caps`). 없는 capability는 선언해도 거부된다.
- `granted_caps = 선언 ∩ 호스트 허용`. 표준 순서는 `exec, http.fetch, vault.inject, fs.kv, speak, ui.render`.
- 선언했으나 못 받은 것은 `refused_caps`에 사유와 함께 실린다:
  - `not_allowed_by_host` — v1에는 있으나 호스트 정책이 거부
  - `unknown_capability` — v1에 없는 미래 capability(오류 아님, 그냥 조용히 거부)
- `ops`(응답 필드 `ops`)는 받은 capability별 허용 op 목록이다.
- 핸드셰이크 전의 어떤 호출도 `ERR_NOT_NEGOTIATED`로 거부한다.
- 핸드셰이크를 다시 하면 권한 집합은 **새 선언으로 교체**된다(줄이면 즉시 차단).
- `cap:"host"`는 핸드셰이크 전용이며 `granted_caps`에 절대 들어가지 않는다.

---

## 3. 6대 원시 프리미티브

| cap | op | args (v1) | result (성공) | 비고 |
| --- | --- | --- | --- | --- |
| `exec` | `run` | `{cmd, argv?, cwd?, timeout_ms?}` | 호스트 핸들러 반환값 | 호스트가 핸들러를 주입한다. 미배선 = `ERR_UNAVAILABLE` |
| `http.fetch` | `fetch` | `{method, url, vault?: [{handle, header}]}` | `{status, bytes, body}` (UTF-8) | 호스트 내장. `#1534` 정책 재사용(§6) |
| `vault.inject` | `inject` | `{handle, header}` | `{handle, header, injectable:true}` | 호스트 내장. **비밀값은 절대 응답에 없다**(§5) |
| `fs.kv` | `get` / `set` / `delete` / `keys` | `{key}` / `{key, value}` / `{key}` / `{}` | `{key, found, value}` / `{key, stored, bytes}` / `{key, deleted}` / `{keys}` | 호스트 내장. 세션 메모리, 상한 `max_keys`·`max_value_bytes` |
| `speak` | `say` | `{text, voice?, rate?}` | 호스트 핸들러 반환값 | 호스트가 핸들러를 주입한다 |
| `ui.render` | `render` | `{surface, ...}` | 호스트 핸들러 반환값 | 호스트가 핸들러를 주입한다 |

- `exec.run`·`speak.say`·`ui.render.render`는 이 프로토타입에서 **호스트가 주입하는 핸들러**(`new RpcHost({handlers: {"exec.run": fn, ...}})` 또는 기본 `handlers` 옵션)로만 실행된다. 핸들러가 없으면 `ERR_UNAVAILABLE`. 핸들러가 `RpcError(code, message)`를 던지면 그 코드로, 그 밖의 예외는 `ERR_INTERNAL`(메시지 은닉)로 매핑된다.
- 모든 핸들러는 `(args, ctx)`로 호출된다. `ctx = {id, cap, op, session, version}`(동결). `args`의 미지 필드는 핸들러가 무시하도록 전달된다(무시는 프로토콜 규칙).

### `fs.kv` 세부 규칙

- `key`: `^[A-Za-z0-9._:-]{1,64}$` 아니면 `ERR_ARGS`.
- `set`: `value` 필수(없으면 `ERR_ARGS`), JSON 직렬화 바이트가 `max_value_bytes`(기본 4096, 최대 65536) 초과 → `ERR_LIMIT`. 새 키인데 `max_keys`(기본 128, 최대 4096) 도달 → `ERR_LIMIT`. 기존 키 덮어쓰기는 허용.
- `get`: 없는 키는 `{found:false, value:null}`. 값은 복제본으로 돌려준다.
- `keys`: 정렬된 키 목록.

---

## 4. 에러 코드

| 코드 | 뜻 |
| --- | --- |
| `ERR_PARSE` | JSON 한 줄 파싱 실패 |
| `ERR_FRAME` | 봉투 형식 위반(`v`/`id`/`cap`/`op`/`args`, 핸드셰이크 인자 형식) |
| `ERR_VERSION` | 협상된 버전과 다른 `v`의 프레임 |
| `ERR_UNSUPPORTED_VERSION` | 핸드셰이크 버전 교집합 없음 |
| `ERR_NOT_NEGOTIATED` | 핸드셰이크 전 호출 |
| `ERR_UNSUPPORTED_CAP` | 모르는 `cap`(`scope:"cap"`) 또는 아는 `cap`의 모르는 `op`(`scope:"op"`). `cap:"host"`의 모르는 op 포함 |
| `ERR_CAP_DENIED` | 선언하지 않았거나 호스트 정책이 거부한 capability 호출 |
| `ERR_ARGS` | 동작 인자 검증 실패(예: `vault` 배열 모양, `fs.kv` key/value) |
| `ERR_POLICY_DENIED` | `http.fetch` 정책 거부(도메인·메서드·URL·본문 등) |
| `ERR_REDIRECT_DENIED` | 리다이렉트 홉 재검증 실패(도메인 탈출·자격증명·상한 등) |
| `ERR_TIMEOUT` | `http.fetch` 단일 데드라인 초과 |
| `ERR_NETWORK` | `http.fetch` 네트워크 실패 |
| `ERR_RESPONSE_TOO_LARGE` | 응답 본문 상한 초과 |
| `ERR_VAULT_DENIED` | 금고 별칭/헤더/비밀값 정책 거부 또는 주입 이스케이프 거부 |
| `ERR_VAULT_UNAVAILABLE` | 비밀값 부재 |
| `ERR_UNAVAILABLE` | 호스트 핸들러 미배선 |
| `ERR_LIMIT` | 줄/값/용량 상한 초과 |
| `ERR_INTERNAL` | 예기치 않은 호스트 오류(메시지 은닉) |

---

## 5. 금고(`vault.inject`) 불변식 — 비밀값 미노출 + 주입 이스케이프

- `vault.inject/inject`의 응답은 `{handle, header, injectable:true}` **메타데이터뿐**이다. 비밀값·`Bearer …` 헤더 값은 응답 JSON·`result` 객체·감사 로그 어디에도 없다.
- 실제 주입은 호스트가 `http.fetch` 처리 중에만 한다. `http.fetch`의 `args.vault: [{handle, header}]`에서 호스트가 별칭을 해석해 `Authorization: Bearer <secret>`을 만들어 그 자리에서 `Headers`에 넣는다.
- 게스트가 `vault[]` 항목에 `value` 같은 미지 필드를 넣어도 **무시**된다(게스트가 임의 헤더 값을 넣을 수 없다). `http.fetch`에 `vault`를 쓰려면 `vault.inject` capability가 협상으로 허가되어 있어야 한다(아니면 `ERR_CAP_DENIED`).
- `handle`: 정책 `vault.inject.keys`의 별칭만, `^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$`.
- `header`: 정책 `vault.inject.headers`(기본 `["Authorization"]`)만, `^[A-Za-z][A-Za-z0-9-]{0,63}$`.
- **도메인 바인딩(선택)**: `secrets[handle]`은 비밀값 문자열 또는 `{value, allowed_domains?}` 객체다.
  `allowed_domains`가 있으면 `http.fetch` 주입 때 대상 호스트가 그 목록에 속할 때만 비밀값을 붙인다
  (`http.fetch`의 `domains`와 같은 규칙: 정확 호스트 또는 `*.suffix`가 추가 라벨 1개만).
  목록이 아니거나 원소가 빈 문자열이면 `ERR_VAULT_DENIED`(`vault_domain_policy_invalid`), 목록 밖 호스트는
  `ERR_VAULT_DENIED`(`vault_domain_not_allowed`), fetch는 호출되지 않는다. 메타데이터 전용 `vault.inject`에는
  대상 호스트가 없으므로 도메인 검사 없이 `{handle, header, injectable:true}`를 돌려준다(비밀값 미노출).
- **주입 이스케이프(거부, 절대 정제-통과 아님)**:
  - 헤더 이름에 CR/LF/NUL/콜론/공백/비ASCII → `ERR_VAULT_DENIED` (`vault_header_invalid`)
  - 별칭에 CR/LF/경로 문자(`../`) 등 → `ERR_VAULT_DENIED` (`vault_handle_invalid`)
  - 비밀값이 CR/LF/공백/제어문자/비ASCII 포함(헤더 인젝션 시도) → `ERR_VAULT_DENIED` (`vault_secret_unsafe`). 비밀값은 출력 가능 ASCII(0x21–0x7E)만 허용.
  - 형성된 헤더 값도 출력 가능 ASCII+공백만 허용(최종 방어선).

---

## 6. `http.fetch` (호스트 내장, `#1534` 정책 재사용)

정책(호스트 `policy.capabilities["http.fetch"]`):

```json
{"domains":["api.github.com"],"methods":["GET","HEAD"],"timeout_ms":1000,"max_response_bytes":60000,"max_redirects":3}
```

- URL·도메인 검증은 **`../wk-host-net-wasm/wk_host_net.mjs`의 `validateUrl`·`domainAllowed`를 그대로 재사용**한다(재발명 0): HTTPS만, 정확 허용목록 또는 `*.suffix` 1단계 라벨, IP 리터럴·포트≠443·URL 자격증명 거부.
- `domains`가 없거나 비면 즉시 `ERR_POLICY_DENIED`(`http_no_domains_in_policy`). 정책 `methods`에 GET/HEAD 외가 있으면 정책 자체를 거부.
- GET/HEAD 읽기 전용. `body`가 비어있지 않으면 `ERR_POLICY_DENIED`(`http_body_denied`). 게스트가 헤더를 임의로 넣는 필드는 없다(미지 필드는 무시).
- 리다이렉트는 `manual`로 홉마다 `Location`을 재검증한다(최대 `max_redirects`, 도메인 탈출·자격증명·http·IP → `ERR_REDIRECT_DENIED`). 303은 GET 전환.
  금고 헤더는 **같은 오리진(scheme+host+port) 홉에서만** 다시 적용된다. 오리진이 바뀌는 홉에서는
  `Authorization` 등 주입 헤더를 **자동으로 박리**해 보낸다(다시 붙이지 않는다). 정책 도메인 안의 다른 호스트로
  리다이렉트될 때 비밀값이 새 도메인의 게스트/서버로 새지 않게 하기 위해서다.
- 단일 `AbortSignal.timeout(timeout_ms)`, 응답은 `max_response_bytes`(≤64 KiB) 상한(`ERR_RESPONSE_TOO_LARGE`).
- 성공 결과: `{status, bytes, body}` (`body`는 UTF-8 텍스트). 4xx/5xx HTTP 응답도 성공 프레임(`ok:true`, `result.status`에 코드)으로 돌려준다. 네트워크·타임아웃·정책은 실패 프레임이다.
- 응답 본문·URL·헤더 값은 감사 로그에 남지 않는다.

---

## 7. 감사 JSONL (단일 포맷, 단일 기록 지점)

모든 `dispatch()` 호출(핸드셰이크·파싱 실패·거부 포함)은 **정확히 한 줄**의 append-only JSONL을 남긴다. `wk_host_rpc.mjs`에서 `this.#record(` 호출 지점은 **1곳**(`dispatch` 안)이고 `appendFileSync(`도 **1곳**이다(소스 정적 검사로 고정).

필드(순서 고정):

| 필드 | 뜻 |
| --- | --- |
| `seq` | 1부터 **단조 증가**하는 정수. 감사 파일을 다시 열어도 마지막 `seq`에 이어서 증가한다. |
| `ts` | 호스트 시계(ms) |
| `session` | 호스트가 정한 세션 라벨(≤64자) |
| `v` | 요청 프레임 `v` (파싱 전이면 null) |
| `id` | 요청 `id` (없으면 null) |
| `cap` | 요청 `cap` (형식 검증 통과분만, 없으면 null) |
| `op` | 요청 `op` (형식 검증 통과분만, 없으면 null) |
| `decision` | `"allow"` 또는 `"deny"` |
| `err` | deny면 `ERR_*` 코드, allow면 null |
| `bytes` | allow면 `result` JSON UTF-8 바이트 수, deny면 0 |
| `ms` | 디스패치 경과(ms) |
| `arg_bytes` | `args` JSON UTF-8 바이트 수(**길이만** — 인자 원문 0 B) |

**인자 원문 0 B · 비밀값 0 B**: 감사 줄에는 `args`의 어떤 값(URL·본문·텍스트·KV 값·별칭)도, 금고 비밀값·`Bearer` 문자열도 들어가지 않는다. 구조적 메타데이터(`cap`·`op`·`err` 코드·길이·시간)만 남는다.

예시 한 줄:

```json
{"seq":4,"ts":1798519535212,"session":"s1","v":1,"id":40,"cap":"http.fetch","op":"fetch","decision":"allow","err":null,"bytes":211,"ms":3.41,"arg_bytes":142}
```

---

## 8. `#1534`(`wk_host/0`) `http.fetch` 호환 어댑터

`compat_wk_host_0.mjs`의 `WkHost0FetchAdapter`는 기존 `wk_host/0` 게스트 요청 JSON 모양을 그대로 받아 v1 프레임으로 옮기고, 결과를 `#1534`의 `CapabilityHost.fetchCapability`가 돌려주던 모양(`{decision, err, code, status, bytes, body}`)으로 되돌린다.

- 입력(레거시): `{"method":"GET","url":"https://api.github.com/repos/acme/widgets","vault":[{"handle":"gh_token","header":"Authorization"}]}`
- 동작: 최초 호출 시 `hello`(declared `["http.fetch","vault.inject"]`)를 자동 협상 → `{"v":1,"id":n,"cap":"http.fetch","op":"fetch","args":{...}}` 프레임 디스패치 → 결과 변환.
- 레거시 숫자 에러 코드(`ERR` from `wk_host_net.mjs`)로 매핑: 정책/금고 거부 → `-1 EPERM`, 모르는 cap → `-2 ENOTINMANIFEST`, 인자/파싱/버전 → `-3 EINVAL`, 타임아웃 → `-4 EDEADLINE`, 상한 → `-5 ENOSPC`, 네트워크 → `-7 EAGAIN`.
- 레거시의 미지 필드는 어댑터에서 버려진다(v1의 "모르는 필드 무시" 규칙과 같은 방향). 비밀값은 어댑터를 거치지 않는다(별칭만 전달).
- 참고: `wk_host/0`는 미지 필드를 `request_field_unknown`으로 거부했지만, v1 경계에서는 무시가 규칙이다. 레거시 요청 모양은 그대로 유효하다.

---

## 9. 레퍼런스 구현 API (`wk_host_rpc.mjs`)

외부 의존 0, Node 24 호환. ESM.

```js
import { RpcHost, negotiate, dispatch, CAPS, CAP_OPS, ERR_CODES, PROTOCOL } from './wk_host_rpc.mjs';

const host = new RpcHost({
  policy: { capabilities: { /* ... §3/§6 정책 ... */ } },
  secrets: { gh_token: process.env.TOKEN ?? '' },
  handlers: { 'exec.run': async (args, ctx) => ({ exit_code: 0, stdout: '' }) },
  fetchImpl: globalThis.fetch,
  auditFile: '/path/audit.jsonl',   // 선택: append-only, 재오픈 시 seq 이어짐
  session: 's1',
  now: Date.now,
  trace: null,                      // 선택: ../wk-host-trace/trace_ring.mjs TraceRing (미전달 = 동작 100% 동일)
});

const helloRes = await host.negotiate({ supported_versions: [1], declared_caps: ['http.fetch', 'vault.inject'] });
const res = await host.dispatch('{"v":1,"id":1,"cap":"http.fetch","op":"fetch","args":{...}}');
host.auditEntries; host.auditJsonl; host.negotiated; host.meta;
```

- `RpcHost#negotiate(helloArgs | helloFrame, id?)` — 핸드셰이크 헬퍼(내부적으로 `dispatch`를 거쳐 감사 1줄).
- `RpcHost#dispatch(lineOrFrame)` — 유일한 진입점. 항상 Promise<응답 객체>.
- 모듈 함수 `negotiate(host, hello)`, `dispatch(host, frame)` — 같은 동작의 함수형 별칭.
- `normalizeFrame(input)` — 프레임 정규화(테스트·디버그용), `toJsonl(value)` — 한 줄 직렬화.
- `RpcError(code, message)` — 호스트 핸들러가 던지는 구조적 오류.
- 선택 옵션 `trace`(=`beginSpan`을 가진 객체, `../wk-host-trace/trace_ring.mjs`의 `TraceRing`)를 넘기면 `gate.check`·`vault.inject`·`http.fetch`가 자동 `mandatory_span`으로 기록된다(`status`: `ok`/`denied`/`error`). 감사 JSONL·응답·에러 코드는 바뀌지 않는다. 자세히는 [`../wk-host-trace/TRACE_SPEC.md`](../wk-host-trace/TRACE_SPEC.md).

---

## 10. 계약 테스트 (`test_wk_host_rpc.mjs`, Node 24, 외부 의존 0)

```sh
node test_wk_host_rpc.mjs
# -> {"suite":"wk_host_rpc","node":"v24.24.0","v8":"13.6.233.17-node.66","pass":213,"fail":0,...}
```

테스트 절:

0. **ABI 표면** — 6대 프리미티브 이름·op, 프로토콜 버전 1, 요청/응답/감사 필드 순서, 모듈 export.
1. **`v1` 핸드셰이크** — `hello`/`negotiate` 별칭, `selected_version`·`supported_versions`·`declared_caps`·`granted_caps`·`refused_caps`·`ops`·`audit_format`, 부분 허가·거부 사유, 미래 `v:2` 봉투의 `supported_versions:[2,1]` 다운 협상, `v2` 전용 클라이언트의 `ERR_UNSUPPORTED_VERSION`(크래시 0), 잘못된 인자, 핸드셰이크 미지 필드 무시.
2. **프레임 파싱/검증** — 파싱 실패 `ERR_PARSE`, 배열/non-object, `id` 누락, `cap` 문자 규칙, `args` 배열, `v:0`, `args` 생략, 줄 상한, 매 호출 감사 1줄.
3. **버전 고정 + 미지 필드 내성** — 협상 후 `v:2` 프레임 → `ERR_VERSION`; 봉투·`args`·중첩에 미지 필드를 잔뜩 넣어도 정상 처리(에러 0).
4. **권한 게이팅** — 선언 안 한 cap `ERR_CAP_DENIED`(핸들러 미실행), 호스트가 거부한 cap 도 `ERR_CAP_DENIED`(`refused_caps` `not_allowed_by_host`), 모르는 cap·op `ERR_UNSUPPORTED_CAP`(`scope` cap/op), `host` 미지 op, 재협상으로 권한 축소, 실패한 재협상의 fail-closed.
5. **6대 프리미티브** — `exec.run`·`speak.say`·`ui.render.render` 핸들러 경로(미지 args 무시), `fs.kv` set/get/keys/delete/용량·키·값 상한, 핸들러 미배선 `ERR_UNAVAILABLE`, `RpcError` 코드 매핑과 일반 예외의 `ERR_INTERNAL`(비밀값 미노출).
6. **`vault.inject`** — 메타데이터만 응답, 응답/감사에 비밀값 0, 정책 밖 별칭·헤더 거부, 헤더 CRLF/콜론 인젝션, 별칭 CRLF/경로 조작, 비밀값 부재, **위험 비밀값(CRLF·공백·개행·비ASCII) 주입 이스케이프 거부**, 미허가 cap 차단.
7. **`http.fetch`** — 모의 HTTP 서버로 허용 도메인 GET + 금고 주입(서버가 `Authorization: Bearer <secret>` 수신, **게스트가 넣은 `value`/`headers` 무시**), 응답/감사에 비밀값·본문 0, 익명 GET·HEAD·404, 도메인/스킴/IP/포트/자격증명/POST/본문/URL 거부(요청 0), 리다이렉트 허용 홉 + 같은 오리진 헤더 재적용, evil 탈출(`redirect_domain_denied`, evil은 fetch조차 안 함), 자격증명 리다이렉트, 루프 상한, Location 없음, 303, 타임아웃(80ms, 2s 내), 응답 상한 초과, `vault.inject` 미허가 시 금고 사용 차단, 금고 인자 모양 오류, 도메인 미선언 정책.
8. **감사 불변식** — 모든 줄이 `AUDIT_FIELDS`와 순서 일치, `seq` 1..N 연속, decision/err 일관성, `ts` 수치, `ms≥0`, `arg_bytes` 정수·양수, 인자 값·비밀값 0, 감사 파일 append-only + 재오픈 `seq` 이어짐 + 세션 라벨, **단일 기록 지점 정적 검사**(`this.#record(` 1회, `appendFileSync(` 1회, 정의 1회, `dispatch` 안).
9. **`#1534` 호환 어댑터** — 레거시 요청 JSON → v1 프레임 → 레거시 결과 모양(`decision/err/code/status/bytes/body`), 자동 핸드셰이크 감사, 서버 헤더 수신, 비밀값 0, 레거시 도메인/메서드 거부 코드(-1), 깨진 JSON(-3), 404 허용, 모듈 함수 `negotiate`/`dispatch`.
10. **레드팀 회귀(F-02)** — `secrets[handle]`의 `allowed_domains` 바인딩(정확 호스트·`*.suffix` 1라벨, 목록 밖 `vault_domain_not_allowed`·fetch 0, 잘못된 정책 `vault_domain_policy_invalid`), 메타데이터 `vault.inject` 유지, 크로스오리진 리다이렉트에서 1홉만 `Authorization` 부착·2홉은 자동 박리(null), 응답/감사 비밀값 0.

---

## 11. 정직한 한계

- **레퍼런스 프로토타입**이다: 앱 런타임(안드로이드)은 아직 이 경계를 호출하지 않고, 로컬 Node 24에서만 검증했다. `wk_host_rpc.mjs`는 순수 JS이며 WASM·워커를 쓰지 않는다(ABI 무관).
- `exec.run`·`speak.say`·`ui.render.render`는 호스트가 핸들러를 주입해야 동작한다. 이 PR에는 실제 프로세스·TTS·렌더러 배선이 없다. `http.fetch`·`vault.inject`·`fs.kv`만 호스트 내장 레퍼런스 구현이 있다.
- `fs.kv`는 세션 메모리다(디스크 영속화 없음).
- 감사 로그는 호스트가 지정한 파일에 `appendFileSync`로 쓴다(호출자 프로세스 내 단일 지점). 파일 잠금·회전은 범위 밖.
- `http.fetch`의 DNS 재바인딩 방어는 `#1534`와 같은 수준(허용목록 정확 일치 + IP 리터럴 거부)이다.
- 비밀값 형식 제한(출력 가능 ASCII)은 헤더 인젝션을 막기 위한 v1 정책이다. 줄바꿈이 들어가는 멀티라인 비밀값은 v1에서 주입할 수 없다.

추적: #1432 · 선행: #1534
