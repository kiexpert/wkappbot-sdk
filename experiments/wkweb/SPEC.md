# wkweb — `a11y` 중심 · `CDP` 어댑터 사양

상태: **프로토 v1** · 2026-12-29 · 추적: #1432 · 선행 규약: #1551 (`wk_host/1`) · 하네스 경계: #1556

`wkweb`은 **접근성 의미 모델(`a11y`)이 본체**이고, 웹(CDP)과 네이티브 앱(Android)이 그 **같은 `a11y` 노드로 해석·투영**되는 통합 인터페이스다.
호출자는 아래가 웹(CDP)인지 앱 접근성 트리인지 몰라도 되고, 오직 **정규 `a11y` 노드**와 **같은 5동사**만 본다.
`web`은 같은 인터페이스의 **별칭**이다(프레임 `cap`으로 `wkweb`·`web` 둘 다 받는다. 3단계 `exec wkweb` / `exec web` 직통도 같은 이름을 쓴다).

이 디렉터리는 사양서 + 순수 `Node 24` 레퍼런스 구현(`wkweb.mjs`) + 계약 테스트(`test_wkweb.mjs`)만 담는다.
**기존 앱 동작 변경 0** — 앱 런타임은 아직 이 경계를 호출하지 않는다.

---

## 1. 철학 — `a11y`가 본체, 웹은 어댑터

```
                 ┌──────────────────────────────────────────────────────────────┐
                 │  호출자 (에이전트 · McpServer · 하네스 · exec wkweb / exec web)   │
                 └───────────────────────────────┬──────────────────────────────┘
                                                 │  wk_host/1 JSONL 프레임 · 5동사
                                                 ▼
                 ┌──────────────────────────────────────────────────────────────┐
                 │  wkweb host  (createWkwebHost)                                │
                 │   하네스 선판정 gate · 승인/권한 · 단일 감사 JSONL             │
                 │   stale ref 거부 · vault 주입 · URL 스킴 가드 · 비밀값 마스킹  │
                 └───────────────────────────────┬──────────────────────────────┘
                                                 │  정규 a11y 노드
                                                 │  (ref · role · name · state · actions · children)
                 ┌───────────────────────────────▼──────────────────────────────┐
                 │  본체: a11y 단일 의미 모델                                      │
                 │  "웹도 앱도 결국 사람이 읽는 의미 트리 하나다"                    │
                 └───────────┬─────────────────────────────────┬────────────────┘
                             │                                 │
             ┌───────────────▼────────────────┐   ┌────────────▼───────────────────┐
             │ 웹 어댑터  (kind: "cdp")        │   │ 앱 어댑터  (kind: "android")     │
             │ CDP Accessibility.getFullAXTree │   │ AccessibilityNodeInfo 트리      │
             │ (DOM 폴백 → kind: "canonical")  │   │ (네이티브 앱 화면)               │
             └────────────────────────────────┘   └────────────────────────────────┘
```

호출자가 보는 것은 언제나 **같은 정규 `a11y` 노드**뿐이다. 같은 화면 의미를 가진 웹 페이지와 Android 화면은
`projectCdpAxTree` / `projectAndroidTree`를 거친 뒤 **ref까지 포함해 완전히 같은 스냅샷**이 된다(계약 테스트 A11·B7에서 증명).
따라서 에이전트는 "웹 도구"와 "앱 도구"를 따로 배우지 않고 `open · find · click · fill · state` 다섯 동사만 쓰면 된다.

**절대 뒤집지 않는 규칙**

1. 본체는 `a11y` 정규 노드 하나다(`role · name · state · actions · ref`). 백엔드(CDP/Android)는 어댑터다.
2. 모든 `open` · `click` · `fill` (그리고 읽기 동사도)은 **어댑터 호출 전에 하네스 게이트의 판정**을 받는다. 거부 시 어댑터 호출은 `0`이다.
3. stale `ref`는 어댑터를 부르기 전에 거부한다. ref는 스냅샷 세대를 품고 있어서 다른 노드로 오인될 수 없다.
4. 비밀번호·카드 같은 민감 필드는 **`vault` 핸들 주입만** 허용한다. 평문 값은 거부하고, 비밀값은 응답·오류·감사 로그에 **0 B**도 남지 않는다.
5. 사람 탭 vs AI 탭 격리 · 포커스 탈취 `0` — 어댑터는 전용 AI 탭(오프스크린 WebView / 헤드리스 CDP 타깃)만 다루며, 포커스를 뺏거나 사람 탭을 공유하겠다고 선언한 어댑터는 호스트가 생성 단계에서 거부한다.
6. 모르는 필드는 조용히 무시한다(forward-compatible). 모르는 `cap`/`op`는 크래시 없이 깔끔한 `ERR_UNSUPPORTED_CAP`으로 거부한다.

