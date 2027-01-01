# 홈 최근 사용 피드 (`HomeActivityCards`) 계약

앱봇 홈 화면의 "최근 사용" 피드가 무엇을 보여 주고, 무엇을 절대 보여 주지 않으며,
어떻게 갱신·정렬·그룹핑되는지의 계약입니다. 코드: `ActivityCardCore.kt`(순수 규칙),
`ActivityRecorder.kt`(프로세스 메모리 기록), `ui/HomeActivityCards.kt`(세로 피드 + 제스처),
`ui/HomeActivityFullscreen.kt`(전체화면 슬롯 브라우저 · 세션 개입 + 알림 전송),
`ActivityNotice.kt`(소유자 알림 전송 규칙), `ui/HomeScreen.kt`(홈 `LazyColumn` 안에서
`homeActivityCards(activity)`로 제목·빈 안내·카드 항목을 직접 emit), `BrowserController.kt`
(`activitySlots`, `markSlotUsed`, `requestOpenSlot`), `McpDispatcher.kt`(기록 호출 지점).

## 세로 실시간 피드

- 카드들은 중첩 `LazyRow`가 아니라 **홈 `LazyColumn`의 항목들**입니다: 제목(`home_activity_title`),
  빈 안내(`home_activity_empty`), 그리고 카드마다 항목 하나(`key = card.key`, `Modifier.animateItem()`).
  받아쓰기 박스처럼 한 세로 리스트에서 최신 활동이 **위쪽**이고, 새 활동이 생기면 Compose의 항목
  이동 애니메이션으로 부드럽게 재정렬됩니다.
- 정렬 기준은 `lastUsedAt` 내림차순, 동률은 안정 키 오름차순입니다. 키 순서가 바뀔 때만
  `OrderGate`가 300 ms 동안 새 순서가 안정되기를 기다렸다가 적용하고, 상태·배지 문구만 바뀔 때는
  즉시 반영합니다(재정렬 모션 없음).
- 스냅샷은 홈 화면이 `STARTED` 이상일 때만 500 ms 주기로 돕니다(`produceState` +
  `repeatOnLifecycle(Lifecycle.State.STARTED)`). 앱이 뒤로 가거나 화면이 꺼지면 루프가 멈추고,
  돌아오면 즉시 한 번 새로 찍습니다. 첫 값은 `remember { activityCardsNow() }`로 한 번만 계산합니다.

## 카드 3종과 안정 키

| 종류 | 키 | 제목 | 상태 · 상세 | 누를 수 있나 |
| --- | --- | --- | --- | --- |
| 웹탭 (`SLOT`) | `tab:<1..9>` | `브라우저 <slot> · <호스트>` | 상태(`로딩 중` / `로그인 필요` / `완료` / `실패` / `사용자 조작 중`) | 한 번 탭=고정, 더블탭=전체화면 브라우저 |
| 기능 (`FEATURE`) | `feature:<family>` | 속삭속기·브라우저·브라우저 렌즈·wkhippo·wkadb·화면 조작·GitHub | `완료` / `오류` / `실행 중` · `기능` | 한 번 탭=고정 (더블탭 동작 없음) |
| AI 세션 (`AI_SESSION`) | `session:<pairing scope>:<client>:<id>` | `<클라이언트 표시 이름> · <id 끝 4자>` | 상태(`대기` / `실행 중` / `방금 사용` / `유휴`) · `도구 N회 · 최근 <도구>` | 한 번 탭=고정, 더블탭=세션 개입 화면 |

- 웹탭 활동 시각은 `BrowserController.slotUsedAtMs`로, 탭 열기·선택·탭 스트립 클릭뿐 아니라
  **`browser_*` 도구 호출이 그 슬롯에서 성공할 때도** 갱신됩니다(`BrowserTools.call` →
  `markSlotUsed(slot)`). 슬롯 1은 SDK 탭, 2..9는 번호 탭이고 `#1790`의 슬롯 라우팅은 그대로입니다.
