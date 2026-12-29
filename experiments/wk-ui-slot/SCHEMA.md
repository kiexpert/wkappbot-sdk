# `ui.render/v1` — 선언형 UI 슬롯 스키마 (v1)

> 상태: **실험 프로토타입** — 앱 런타임은 아직 이 문서를 읽지 않는다(앱 동작 변경 0).
> 목표: 호스트 Kotlin 렌더러는 **1번 고정**하고, 게스트가 내보내는 **JSON만 교체**해
> 문구 · 상태 배지 · 카드 · 버튼을 바꾼다 → **APK 재설치 0**.

## 1. 불변 원칙 (v1)

1. **슬롯 타입은 영구히 4종 고정**: `hint`, `badge_row`, `card`, `action_button`.
   새 타입은 새 메이저(`ui.render/v2`)에서만 추가한다.
2. **임의 스크립트/HTML/URL/이미지/폰트 없음** — 슬롯은 텍스트와 5개 의미색 토큰만 갖는다.
   렌더러는 검증된 정규화 문서만 그린다(`textContent` / Compose `Text`).
3. **모르는 필드는 무시**(`unknown_field` 경고 후 정규화 문서에서 제거) — 상위 호환
   (forward-compatible). 단, 문서·패치 전체에서 모르는 필드는 **최대 32개**(`MAX_UNKNOWN_KEYS`)까지이며
   초과하면 `too_many_unknown_fields`로 거부한다. **모르는 슬롯 `type`은 거부**(`unknown_type`).
4. **색상은 `tone` 토큰 5개만**: `neutral | info | ok | warn | danger`.
   원시 hex(`#ff0000`), `rgb(...)`, `url(...)`, CSS 색 이름은 거부(`bad_color`).
5. **`action`은 호스트 allowlist만**: 모르는 action ID는 거부(`unknown_action`).
   옵션 `{ clampUnknownAction: true }`로 보내면 `noop` + `enabled:false`로 클램프하고
   경고(`unknown_action_clamped`)를 남긴다.
6. **길이·개수·토큰·바이트 상한**을 문서 전체와 필드마다 강제한다(§2, §4).
7. **패치는 슬롯 ID 단위**이고 `revision`은 단조 증가한다. 패치는 원자적이며,
   바뀌지 않은 슬롯 객체는 **참조 동일성(`===`)을 보존**한다(전체 재빌드 0).

## 2. 문서 구조 (top-level)

| 필드 | 타입 | 필수 | 제약 | 설명 |
|---|---|---|---|---|
| `schema` | string | ✅ | 정확히 `"ui.render/v1"` | 스키마 버전 |
| `screen` | string | ✅ | `^[a-z][a-z0-9_]*$`, 1..48자 | 화면 식별자 (예: `wkhush_home`) |
| `title` | string | — | 1..40 코드포인트 | 화면 제목 (예: `속삭속기`) |
| `revision` | integer | — | 0..1,000,000,000 (기본 `0`) | 문서 리비전. 패치마다 증가 |
| `slots` | array | ✅ | 0..64개 | 슬롯 목록 (`id` 중복 금지) |
| *(그 밖의 필드)* | any | — | **무시** (`unknown_field` 경고) | 상위 호환용 |

### 공통 슬롯 필드

| 필드 | 타입 | 필수 | 제약 |
|---|---|---|---|
| `id` | string | ✅ | `^[a-z][a-z0-9]*([._-][a-z0-9]+)*$`, 1..64자, 문서 내 유일 |
| `type` | string | ✅ | `hint \| badge_row \| card \| action_button` |
| *(그 밖의 필드)* | any | — | **무시** (`unknown_field` 경고) |

## 3. 슬롯 4종

### 3.1 `hint`

| 필드 | 타입 | 필수 | 제약 |
|---|---|---|---|
| `text` | string | ✅ | 1..160 코드포인트, 개행 불가 |
| `tone` | string | — | `neutral`(기본) \| `info` \| `ok` \| `warn` \| `danger` |

용도: 입력 힌트/안내 문구. 예: `chat_hint` = `"보낼 말을 입력하세요 (속삭임도 돼요 🤫)"`.

### 3.2 `badge_row`

| 필드 | 타입 | 필수 | 제약 |
|---|---|---|---|
| `badges` | array | ✅ | 1..8개 |
| `badges[i].text` | string | ✅ | 1..48 코드포인트 |
| `badges[i].tone` | string | — | `neutral`(기본) \| `info` \| `ok` \| `warn` \| `danger` |