---

## 2. 정규 `a11y` 노드 스키마

```
{
  "ref": "e6g1",            // 스냅샷 안에서만 유효한 주소. e<순서>g<세대>. 스냅샷 밖에서는 null
  "role": "button",         // 정규 role (아래 CANONICAL_ROLES 중 하나)
  "name": "로그인",          // 접근성 이름 (trim, 최대 512자)
  "state": {
    "disabled": false,      // boolean
    "hidden": false,        // boolean
    "focused": false,       // boolean
    "editable": true,       // 파생: fill 가능한 role & !readonly & !disabled & !hidden
    "readonly": false,      // boolean
    "required": false,      // boolean
    "checked": false,       // true | false | "mixed" | null (체크 개념이 없으면 null)
    "selected": false,      // boolean
    "expanded": null,       // true | false | null
    "sensitive": false,     // 비밀번호/카드 등 — 값은 "[REDACTED]"
    "value": null           // 문자열 | null. 민감 필드의 비어 있지 않은 값은 "[REDACTED]"
  },
  "actions": ["click"],     // 이 노드에 허용된 동사: "click" | "fill" (파생, 최대 2개)
  "children": []            // 정규 노드 배열
}
```

- 키 순서는 `ref, role, name, state, actions, children`으로 고정하고, `state` 키 순서는
  `disabled, hidden, focused, editable, readonly, required, checked, selected, expanded, sensitive, value`로 고정한다.
- 노드/`state`/봉투의 **모르는 필드는 무시**한다. 알 수 없는 `role`은 `generic`으로 투영한다.
- `actions`는 `role`+`state`에서 파생한다.
  - `click`: `button · link · checkbox · radio · switch · combobox · option · menuitem · tab` 이고 `!disabled && !hidden`
  - `fill`: `textbox · searchbox · spinbutton` 이고 `editable`일 때
  - 호출자가 `actions`를 넘겨도 **파생 집합을 줄일 수만 있고 늘릴 수 없다**(불가능한 동사 위조 차단).
- `name`은 trim 후 최대 512자, `value`는 최대 4,096자. `value === ""`는 `null`로 정규화한다.
- 민감 필드(`sensitive: true`)는 빈 값이 아니면 `value`를 `"[REDACTED]"`로 고정한다. 원문은 노드·스냅샷·감사 어디에도 없다.
  - CDP 쪽 판별: 속성 `protected`/`sensitive`/`password`, 또는 노드의 `inputType === "password"`/`sensitive === true`
  - Android 쪽 판별: `isPassword === true`, `sensitive === true`, `inputType === "password"`
- 정규 `role` 집합(`CANONICAL_ROLES`, 40종): `document, generic, group, banner, navigation, main, form, region, article, complementary, contentinfo, paragraph, heading, statictext, button, link, textbox, searchbox, checkbox, radio, switch, combobox, listbox, option, menuitem, tab, spinbutton, img, list, listitem, table, row, cell, dialog, alert, status, progressbar, slider, separator, toolbar`.
- 역할 별칭 예: `RootWebArea/WebArea` → `document`, `StaticText` → `statictext`, `textfield/textarea` → `textbox`, `pushbutton/togglebutton` → `button`, `radiobutton` → `radio`, `image` → `img`, `gridcell/columnheader/rowheader` → `cell`, `none/presentation` → `generic`.

### 2.1 백엔드 투영표

