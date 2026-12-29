# 선언형 UI 슬롯 `ui.render/v1` — 스키마·검증기·미리보기 프로토

**APK Kotlin 고정 + 게스트 JSON 교체로 재설치 0.**

지금 `속삭속기` 문구 · 상태 배지 · 버튼을 바꾸려면 Kotlin(`strings.xml`, `DictationStatusBadge.kt`)을
고치고 APK를 다시 설치해야 한다. 이 프로토는 호스트 렌더러를 **1번 고정**하고,
게스트가 내보내는 **`ui.render/v1` JSON 문서만 교체**해서 화면 문구 · 배지 · 카드 · 버튼을
바꿀 수 있게 한다. 이 PR은 **실험 폴더 순수 추가**(앱 동작 변경 0, 앱 런타임 배선 0)이며
스키마 · 검증기 · 미리보기 렌더러 · 슬롯 단위 패치 · 계약 테스트만 담는다.

## 파일

| 파일 | 내용 |
|---|---|
| `SCHEMA.md` | `ui.render/v1` 정식 스키마 — 슬롯 4종, 길이/색상/토큰 상한, 오류 코드, 패치 프로토콜, 버전 규칙 |
| `ui_slot.mjs` | 외부 의존 **0**, Node 24 ES 모듈: `validateSlot`, `renderAnsi`, `renderText`, `applyPatch` + 상수 `SLOT_TYPES`/`TONES`/`ACTIONS`/`LIMITS` |
| `samples/wkhush_home.json` | 실제 `속삭속기` 홈 선언형 샘플 (`chat_hint` + `DictationStatusBadge` 형식 배지 + 최근 확정 카드 + 버튼 3개) |
| `test_ui_slot.mjs` | 계약 테스트 **59개 / 단언 274개** (4종 렌더, 모르는 필드 무시, 주입 거부, allowlist, 부분 패치, 샘플 통과, 레드팀 회귀 6건) |
| `README.md` | 이 문서 — 재설치 0 요약 + Compose / WebView 매핑 표 |

## 검증

```sh
node test_ui_slot.mjs
# {"node":"v24.24.0","tests":59,"passed":59,"failed":0,"checks":274,"checksPassed":274}
# UI-SLOT CONTRACT TESTS: 59/59 PASS (assertions 274/274)
```

Node **v24.24.0** 기준, 외부 패키지 0. 샘플 `samples/wkhush_home.json`은
`{slots:6, chars:98, tokens:31, bytes:1022}`로 모든 예산 안에 들어온다.

### 미리보기 (`samples/wkhush_home.json`, `renderAnsi(doc, {color:false})`)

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

`renderText(doc)`는 같은 내용을 ANSI 없이 접근성/로그 폴백으로 낸다:

```
속삭속기 · wkhush_home (rev 7)
힌트: 보낼 말을 입력하세요 (속삭임도 돼요 🤫)
배지: 트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s
카드 · 최근 확정 문장: 확정된 문장이 여기에 표시돼요
버튼: 보내기 [wkhush.send]
버튼: 중지 [wkhush.stop]
버튼: 속삭속기 기록 보기 [wkhush.records]
```

## 어떻게 "재설치 0"이 되는가

```
[APK 호스트 — 1번 고정]                     [게스트 — 재설치 0로 교체]
ui.render/v1 렌더러(Compose/WebView)  ◀──  wkhush_home.json  (문구·배지·버튼)
   │  slot.type → 고정 컴포넌트 매핑
   │  slot.id   → key(id) / data-wk-slot
   │  action    → allowlist 검증 후 호스트 디스패치
   └─ applyPatch(prev, patch) : 바뀐 슬롯 ID만 교체 (전체 재빌드 0)
```

* **고정 호스트**: 슬롯 4종(`hint`, `badge_row`, `card`, `action_button`)의 렌더러와
  action allowlist. APK에 1번만 들어간다.
* **교체되는 것**: JSON 문서 전체 또는 `revision`이 증가한 슬롯 패치.
  문구 하나, 배지 숫자, 버튼 라벨/활성 상태는 JSON만 바꿔 반영된다.
* **APK가 다시 필요한 경우**: 새 슬롯 **타입**이나 새 **action ID**가 필요할 때뿐
  (스키마 원칙: 모르는 필드는 무시, 모르는 타입/action은 거부).
* **안전 경계**: 렌더러는 `validateSlot()`을 통과한 정규화 문서만 그린다.
  HTML/스크립트/제어문자/bidi/위험 URL은 **거부**, 색은 5개 `tone` 토큰만,
  action은 allowlist만, 크기는 문자·토큰·바이트 예산으로 제한.

## Compose / WebView 매핑 표