- 세션은 **인증된 pairing scope + `client` + 앱 세션 id**로 뭉칩니다. pairing scope는 인증된
  pairing의 안정 ID(명명 토큰 또는 OAuth pairing, 토큰 로테이션에도 유지)를 **전체 SHA-256 hex**
  (`p`+64자리, 단축 절단 없음)로 해시한 값이고, pairing이 없으면 이 자격증명의 일방향 owner
  key(`u`+`SessionLog.ownerKey`)를 씁니다. scope·client 슬러그·세션 id 같은 **내부 식별자는
  표시용 `sanitize`(40자 제한)를 거치지 않고 통째로 보관**하며, 카드 키의 각 부분은 충돌 없는
  퍼센트 인코딩(`[A-Za-z0-9._-]` 외의 UTF-8 바이트 → `%XX`, `%` 자체도 인코딩, 절단 없음)으로
  만듭니다 — 서로 다른 특수문자가 같은 `_`로 뭉개지거나 65자 scope가 40자에서 잘리지 않습니다.
  라벨은 종전대로 표시용 `sanitize`를 거친 한 줄만 씁니다. 세션 id는 AI 앱이
  보내는 자기 세션 id(`claudeSessionId`, initialize의 `clientInfo._meta` 또는 tool call의
  `params._meta`)가 있으면 그것을, 없으면 해시된 MCP 세션 번호(`LocalAiTools.journalId`)를 씁니다.
  - **다른 pairing**이 같은 `client`·session id 문자열을 선언해도 `scope`가 달라 두 카드로 분리되고,
    서로의 알림 주소를 섞지 않습니다.
  - 같은 pairing 안에서 같은 대화가 MCP 재연결로 새 세션 번호를 받아도 한 카드로 이어지고,
    도구 수·최근 호출·시각만 갱신됩니다. 다른 클라이언트의 같은 id는 다른 카드입니다.
  - `McpSessionRecorder`는 tool call의 `_meta.claudeSessionId`도 그 세션 번호에 기억합니다
    (`ClientRegistry.rememberSessionClient`), 그래서 initialize에 안 실려 와도 뭉칩니다.
  - **고아·빈 세션은 카드가 아닙니다**: initialize만 받고 도구를 한 번도 부르지 않은 연결은
    라벨·알림 주소만 기억하고 카드로 내지 않으며, `ORPHAN_MS`(10분) 뒤 기록에서도 지웁니다.
    첫 도구 호출이 시작되는 순간(진행 중)부터 카드가 보입니다.
  - 표시 이름 사슬은 종전과 같습니다: `clientInfo.name` → 없으면 토큰 이름. 카드에는 합쳐진
    좌석의 최근 호출 요약(도구 가족 라벨 또는 안전한 도구 이름)·도구 수·시각만 갱신됩니다.
- 카드는 최대 12장이고, 24시간 넘게 안 쓴 좌석은 내려갑니다. 기능 좌석 16개·세션 좌석 64개 상한이며
  좌석이 넘치면 initialize만 한 빈 좌석 → 유휴 좌석 → 가장 오래된 좌석 순으로 내보내고 진행 중인
  호출이 있는 좌석은 뒤로 미룹니다.

## 제스처: 한 번 탭=맨 위 고정, 더블탭=전체화면 개입

순수 상태 기계 `ActivityCardCore.CardInteraction`(5초 `PIN_MS`, 단조 `now` ms)이 규칙을 갖고
UI는 그 결과만 그립니다.

- **한 번 탭(단일 탭)**: 그 카드를 **맨 위에 고정(pin)** 하고 5초 동안 다른 카드의 새 활동으로
  밀려 내려가지 않습니다. 고정된 카드는 강조 색과 `고정` 표시로 보입니다.
  - 같은 카드를 다시 탭하거나, 다른 카드를 탭하거나, 5초가 지나면 해제됩니다(다른 카드를 탭하면
    그 카드로 고정이 옮겨 가고 5초가 새로 시작).
  - 고정된 카드가 사라지면(탭 닫힘, 세션 만료) 그 자리에서 자동 해제됩니다.
  - 고정 중에도 나머지 카드들의 상대 순서는 최신 활동순 그대로 유지됩니다.
- **더블탭**: 카드의 **전체화면 편집/개입 모드**로 들어갑니다. 더블탭은 고정하지 않습니다.
  - 웹탭 카드: 그 `slot`의 WebView를 화면 가득 마운트한 전체화면 브라우저(`FullscreenSlotScreen`,
    기존 `SdkPage` 재사용). 왼쪽 위 `나가기` 버튼·뒤로 가기로 홈에 돌아오고, 페이지 직접
    터치는 종전처럼 사용자 조작 인수(`takeOver`/`takeExtraTab`)로 이어집니다. 그 사이 탭이 닫혔으면
    다른 슬롯으로 대체하지 않고 바로 홈으로 돌아옵니다.
  - AI 세션 카드: **세션 개입 화면**(`ActivityInterventionScreen`): 클라이언트 제목·상태·도구 수·
    시각, 최근 호출 요약(최대 5건: 도구 라벨·완료/오류·시각 — 인자·결과 본문은 없음), 그리고
    **하단에 알림 전송 입력박스와 전송 버튼**이 있습니다.
  - 기능 카드는 전체화면 대상이 없습니다(`fullscreenTarget` = null).