`renderText()`는 배지를 `" · "`로 이어 붙인다. 이는 기존
`DictationStatusBadge.line()`의 한 줄 형식과 **정확히 같은 문자열**이 된다:

```
트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s
```

### 3.3 `card`

| 필드 | 타입 | 필수 | 제약 |
|---|---|---|---|
| `title` | string | — | 1..80 코드포인트, 개행 불가 |
| `body` | string | — | 1..320 코드포인트, `\n` 허용 (줄 수 `maxLines` 이하) |
| `footer` | string | — | 1..80 코드포인트, 개행 불가 |
| `tone` | string | — | `neutral`(기본) \| `info` \| `ok` \| `warn` \| `danger` |
| `maxLines` | integer | — | 1..6 (기본 4). `body` 줄 수 상한 |

`title`과 `body` 중 최소 하나는 있어야 한다(`missing_field`). `footer`만 있는 카드는 거부.

### 3.4 `action_button`

| 필드 | 타입 | 필수 | 제약 |
|---|---|---|---|
| `label` | string | ✅ | 1..24 코드포인트, 개행 불가 |
| `action` | string | ✅ | 호스트 allowlist 중 하나 (아래) |
| `enabled` | boolean | — | 기본 `true` |
| `tone` | string | — | `neutral`(기본) \| `info` \| `ok` \| `warn` \| `danger` |

**v1 action allowlist (10개)**

```
wkhush.send  wkhush.stop  wkhush.clear  wkhush.copy  wkhush.records
wkhush.keyboard  wkhush.review  nav.back  nav.home  noop
```

* `noop`은 명시적 무동작(비활성 자리표시)이다.
* allowlist 밖의 값은 기본 **거부**(`unknown_action`). `clampUnknownAction:true`면
  `noop` + `enabled:false`로 클램프하고 `unknown_action_clamped` 경고.
* 문서당 `action_button` 슬롯은 최대 **8개**.

## 4. 길이 · 예산 상한

### 텍스트 규칙 (`checkText`)

* 길이는 **유니코드 코드포인트** 기준(`🤫` 같은 이모지는 1자). UTF-16 길이 아님.
* 문자열은 **거부** 기준으로 검사한다(자동 이스케이프/치환 없음):
  * 제어문자 — U+0000..U+001F(`card.body`의 `\n` 제외), U+007F..U+009F,
    U+2028/U+2029 → `control_char`
  * 양방향/제로폭 오버라이드 — U+202A..U+202E, U+2066..U+2069, U+200E/U+200F,
    U+FEFF, **U+200B..U+200D**(ZWSP/ZWNJ/ZWJ), **U+2060**(word joiner), **U+00AD**(soft hyphen),
    **U+061C**(Arabic letter mark) → `bidi_char`. (ZWJ 합성 이모지 시퀀스는 v1에서 거부 —
    `🤫`처럼 ZWJ 없는 단일 코드포인트 이모지만 허용)
  * 외로운 UTF-16 서로게이트(단독 surrogate code unit) → `lone_surrogate`
  * HTML 꺾쇠 — `<` 또는 `>` → `html_char`
  * 위험 패턴(대소문자 무시) — `javascript:`, `vbscript:`, `data:text/html`,
    `on<name>=` 이벤트 핸들러 → `dangerous_text`. 원문뿐 아니라 **비가시 문자 제거·공백/개행 제거·
    공백 치환 정규화 변형** 모두에서 검사한다(`java\u200bscript:`, `java\nscript:`,
    `data:text/\nhtml` 같은 분열 우회 차단).
* `card.body`만 `\n`을 허용하고, 줄 수가 `maxLines`(기본 4)를 넘으면 `too_many_lines`.

### 문서 전체 예산

| 예산 | 상한 | 코드 |
|---|---|---|
| 슬롯 수 | 64 | `too_many_slots` |
| `action_button` 수 | 8 | `too_many_actions` |
| 배지/행 | 8 | `too_many` |
| 전체 표시 문자 수 | 1,024 코드포인트 | `too_many_chars` |
| 전체 공백 구분 토큰 수 | 256 | `too_many_tokens` |
| 정규화 JSON (UTF-8) | 8,192 B | `too_many_bytes` |
| 모르는 필드 수 | 32 (`MAX_UNKNOWN_KEYS`) | `too_many_unknown_fields` |

## 5. 오류 · 경고 코드

`validateSlot()` / `applyPatch()`는 `{ code, path, message }` 목록을 돌려준다.

