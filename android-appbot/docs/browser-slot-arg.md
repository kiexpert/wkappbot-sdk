# 브라우저 도구 `slot` 인자 계약 (`browser_*` 선택 인자)

`browser_open`·`browser_snapshot`·`browser_eval`·`browser_screenshot`·`browser_find`·`browser_act`·
`browser_fill_form`·`browser_type`·`browser_click`·`browser_need_human` 열 도구가 모두 선택 인자
`slot`(정수 1..9, 생략 시 1)을 받습니다. 코드: `BrowserSlotArgs.kt`(순수 규칙), `BrowserTools.kt`
(스키마·분기), `BrowserController.kt`(`slotOpen`, `openSlot`, `guardedScreenshot`, `needHuman`).

## 슬롯

| slot | 대상 |
| --- | --- |
| 생략 또는 1 | SDK 탭 (기존과 완전히 동일한 경로) |
| 2..9 | `cdp open --tab N`이 쓰는 번호 탭 (`BrowserController.extra[N]`) |

- `slot`은 JSON 정수 1..9만 받습니다. 문자열 `"2"`, 소수 `2.0`, 0, 10 이상은
  `slot must be an integer from 1 to 9`로 거절합니다.
- 스키마에는 `type: integer, minimum: 1, maximum: 9`로 드러나며 `required`가 아닙니다(생략 = 1).

## 동작

- **slot 1 (생략 포함)**: 기존 코드 경로 그대로입니다. `browser_open`은 `BrowserController.open()`,
  나머지 도구는 예전 슬롯 1 호출과 동일합니다.
- **slot 2..9**: 그 번호 탭의 WebView만 대상으로 실행합니다. 모든 도구가 `eval`·`waitIdle`·`navSeq`·
  `afterAction`·`guardedScreenshot`·`needHuman`에 같은 slot을 넘깁니다.
  - 탭이 없거나 닫혔거나 페이지 프로세스가 죽었으면 `browser_open`을 뺀 모든 도구가
    `{"ok":false,"error":"slot_not_open: no browser tab in slot N (open it with browser_open {\"url\": ..., \"slot\": N})","code":"slot_not_open"}`
    로 거절합니다. **slot 1로 조용히 대체하지 않습니다.**
  - `browser_open {"url": ..., "slot": N}`은 그 번호 탭을 엽니다(`cdp open --tab N`과 같은 `openCdp` 경로,
    결과에 `tabId: "web-N"`, `slot`, `created`, `mode`). 이미 있으면 그 탭을 재사용합니다. 사용자가 그 탭을
    조작/열람 중이면 `BrowserTabSlots.refusal`로 거절합니다. URL 규칙은 `cdp open`과 같습니다
    (`BrowserOpenRoute.checkedUrl`: http(s) 또는 `data:text/html`, 공백·제어문자·자격증명 불가).
  - `mode` 옵션(`"desktop"`/`"mobile"`)은 탭 번호와 무관하게 같은 규칙으로 전달됩니다. `browser_open
    {"url": ..., "slot": 2, "mode": "mobile"}`은 그 번호 탭에 적용되고, 잘못된 `mode`는 슬롯 1처럼
    `mode must be desktop or mobile`로 거절되며, 생략하면 그 탭의 현재 모드를 유지합니다.
  - http→https 업그레이드 결과: `browser_open`은 탭 번호와 상관없이 **`upgradedFrom`**(요청한 URL)으로
    답합니다. `cdp open`/`openCdp`의 `upgradedTo`와 같은 업그레이드를 `browser_open` 쪽 이름으로 옯긴
    것입니다(`BrowserSlotArgs.upgradedFrom`).
  - `browser_need_human` slot 2..9: 그 탭의 소유권을 사용자에게 넘기고(`takeOver`), 홈 탭 스트립에 그 번호
    탭을 요청(`openSlotRequest`)한 뒤 `MainActivity`를 앞으로 가져옵니다(인텐트 extra `browser_slot`;
    `CONSENT`/`PLAY_DISCLOSURE` 화면은 건너뛰지 않음). 사용자가 탭을 한 번 더 누르면(`resumeExtraTab`)
    앱봇에게 돌아옵니다.
- 결과의 `ok`/`result`/`error` 형식과 `destructiveHint` 분류(읽기 3종 제외)는 변하지 않습니다.

## 보안 불변

- `FLAG_SECURE`(브라우저 화면 캡처 차단), 비밀번호/일회용코드/카드 마스킹(`SensitivePage`·스냅샷),
  `allowFileAccess=false`·`allowContentAccess=false`, cleartext 금지(`network_security_config`),
  `browser_lens`: 그대로입니다.
- 스크린샷 거절 프로브(`SensitivePage.PROBE`)와 캡처는 **그 slot의 페이지**에서 실행합니다.
- 슬롯마다 별도 WebView(별도 JS 컨텍스트)와 별도 소유권(`BrowserOwnership`)을 쓰고, 스냅샷 ref·delta·
  페이지 상태는 그 슬롯 안에만 있습니다. 명령은 지정한 슬롯의 WebView 하나에만 내려가며 다른 슬롯의
  페이지·상태·답을 건드리지 않습니다. 쿠키·로그인 저장소는 기존과 같이 앱 WebView 프로필 하나를
  공유합니다(로그인 유지).