- **알림 전송**(세션 개입 하단): 기존 `AiMailbox.send` 경로를 **기기 소유자(sender null)**로 그
  세션 좌석에만 보냅니다. 대상은 `ActivityRecorder.noticeTarget(key)`가 **전송 시점에** 돌려주는
  현재 바인딩 `Target(recipientId, owner pairing, mailbox session)`이고, 화면을 열 때 잡은 스냅샷이
  아닙니다. 전송 전에 `AiMailbox.seatOwner(address)`로 그 좌석이 **지금도 같은 owner pairing · 같은
  mailbox session**에 속하는지 확인하고, 사라진/바뀐/모호한 좌석은 `unknown_recipient`·`stale_seat`로
  거절하며 다른 좌석으로 폴백하지 않습니다.
  - **최신 연결 세대 보호**: 세대 번호는 **MCP 세션 번호 발급 수명**에 붙습니다 — `McpSessionIds.open()`이
    세션 번호를 발급할 때 단조 증가 세대를 부여하고 `generationOf(id)`로 돌려줍니다(만료·축출된
    번호는 `null`; 크기 상한으로 세대 표를 `clear()`하지 않음). 세대 번호는 저장(`keep()`)의 한 열로
    **그대로 영속화**되므로 LRU 순서만으로 재시작 후 옛 번호가 새 세대를 받아 최신 연결을 덮는 일이
    없습니다(A 발급 → B 재연결 → A 늦은 호출 → 저장/재시작 → B가 여전히 우선). 세대 열이 없는
    **레거시 저장 줄은 세대 0으로 보수적 복원**합니다(번호는 살아있지만 알림 주소 승격 없음, fail-closed). `ActivityRecorder`는 **양수인 더 새로운
    세대만** 주소를 쓰고, 알 수 없는/만료된 번호(세대 0)나 이전 세대 호출은 주소를 쓰지 못합니다.
    새 세대가 검증된 메일박스 좌석이 없으면 주소를 비웁니다(fail-closed). 오래 걸린 이전 세션의
    호출이 늦게 끝나거나 시작해도 이전(`notifyId`) 주소로 최신 재연결 주소를 덮어쓰지 않습니다
    (`finish()`는 주소를 건드리지 않음). 화면이 열린 동안 주소가 바뀌면 클릭 시점의 최신 주소로 가고
    (갱신), 최신 세대에 주소가 없으면 전송이 차단됩니다.
  - 빈 문자열·공백만 있으면 버튼이 비활성이고 `ActivityNotice.validate`도 거절합니다. 길이는
    `AiMailbox.MAX_TEXT`(1000 코드 포인트)까지 입력 단계에서 제한합니다.
  - 결과는 `ActivityNotice.statusText`로 한 줄 표시합니다: 보냄(`알림을 보냈어요 · 세션의 다음
    호출에 전달돼요`) / 실패 사유(빈 메시지, 너무 김, 이 세션은 알림을 받을 수 없음, 알림함 가득,
    서비스 꺼짐 등). 성공 시 입력창을 비웁니다.
  - 수신 세션은 다음 도구 결과의 inbox 또는 `ai_recv`로 그 알림을 받습니다(기존 경로).

## 민감 정보 0 B · 보안 경계

- 카드와 개입 화면으로 나가는 문구는 전부 `ActivityCardCore.sanitize`를 거친 한 줄(최대 40자)입니다:
  줄바꿈은 공백, 제어문자·유니코드 형식문자(zero-width/BiDi) 제거, URL userinfo·쿼리·fragment 삭제,
  `password=`/`token=`/`secret=`/`api_key=`/`sig=`/`session=` 등 값 삭제, `ghp_`·`github_pat_`·`sk-`·
  `AIza`·JWT 형태 삭제.
- `ActivityRecorder`는 프로세스 메모리에만 있고 디스크에 쓰지 않습니다. 보관하는 것은 클라이언트
  슬러그·세션 id(해시 또는 앱 세션 id)·표시 라벨·상태·도구 수·최근 호출 라벨/성공 여부/시각·소유자
  알림 주소뿐이며, 도구 인자·결과 본문·메일 본문·페이지 제목은 전달하지 않습니다. 슬롯 라벨은
  기존 `ExtraTab.label`(호스트)만 씁니다.