| `ui.render/v1` | Compose (고정 렌더러) | WebView (고정 렌더러) | 기존 근거 |
|---|---|---|---|
| `hint` | `Text` 또는 `OutlinedTextField(placeholder = { Text(slot.text) })` — 기존 `AppChatPanel.kt`의 `chat_hint` 자리 | `<input placeholder>` / `<p class="wk-hint">`에 **`textContent`** | `strings.xml` `chat_hint` |
| `badge_row` | `Row { badges.forEach { AssistChip/Text(it.text) } }` 또는 한 줄 `Text` — 기존 `DictationStatusBadge.line()`와 같은 문자열 | `<div class="wk-badges"><span class="wk-badge wk-tone-…">` **`textContent`** | `DictationStatusBadge.kt` 문구 |
| `card` | `Card { Column { Text(title); Text(body); Text(footer) } }` — 기존 `HomeDictationCardFrame` 구조 | `<section class="wk-card"><h3><p><footer>` **`textContent`** | `HomeDictationCard.kt`, `dictation_home_*` |
| `action_button` | `Button(onClick = { host.dispatch(slot.action) }, enabled = slot.enabled) { Text(slot.label) }` — 기존 `chat_send` 버튼 자리 | `<button data-wk-action="…">` (`textContent` = label) → 클릭 시 `postMessage({action})` → `host.dispatch` | `AppChatPanel.kt` `chat_send` |
| 슬롯 `id` | `Modifier.testTag(slot.id)` + `key(slot.id)` (바뀐 슬롯만 재컴포즈) | `data-wk-slot="…"` (해당 노드만 갱신) | `applyPatch` 참조 보존 |
| `tone` | `MaterialTheme.colorScheme` 5개 의미 토큰 매핑 | CSS 클래스 5개(`wk-tone-neutral` … `wk-tone-danger`) | 색 상한 |
| 패치 | `applyPatch(prev, patch)` → `changed` ID만 상태 교체 | `querySelector('[data-wk-slot="…"]')`로 `textContent`/속성만 교체 | 전체 재빌드 0 |
| 모르는 필드 | 무시(경고 `unknown_field`) | 무시 | 상위 호환 |
| allowlist 밖 `action` | 거부(`unknown_action`) 또는 `noop`+비활성 클램프 | 거부 / 클램프 | 기본 DENY |
| `action.disabled` | `enabled = false` + `(사용 안 함)` 표시 | `<button disabled>` | `enabled` |

## 안전 모델 (무엇을 절대 하지 않는가)

* **렌더링은 텍스트 전용**: HTML 문자열을 `innerHTML`로 넣지 않는다. Compose는 `Text`,
  WebView는 `textContent`만 사용한다(마크업 조립 자체가 없다).
* **검증 실패 시 그리지 않는다**: `renderAnsi`/`renderText`는 `ui_slot_invalid` 예외,
  호스트 렌더러는 `validateSlot().ok === false`면 이전 문서를 유지한다.
* **주입 거부**: `<` `>` `html_char`, `javascript:`/`data:text/html`/`on…=` `dangerous_text`
  (비가시·공백/개행 정규화 변형까지 검사), 제어문자 `control_char`, bidi/제로폭/비가시
  `bidi_char`(U+200B..U+200D·U+2060·U+00AD·U+061C 포함), 외로운 서로게이트 `lone_surrogate`,
  원시 색 `bad_color`, allowlist 밖 `unknown_action`, 모르는 슬롯 타입 `unknown_type`.
* **크기 예산**: 슬롯 64 · 버튼 8 · 배지 8 · 문자 1,024 · 토큰 256 · JSON 8,192 B · 모르는 필드 32개(`MAX_UNKNOWN_KEYS`).
* **패치 안전**: `revision` 단조 증가(`stale_revision`), `screen` 일치, 원자적 적용,
  `type`/`id` 변경 금지, 결과 재검증.

## 범위와 한계

* 이 PR은 **런타임 미배선**: 앱 Kotlin은 아직 `ui.render/v1`을 읽지 않는다(기존 앱 동작 변경 0).
  CLI/터미널 미리보기(`renderAnsi`)와 접근성/로그 폴백(`renderText`)만 제공한다.
* 레이아웃 자유 배치 · 이미지/아이콘/폰트 · 애니메이션 · 색 팔레트 확장은 v1 범위 밖(의도적).
  v1은 "문구·배지·카드·버튼 교체"에만 쓴다.
* `applyPatch`는 슬롯 배열 순서를 ID로 찾는다(텍스트 diff 없음).
* 앱 배선(다음 단계): ① Kotlin `UiSlotHost`(고정 렌더러 + `key(id)` 재컴포즈) ② `ui.render` JSON을
  내는 소스(예: `wkhush` 홈의 상태 배지·문구) ③ `action` → 기존 호스트 디스패치(감사 로그).