| 코드 | 종류 | 의미 |
|---|---|---|
| `bad_type` | error | 필드 타입 불일치(문자열 자리에 숫자 등) |
| `bad_schema` | error | `schema`가 `"ui.render/v1"`이 아님 |
| `bad_screen` | error | `screen` slug 형식 위반 |
| `bad_revision` | error | `revision`이 정수 0..1e9가 아님 |
| `bad_id` | error | 슬롯 `id` 형식 위반 |
| `bad_color` | error | `tone`이 5개 토큰이 아님(hex/rgb/CSS 포함) |
| `bad_int` | error | 정수 범위 위반(`maxLines` 등) |
| `unknown_type` | error | 슬롯 `type`이 4종이 아님 |
| `unknown_action` | error | action ID가 allowlist 밖 |
| `unknown_op` | error | 패치 op가 `replace\|update\|insert\|remove` 밖 |
| `missing_field` | error | 필수 필드 누락(`card` title/body, `action` 등) |
| `too_short` / `too_long` | error | 길이 하한/상한 위반 |
| `too_many_lines` | error | `card.body` 줄 수 초과 |
| `control_char` | error | 제어문자 포함 |
| `bidi_char` | error | bidi/제로폭/비가시 문자 포함 |
| `lone_surrogate` | error | 외로운 UTF-16 서로게이트 포함 |
| `html_char` | error | `<` 또는 `>` 포함 |
| `dangerous_text` | error | 스크립트/URL/이벤트 핸들러 패턴(정규화 변형 포함) |
| `too_many_unknown_fields` | error | 모르는 필드가 32개 초과 |
| `duplicate_id` | error | 슬롯 `id` 중복 |
| `too_many` / `too_many_slots` / `too_many_actions` | error | 개수 상한 초과 |
| `too_many_chars` / `too_many_tokens` / `too_many_bytes` | error | 문서 전체 예산 초과 |
| `id_mismatch` | error | `replace`의 `slot.id`가 대상 `id`와 다름 |
| `type_change_forbidden`, `id_change_forbidden` | error | `update`로 `type`/`id` 변경 시도 |
| `missing_slot` | error | 패치 대상 `id`(또는 anchor)가 없음 |
| `screen_mismatch` | error | 패치 `screen`이 이전 문서와 다름 |
| `stale_revision` | error | 패치 `revision`이 이전 문서 이하 |
| `too_many_ops` | error | 패치 op가 32개 초과 |
| `bad_patch` | error | `after`와 `before` 동시 지정 등 |
| `invalid_prev` | error | 이전 문서가 유효하지 않음 |
| `unknown_field` | **warning** | 모르는 필드 — 무시하고 정규화에서 제거 |
| `unknown_action_clamped` | **warning** | `clampUnknownAction`으로 `noop` 클램프 |

## 6. `validateSlot(doc, options?)`

```js
import { validateSlot } from './ui_slot.mjs';

const r = validateSlot(doc);                 // 기본: 모르는 action은 거부
const c = validateSlot(doc, { clampUnknownAction: true });

// r = {
//   ok: true,
//   errors: [],
//   warnings: [{ code: 'unknown_field', path: '...', message: '...' }],
//   doc: { schema: 'ui.render/v1', screen: 'wkhush_home', title: '속삭속기',
//          revision: 7, slots: [ /* 정규화됨: 기본값 채움, 모르는 필드 제거 */ ] },
//   stats: { slots: 6, chars: 98, tokens: 31, bytes: 1022 }
// }
```

* `ok:false`이면 `doc`는 `null`이고 `errors`가 비어 있지 않다. 예외를 던지지 않는다(`null`/배열/원시값 포함).
* 정규화 결과는 기본값을 채우고(`tone:'neutral'`, `enabled:true`), 모르는 필드를 제거하며,
  키 순서를 고정한다(바이트 예산·동일성 비교가 결정적).

## 7. `applyPatch(prev, patch)`

```js
const r = applyPatch(prevDoc, {
  schema: 'ui.render/v1',
  screen: 'wkhush_home',
  revision: 8,                       // prevDoc.revision + 1 이상 (필수, 단조 증가)
  ops: [
    { op: 'replace', id: 'wkhush.badge', slot: { /* id가 같아야 함 */ } },
    { op: 'update',  id: 'wkhush.action.send', fields: { label: '멈춤', enabled: false } },
    { op: 'insert',  after: 'wkhush.hint', slot: { id: 'wkhush.extra', type: 'hint', text: '추가' } },
    { op: 'remove',  id: 'wkhush.action.stop' },
  ],
});
```