- 알림 전송은 기존 `AiMailbox`의 검증(빈 메시지, `REQUEST_ID`, NUL, 수신 좌석, 용량 상한)을 그대로
  거치고, 소유자 sender(null)만 씁니다. 좌석 소유 바인딩(`seatOwner`)이 현재 세션·페어링과 다르거나
  좌석이 폐기됐으면 거절하고 다른 좌석으로 폴백하지 않습니다. 새 스위치·앱 제한은 0건입니다.
- 브라우저 마스킹·`FLAG_SECURE`·`#1790` 슬롯 라우팅·`#1796` seal·`#1802` 받아쓰기 계약은 바꾸지
  않았습니다.

## 테스트로 고정한 것

- `ActivityCardCoreTest.kt` — 세션+웹탭 혼합 정렬(`lastUsedAt` DESC·키 동률), `tab:<slot>` /
  `session:<pairing scope>:<client>:<id>` 키(전체 SHA-256 scope), 같은 (scope, client, session)
  뭉침과 다른 client·다른 pairing scope 분리, 빈/고아 세션 미표시, 세대 보호(이전 호출 완료·이전
  세대 시작이 최신 주소를 못 덮음, 세대 0은 주소를 못 씀, 새 세대 주소 없음 시 비움), 동시 최초
  호출 경합 안전성(한 좌석·최신 세대 주소 유지), 전체 해시 scope·opaque 세션 id가 표시용 sanitize에
  안 잘리고 퍼센트 인코딩으로 충돌 없음,
  상한, 정제(쿼리·fragment·userinfo·password/token=·ghp_/sk-/AIza/JWT·zero-width), `featureOf`/
  `toolLabel`, 제목 꼬리·상세(`도구 N회 · 최근 …`), `OrderGate` 디바운스/깜빡임/배지 즉시 반영,
  `ActivityRecorder` 진행 카운트(실행 중 → 방금 사용 → 유휴, 동시 진행, 1회성 end, 오류, 카운트 0 하한),
  재연결 뭉침·initialize 재호출이 도구 수/시각을 건드리지 않음, 최근 호출 5건 상한, 고아 좌석 망각.
- `ActivityGestureTest.kt` — 한 번 탭 고정(최신 활동에도 안 밀림), 재탭 해제, 5초 타임아웃 해제,
  다른 카드 탭으로 고정 이동·TTL 갱신, 고정 카드 소실 시 해제, 더블탭 전체화면(고정 안 함·기능
  카드는 없음), 고정 카드가 항상 첫 카드.
- `ActivityNoticeTest.kt` — 빈/과대 메시지 거절, 정확한 세션 좌석에만 queue(다른 세션엔 안 감),
  소유자 sender(`기기 소유자`, `fromId` null), 같은 requestId 멱등·다른 텍스트 거절, 수신자 없음/모름
  실패(폴백 없음), 상태 문구.
- `HomeActivityCardsInitializeTest.kt` — 실제 `McpDispatcher` 경로: initialize만 한 연결은 카드 아님,
  첫 도구 호출이 `session:<pairing scope>:<client>:<journal>` 카드 생성, 카드의 알림 타깃으로 소유자
  알림 전송, 같은 `claudeSessionId`가 MCP 재연결을 건너 한 카드, tool call `_meta`에만 오는
  `claudeSessionId`도 뭉침, 다른 클라이언트는 별도 카드, **다른 pairing이 같은 client/sid를 선언하면
  별도 카드이며 알림 좌석이 섞이지 않음**, **만료(GC)된 옛 세션 번호의 호출은 거절되고 최신 주소를
  덮지 못함**, **세대 영속화(A→B→늦은 A→저장/재시작→B 우선)와 레거시 세대 0 보수 복원**
  (`ActivityGenerationGcTest`).
- `ui/HomeActivityCardsSourceTest.kt` — 소스 수준 고정: `LazyRow` 없음(세로 `LazyListScope` 항목 +
  `animateItem`), `combinedClickable` + `CardInteraction.onSingleTap/onDoubleTap` + `fullscreenTarget`,
  `repeatOnLifecycle(STARTED)` 안의 폴링과 `remember` 첫 스냅샷, 개입 화면의 입력박스·전송 버튼·
  `ActivityNotice.send`·빈 텍스트 비활성·상태 줄.