| 정규 `a11y` | CDP `Accessibility.getFullAXTree` | Android `AccessibilityNodeInfo` |
| --- | --- | --- |
| `role` | `role.value` (별칭 정규화) | `className` 짧은 이름: `Button/ImageButton→button`, `EditText→textbox`, `TextView→statictext`(단 `isClickable`이면 `link`), `CheckBox→checkbox`, `RadioButton→radio`, `Switch/ToggleButton→switch`, `ImageView→img`, `SeekBar→slider`, `ProgressBar→progressbar`, `Spinner/AutoCompleteTextView→combobox`, `ListView/RecyclerView→list`, `WebView→document`, `isHeading→heading` |
| `name` | `name.value` | 입력 계열: `contentDescription \|\| hintText`; 그 밖: `contentDescription \|\| text \|\| hintText` |
| `state.value` | `value.value` | 입력 계열: `text` (빈 문자열은 null); 그 밖: null |
| `state.disabled` | 속성 `disabled` | `isEnabled === false` |
| `state.hidden` | 속성 `hidden` | `isVisibleToUser === false` |
| `state.focused` | 속성 `focused` | `isFocused === true` |
| `state.readonly` | 속성 `readonly` | `isReadOnly === true` 또는 (입력 계열 & `isEditable === false` & `isEnabled !== false`) |
| `state.required` | 속성 `required` | `isRequired === true` |
| `state.checked` | 속성 `checked` (tristate `true`/`false`/`mixed`) | 체크 가능(`isCheckable` 또는 checkbox/radio/switch) → `isChecked === true` |
| `state.selected` | 속성 `selected` | `isSelected === true` |
| `state.expanded` | 속성 `expanded` | `isExpanded`(boolean) |
| `state.sensitive` | 속성 `protected`/`sensitive`/`password`, `inputType:"password"` | `isPassword`, `sensitive`, `inputType:"password"` |
| `state.editable` | (파생) `role`+`readonly`+`disabled`+`hidden` | (같은 파생식) |

- CDP 노드 `ignored: true`는 노드 자체를 버리고 **자식들을 제자리로 끌어올린다**.
- Android 노드 `isImportantForAccessibility: false`는 버린다. 숨김 노드(`isVisibleToUser:false`)는 `hidden: true`로 남기되 `actions`는 비운다.
- DOM 폴백(CDP를 못 쓸 때)은 DOM 요소를 같은 정규 노드 모양으로 정규화해 어댑터 `kind: "canonical"`의 노드로 넣는다(`normalizeA11yNode`).

---

## 3. 어댑터 계약

```js
const adapter = {
  kind: 'cdp' | 'android' | 'canonical',
  tabIsolation: 'dedicated',            // 사람 탭과 격리된 전용 AI 탭
  async open(url, ctx) {},              // 게이트 통과 뒤에만 호출된다
  async snapshot(ctx) {},               // -> { url, title, nodes }  (원시 백엔드 노드)
  async click(node, ctx) {},            // node = 정규 a11y 노드(children 제외)
  async fill(node, value, ctx) {},      // value = 평문 또는 vault에서 막 푼 비밀값
};
```

- `kind: "cdp"`: `nodes`는 `Accessibility.getFullAXTree`의 `AXNode[]` (flat, `nodeId`/`parentId`/`childIds`).
- `kind: "android"`: `nodes`는 `AccessibilityNodeInfo` 모델의 루트 배열(중첩 `children`).
- `kind: "canonical"`: `nodes`는 정규 노드 모양(중첩 `children`). DOM 폴백·합성 테스트용.
- 호스트는 `validateAdapterContract`로 어댑터를 검사한다: `kind` 유효, `snapshot`/`open` 존재, 그리고
  **`stealsFocus: true`**(포커스 탈취 선언) 또는 **`tabIsolation: "shared"`**(사람 탭 공유 선언)면
  `createWkwebHost`가 `ERR_ADAPTER`로 거부한다.
- `ctx`는 `{ session, op, generation }` 동결 객체다. 어댑터는 이 밖의 세션 상태를 몰라도 된다.
- 어댑터가 던진 예외의 메시지는 **호스트가 절대 전달하지 않는다**(비밀값 혼입 방지). 항상 `{code:"ERR_ADAPTER", message:"adapter_error"}`.
- `click`/`fill` 뒤 호스트는 **반드시 `snapshot()`을 다시 불러** 스냅샷 세대를 올린다(이전 ref 전부 무효).

---

## 4. 5동사 JSONL 계약 (`wk_host/1` 봉투 재사용)