| op | 필드 | 동작 |
|---|---|---|
| `replace` | `id`, `slot` | 대상 슬롯을 통째로 교체. `slot.id === id` 필수 |
| `update` | `id`, `fields` | 대상 슬롯에 `fields`를 얕게 병합. `type`/`id` 변경 금지 |
| `insert` | `slot`, `after?` \| `before?` | 새 슬롯 삽입. `id`는 유일해야 함. anchor 없으면 맨 끝 |
| `remove` | `id` | 대상 슬롯 삭제 |

* **원자적**: op 하나라도 실패하면 `{ ok:false, doc:null, changed:[] }` — 이전 문서는 그대로.
* **슬롯 ID 단위**: 바뀌지 않은 슬롯은 호출자가 넘긴 이전 슬롯과 **같은 객체 참조**를 재사용한다.
  `changed` 배열은 바뀐 슬롯 ID만 순서대로 담는다.
* 패치 결과에도 예산 검사(`too_many_*`)를 다시 적용한다.
* 반환: `{ ok, errors, warnings, doc, changed, revision, stats }`.
* `prev`로 `validateSlot()`의 결과(`{ok, doc, ...}`)를 그대로 넘겨도 된다.

```js
// r for ok:true
// { ok: true, errors: [], warnings: [],
//   doc: { ...prev, revision: 8, slots: [...] },
//   changed: ['wkhush.badge'],
//   revision: 8,
//   stats: { slots, chars, tokens, bytes } }
```

## 8. `renderText(doc)` / `renderAnsi(doc, { color? })`

두 함수 모두 내부에서 `validateSlot()`을 다시 돌리고, 실패하면 `error.code === 'ui_slot_invalid'`인
예외(`error.errors` 포함)를 던진다. 검증되지 않은 입력 텍스트를 그대로 출력하지 않는다.

### `renderText(doc)` — 접근성/로그 폴백 (ANSI 없음)

```
속삭속기 · wkhush_home (rev 7)
힌트: 보낼 말을 입력하세요 (속삭임도 돼요 🤫)
배지: 트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s
카드 · 최근 확정 문장: 확정된 문장이 여기에 표시돼요
버튼: 보내기 [wkhush.send]
버튼: 중지 [wkhush.stop]
버튼: 속삭속기 기록 보기 [wkhush.records]
```

### `renderAnsi(doc, { color: false })` — 터미널 미리보기 (색 없이)

```
속삭속기 · wkhush_home (rev 7)
  힌트 보낼 말을 입력하세요 (속삭임도 돼요 🤫)
  ● 트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s
  ┌ 최근 확정 문장
  │ 확정된 문장이 여기에 표시돼요
  └
  [ 보내기 ] wkhush.send
  [ 중지 ] wkhush.stop
  [ 속삭속기 기록 보기 ] wkhush.records
```

기본(`color:true`)은 ANSI SGR로 `tone`을 칠한다: `neutral`=37, `info`=36, `ok`=32,
`warn`=33, `danger`=31, 힌트는 이탤릭(3), 카드 제목은 굵게(1), 경계는 흐리게(2),
비활성 버튼은 흐리게 + `(사용 안 함)`.

## 9. 재사용한 기존 문구 (재발명 0)

`android-appbot/app/src/main/res/values/strings.xml`의 실제 리소스:

| 리소스 | 값 | 슬롯 |
|---|---|---|
| `dictation_home_title` | `속삭속기` | `title` |
| `chat_hint` | `보낼 말을 입력하세요 (속삭임도 돼요 🤫)` | `hint.text` |
| `dictation_home_last_final` | `최근 확정 문장` | `card.title` |
| `dictation_home_empty` | `확정된 문장이 여기에 표시돼요` | `card.body` |
| `chat_send` | `보내기` | `action_button.label` |
| `eye_overlay_stop` | `중지` | `action_button.label` |
| `dictation_home_open` | `속삭속기 기록 보기` | `action_button.label` |

배지 문구는 `DictationStatusBadge.kt`의 `line()` 형식을 그대로 따른다:
`트랙 {tracks} · 큐 {queuedMs}ms · 드롭 {dropped} · 무음 {silentStreams} · RTF {rtf %.2f} · 교정 {correctingMs/1000 %.1f}s`.

## 10. 버전 규칙

* **추가**(optional 필드, 새 warning)는 v1 안에서 허용 — 구 호스트는 모르는 필드를 무시한다.
* **슬롯 타입 추가**, 기존 필드 의미 변경, 기본값 변경은 `ui.render/v2`에서만 한다.
* 호스트는 `schema !== 'ui.render/v1'`이면 문서를 거부한다(`bad_schema`).