요청 한 줄, 응답 한 줄. 봉투 모양은 `wk_host/1`(#1551)과 같다.

```json
{"v":1,"id":7,"cap":"wkweb","op":"click","args":{"ref":"e6g1"}}
{"v":1,"id":7,"ok":true,"result":{"clicked":true,"ref":"e6g1","generation":2,"url":"https://example.com/login","title":"로그인","count":8,"truncated":false,"nodes":[...]},"err":null}
```

| 필드 | 규칙 |
| --- | --- |
| `v` | 정수. 이 프로토는 `1`만 지원. 다른 값은 `ERR_VERSION`(지원 목록 `[1]` 동봉), 정수 아님/누락은 `ERR_FRAME` |
| `id` | 정수(≥0) 또는 1..64자 문자열. 응답에 그대로 반환. 아니면 `ERR_FRAME`(응답 `id:null`) |
| `cap` | `"wkweb"` 또는 별칭 `"web"`. 그 밖의 이름은 `ERR_UNSUPPORTED_CAP` (`scope:"cap"`) |
| `op` | `open` · `find` · `click` · `fill` · `state` 중 하나. 그 밖은 `ERR_UNSUPPORTED_CAP` (`scope:"op"`) |
| `args` | 객체. 생략 = `{}`. 배열·null·비객체는 `ERR_FRAME` |

- 응답 키는 다섯 개뿐, 순서 고정: `v, id, ok, result, err`.
- **모르는 필드는 봉투·`args`·원시 백엔드 노드 어디에 있어도 무시**한다(에러 0).
- 파싱 실패는 `ERR_PARSE`(응답 `id:null`). 어떤 입력에도 프로세스는 죽지 않는다.
- JSONL 입출력 도우미: `host.handleLine(line) -> Promise<string>` (응답 한 줄). 객체를 바로 다룰 때는 `await host.dispatch(frame)`.

### 4.1 동사별 `args` · 결과

| op | `args` | 성공 `result` | 비고 |
| --- | --- | --- | --- |
| `open` | `{url}` | 스냅샷(`{generation,url,title,count,truncated,nodes}`) | `http:`/`https:`만. 자격증명(`user:pass@`) 금지. 길이 ≤ 4096 B |
| `state` | `{}` | 스냅샷 | 어댑터 `snapshot()` 새로 호출, 세대 +1 |
| `find` | `{role?, name?, text?, regex?, limit?, includeHidden?, caseSensitive?}` | `{generation, total, count, matches}` | 현재 스냅샷에서 검색(어댑터 호출 없음) |
| `click` | `{ref}` | `{clicked:true, ref, ...스냅샷}` | 게이트 → `adapter.click` → 재스냅샷(세대 +1) |
| `fill` | `{ref, value}` 또는 `{ref, vault}` | `{filled:true, ref, via:"value"\|"vault", ...스냅샷}` | 게이트 → (vault 해석) → `adapter.fill` → 재스냅샷 |

- **스냅샷 모양**: `{ generation, url, title, count, truncated, nodes:[{ref, role, name, state, actions, depth}] }`.
  `nodes`는 깊이 우선 전위 순회 순서, `ref = "e<순서>g<세대>"`. 최대 `maxNodes`(기본 500)개, 넘으면 `truncated:true`.
- **`find` 매칭**:
  - `role`: 정규 role 정확 일치(별칭 정규화)
  - `name`: 접근성 이름 부분 문자열(대소문자 무시 기본)
  - `text`: `name` 또는 **비민감** `state.value` 부분 문자열
  - `regex`: JS 정규식(≤256자, `caseSensitive:true`가 아니면 `i`). `name`/비민감 `value`에 검사. 잘못된 정규식은 `ERR_ARGS`
  - 조건은 전부 AND. `limit`은 1..200(기본 50). `includeHidden` 기본 false. 민감 `value`는 검색 대상에서 제외.
  - `find`는 스냅샷이 없으면 `ERR_NO_SNAPSHOT`.
- **ref 문법**: `^e([1-9][0-9]{0,5})g([1-9][0-9]{0,5})$`.
  - 세대가 현재와 다르면 → `ERR_STALE_REF` (어댑터 호출 0)
  - 형식이 틀리거나 같은 세대에 없는 번호 → `ERR_UNKNOWN_REF` (어댑터 호출 0)
  - 스냅샷이 아직 없으면 → `ERR_NO_SNAPSHOT`
- **동사 허용 검사**: `click`은 노드 `actions`에 `click`이 있어야, `fill`은 `fill`이 있어야 한다. 아니면 `ERR_ACTION_NOT_ALLOWED`(어댑터 호출 0).
- **`fill` 인자 규칙**: `value`와 `vault` 중 **정확히 하나**. 둘 다/둘 다 아님 → `ERR_ARGS`. `value`는 ≤ 8192 B.
  민감 노드에 평문 `value` → `ERR_SECRET_FORBIDDEN`. `vault` 핸들은 `^[A-Za-z0-9._:-]{1,64}$`.
- **`open` URL 규칙**: 스킴 필수. `http:`/`https:` 외 전부 `ERR_URL_SCHEME` (`javascript:`, `file:`, `data:`, `vbscript:`, `about:`, `blob:`, `chrome:`, `ftp:`, `mailto:`, 스킴 없는 상대/프로토콜 상대 URL 포함).
  `user:pass@` 자격증명은 `ERR_URL_CREDENTIALS`. 제어문자·빈 값은 `ERR_ARGS`, 4096 B 초과는 `ERR_LIMIT`.
  URL 검증은 게이트·어댑터보다 먼저 끝나므로 위험 스킴은 **게이트에도 어댑터에도 도달하지 않는다**.

### 4.2 오류 코드

| 코드 | 의미 |
| --- | --- |
| `ERR_PARSE` | JSON 파싱 실패 |
| `ERR_FRAME` | 봉투 모양 오류(비객체, `id`, `v`, `cap`/`op` 타입, `args` 비객체) |
| `ERR_VERSION` | 지원하지 않는 프로토콜 버전 (`supported_versions:[1]`) |
| `ERR_UNSUPPORTED_CAP` | 모르는 `cap`(`scope:"cap"`) 또는 모르는 `op`(`scope:"op"`) |
| `ERR_ARGS` | 동사 인자 오류(누락·타입·둘 다/둘 다 아님·잘못된 정규식 등) |
| `ERR_URL_SCHEME` | `http:`/`https:` 외 스킴, 스킴 누락 |
| `ERR_URL_CREDENTIALS` | URL에 `user:pass@` 자격증명 포함 |
| `ERR_NO_SNAPSHOT` | 스냅샷 전 `find`/`click`/`fill` |
| `ERR_UNKNOWN_REF` | 형식 오류 또는 현재 세대에 없는 ref |
| `ERR_STALE_REF` | 이전 스냅샷의 ref |
| `ERR_ACTION_NOT_ALLOWED` | 노드 `actions`에 없는 동사 |
| `ERR_SECRET_FORBIDDEN` | 민감 필드에 평문 값 |
| `ERR_VAULT_UNAVAILABLE` | vault 핸들 미존재·제공자 없음·해석 실패 |
| `ERR_GATE_DENIED` | 게이트 거부(게이트가 준 `ERR_*` 코드가 있으면 그 코드를 전달) |
| `ERR_ADAPTER` | 어댑터 계약 위반·미구현·실행 오류(메시지 은닉) |
| `ERR_LIMIT` | 길이/노드 상한 초과 |
| `ERR_INTERNAL` | 예기치 못한 내부 오류 |

---

## 5. 하네스 · 보안 경계

### 5.1 게이트 선판정 (default DENY, fail-closed)

모든 동사는 어댑터를 부르기 **전에** 주입된 `gate(payload)`를 거친다.

```js
gate({ op, cap, ... }) → true | { allow: true } | { allow: false, code?: "ERR_*", message? }
```

- `gate`가 없으면 전부 `ERR_GATE_DENIED`(기본 DENY). `gate`가 던져도 `ERR_GATE_DENIED`(fail-closed).
- 거부 시 그 프레임의 **어댑터 호출은 0**(open/click/fill/snapshot 어느 것도 실행되지 않는다). 세대도 오르지 않는다.
- 게이트에 넘기는 payload는 동사별로 다르며, **비밀값·평문 값은 절대 들어가지 않는다**.
  - `open`: `{op, cap, url, target(origin), args:{url}}`
  - `state`: `{op, cap, args:{}}`
  - `find`: `{op, cap, args:{role,name,text,regex,limit}}`
  - `click`: `{op, cap, ref, node(정규 노드 5필드), args:{ref}}`
  - `fill`: `{op, cap, ref, node, vault(핸들 또는 null), value_bytes(평문이면 바이트 수, vault면 null), args:{ref, vault? | value_bytes}}`
- 게이트가 `{allow:false, code:"ERR_APPROVAL_REQUIRED"}`처럼 `ERR_*` 코드를 주면 응답·감사에 그 코드를 그대로 쓴다(예: 승인 대기).

### 5.2 vault 주입 · 비밀값 0 B

- 민감 노드(`state.sensitive`)의 `fill`은 **`vault` 핸들만** 받는다. 평문 `value`는 `ERR_SECRET_FORBIDDEN`.
- 금고에서 푼 값은 이후 모든 스냅샷에서 마스킹한 뒤 저장한다(일반 필드에 남거나 잘려 남아도 응답·`find`에 나오지 않는다).
- `open`/`click`/`fill`은 어댑터를 부르기 전에 현재 ref를 버린다. 재스냅샷이 실패하면 스냅샷 없음(`ERR_NO_SNAPSHOT`)이고 같은 ref로 다시 동작하지 않는다.
- 결과의 `url`은 쿼리·프래그먼트·사용자 정보를 뺀 주소다.
- `createWkwebHost({..., vault})`의 `vault`는 함수 `(handle) => value`(동기/비동기), `{get/resolve}` 객체, `Map`, 일반 객체 중 하나.
  핸들은 `Object.prototype.hasOwnProperty`/`Map.has`로만 조회해 프로토타입 오염을 막는다.
- 해석된 비밀값은 **`adapter.fill(node, secret)` 호출 직전에만** 존재한다. 핸들 이름도 감사 로그에 남기지 않는다.
- 응답 `result`, 오류 `err`, 감사 항목 어디에도 비밀값·평문 `fill` 값·URL 쿼리 문자열이 없다(계약 테스트 F2·F6·H2, `0 B`).
- 어댑터 예외 메시지도 전달하지 않는다(`adapter_error`로 은닉).

### 5.3 단일 감사 JSONL

프레임 하나당 정확히 **1줄**. 필드 순서 고정:

`seq, ts, session, v, id, op, decision, err, ref, arg_keys, value_bytes, secret, target, bytes, ms`

| 필드 | 내용 |
| --- | --- |
| `seq` | 1..N 연속 단조 |
| `ts` | ISO 시각 |
| `session` | 호스트 옵션 `session` (기본 `"wkweb"`) |
| `v`, `id`, `op` | 프레임 메타(읽을 수 없으면 null) |
| `decision` | `"allow"` \| `"deny"` |
| `err` | 오류 코드 또는 null |
| `ref` | click/fill의 ref(복사 전 원래 값) 또는 null |
| `arg_keys` | `args`의 키 이름만 정렬한 배열(값 없음) |
| `value_bytes` | fill 값의 바이트 수(내용 없음) |
| `secret` | vault 사용 여부(boolean) |
| `target` | open의 URL **origin**만 (경로·쿼리 없음) |
| `bytes` | 성공 결과 JSON 바이트 수 |
| `ms` | 처리 시간(ms) |

`audit` 옵션은 함수 `(entry) => void`, 배열, `{write(entry)}`, `{log(entry)}` 중 하나를 받는다. 어느 형태든 기록 지점은 한 곳이다.

### 5.4 사람 탭 vs AI 탭 · 포커스 탈취 0 (어댑터 의무)

- 어댑터는 **전용 AI 탭**(오프스크린 WebView / 헤드리스 CDP 타깃 / 별도 가상 디스플레이)만 다룬다. 사람이 보고 있는 탭·활성 창을 조작하지 않는다.
- `click`/`fill`/`open`은 포커스 전환이나 탭 활성화를 일으키지 않는다(포그라운드 호출·`bringToFront` 없음).
- 호스트는 `stealsFocus: true` 또는 `tabIsolation: "shared"`를 선언한 어댑터를 거부한다(§3).
- 민감 필드가 화면에 있는 상태의 스크린샷은 이 프로토 범위 밖이지만, 정규 노드·`find`·감사 어디에도 민감 값이 새지 않는다(§5.2).

---

## 6. 앱봇 코어 통합 로드맵

| 단계 | 내용 | 경계 |
| --- | --- | --- |
| **1단계 — 프로토 (이 PR)** | `experiments/wkweb/` 순수 추가: 사양 + `wkweb.mjs` 레퍼런스 + 계약 테스트 54건. 가짜 어댑터(CDP AX 모양 / Android 모양)로 등가성·5동사·게이트·stale ref·비밀값 마스킹·위험 스킴을 검증 | 앱 동작 변경 0, 앱 런타임 배선 0, 외부 의존 0 |
| **2단계 — `McpServer` / 하네스 연결** | `McpServer`에 `web_open` · `web_state` · `web_find` · `web_click` · `web_fill`(또는 `a11y_*` 공통 이름) 도구 등록 → 같은 `createWkwebHost` 인스턴스에 위임. 웹 어댑터는 기존 인앱 오프스크린 WebView의 CDP `Accessibility.getFullAXTree`(부재 시 DOM 폴백 → `kind:"canonical"`), 앱 어댑터는 기존 `a11y_snapshot`의 `AccessibilityNodeInfo` 트리를 그대로 투영. `gate`는 `McpActionGate`(on-load/intent lock·승인 게이트), `audit`는 단일 세션 로그(`AppBotShell`)에 연결, `vault`는 앱 금고 핸들 해석기 | 모든 `open`/`click`/`fill`이 기존 하네스 게이트·승인·단일 감사 로그를 **그대로** 경유(#1556과 같은 경계). 사람 탭과 분리된 AI 전용 WebView/타깃만 사용. 민감 필드는 `browser_need_human` 또는 `vault` 핸들 경로만 |
| **3단계 — `exec wkweb` / `exec web` 직통** | `$HOME/bin/wkweb.{wasm,js,mjs}`(+ `web` 별칭)를 `exec wkweb` / `exec web`으로 실행. stdin으로 `wk_host/1` JSONL 프레임을 받고 stdout으로 응답 한 줄을 내는 직통 경계. 패키지 설치·교체·롤백은 `wkpkg`, 호스트 브리지는 `wk_host/1`(#1551)의 `hello`/`negotiate`·단일 감사 규약을 재사용 | 앱 APK 재설치 0 (`wkpkg`로 파일 교체). `exec` 경로도 `ExecTool`·하네스 게이트를 경유. `cap:"wkweb"`/`"web"` 은 같은 프레임 계약 유지 |

- 2단계에서도 호출자(에이전트)는 웹인지 앱인지 모른다: 도구 이름·5동사·정규 노드가 하나다.
- 3단계의 `exec web`은 별도 구현이 아니라 `wkweb` 바이너리/스크립트의 **별칭 이름**이다.

---

## 7. 검증 · 한계

- 계약 테스트: `node experiments/wkweb/test_wkweb.mjs` → Node **v24.24.0**, **54 테스트 / 425 체크 PASS**.
- 비밀값은 `node:crypto` `randomBytes`로 실행 시 생성한다(파일 내 비밀 리터럴 0).
- `public-safety-scan.sh experiments/wkweb` → `PUBLIC-SAFETY HITS 0`.
- `private-name-check.py` → `hits=0`.
- **한계(정직한 범위)**:
  - 레퍼런스 프로토다. 실제 Chrome CDP·실제 Android 기기·에뮬레이터에 붙이지 않았고, 테스트의 어댑터는 CDP `AXNode` / `AccessibilityNodeInfo` **모양의 가짜(page) 객체**다.
  - 동사는 5개(`open/find/click/fill/state`)뿐이다. 스크롤·키 입력(`press`)·탭 전환·다이얼로그 처리·대기는 아직 없다.
  - `find`는 현재 스냅샷만 검색한다(자동 새로고침 없음). 스냅샷 세대는 `open`/`state`/`click`/`fill`마다 올라가고 이전 ref는 전부 무효가 된다.
  - `snapshot` 노드 수 상한은 기본 500(`maxNodes`), URL 4096 B, `value` 8192 B.
  - 트리 깊이·총량 제한은 별도로 두지 않았고, 순환 참조는 visited 집합으로 멈춘다.
  - CDP의 비밀번호 값은 실제 AX 트리에서 이미 `•••`로 마스킹되어 오는 경우가 있다. 이 프로토는 노드 메타(`inputType:"password"` 등)로 민감 여부를 판별해 한 번 더 `[REDACTED]`로 고정한다.
  - 다중 탭·다중 프레임·iframe 경계는 어댑터 몫이며 이 레퍼런스는 단일 트리만 다룬다.
