# 홈 최근 사용 카드 (`HomeActivityCards`) 계약

앱봇 홈 화면의 "최근 사용" 카드 스트립이 무엇을 보여 주고, 무엇을 절대 보여 주지 않으며,
어떻게 갱신되는지의 계약입니다. 코드: `ActivityCardCore.kt`(순수 규칙), `ActivityRecorder.kt`
(프로세스 메모리 기록), `ui/HomeActivityCards.kt`(Compose 스트립), `ui/HomeScreen.kt`(**홈 summary
바로 아래** `item(key = "home_activity_cards")`), `BrowserController.kt`(`activitySlots`,
`markSlotUsed`, `requestOpenSlot`), `McpDispatcher.kt`(기록 호출 지점).

## 카드 3종

| 종류 | 키 | 제목 | 상태 | 누를 수 있나 |
| --- | --- | --- | --- | --- |
| 브라우저 탭 (`SLOT`) | `slot:<1..9>` | `브라우저 <slot> · <호스트>` | `로딩 중` / `로그인 필요` / `완료` / `실패` / `사용자 조작 중` | **예** — 그 탭을 연다 (`requestOpenSlot`) |
| 기능 (`FEATURE`) | `feature:<family>` | 속삭속기·브라우저·브라우저 렌즈·wkhippo·wkadb·화면 조작·GitHub | `완료` / `오류`, 호출이 진행 중이면 `실행 중` | **아니오** |
| 지능 세션 (`AI_SESSION`) | `session:<journalId>` | 클라이언트 표시 이름(없으면 `세션 <끝 4자>`) | `대기` / `실행 중` / `방금 사용` / `유휴` + `도구 N회` | **아니오** |

- 브라우저 탭 카드는 `card.slot`이 1..9이고 종류가 `SLOT`일 때만 `ActivityCardCore.tapSlot(card)`가
  값을 돌려주고, 그때만 `Modifier.clickable`이 붙습니다. 기능 카드·지능 세션 카드는 `onClick`이
  `null`이라 리플도, 화면 낭독기의 버튼 역할도 없습니다(눌러도 아무 일이 없는 버튼을 만들지 않음).
- 지능 세션은 `journalId` 좌석당 카드 하나입니다(같은 좌석의 중복은 최신만 남김). 세션이 확인된(`McpSessionIds`가 검증한) `initialize`를 `McpDispatcher`가 받아들이는 순간 `ActivityRecorder.noteSession(journalId, client)`로 좌석이 생기고(`대기`, `도구 0회`, 도구를 아직 안 써도 카드가 보임), `tools/call`마다 도구 수와 시각이 갱신됩니다. 좌석 키는 `tools/call`과 같은 `LocalAiTools.journalId(session)`, 표시 이름은 같은 사슬(`clientInfo.name` → 없으면 토큰 이름)을 씁니다. 세션이 확인되지 않은 `initialize`(세션 헤더 없음·남의 번호)는 좌석을 만들지 않습니다.

## "실행 중"은 진행 중인 호출 수로만 정한다

- `McpDispatcher.toolsCall`이 호출 **시작** 시 `ActivityRecorder.beginToolCall(...)`로 세션 좌석과
  기능 좌석의 진행 카운트를 +1하고 1회성 핸들 `Call`을 돌려받아, 호출 **종료** 시 `finally`에서
  `call.end(ok)`를 부릅니다. `Call.end`는 `AtomicBoolean`으로 한 번만 내려가므로(두 번 불러도 무시)
  이중 감소가 없고, 예외로 끝나도 내려가며 기능 상태는 `오류`가 됩니다. 그래서 3분짜리 호출은 도는
  동안 계속 `실행 중`이고, 끝나는 순간 `실행 중`이 사라집니다. 시작·종료 양쪽에서 `lastUsedAt`을
  갱신하므로 긴 호출이 끝나도 `방금 사용`이 빠지지 않습니다.
- `wkappbot_cli exec|sh`처럼 응답이 먼저 돌아가고 작업이 백그라운드로 분리(detach)되는 호출은
  응답이 돌아간 시점(`finally`)에 진행 카운트를 내립니다. 그 뒤 백그라운드 작업은 `task_status`가 따로
  보여 주고 카드는 `방금 사용`으로 남습니다(취소·중단으로 카드가 `실행 중`에 고착되지 않음).
- 세션 상태: 진행 카운트 > 0 → `실행 중`; 호출 이력 없음 → `대기`; 마지막 호출 종료 후 60초 이내
  → `방금 사용`; 그 뒤 → `유휴`. 60초는 "방금 사용" 표시용이며 실행 여부를 뜻하지 않습니다.
- 종료 처리는 진행 카운트를 0 아래로 내리지 않습니다. `begin` 없이 `end`가 와도 도구 수는 오르고
  카운트는 0에 머뭅니다. 도구 수는 성공·오류 모두에서 오르므로 첫 호출이 실패해도 카드가 `대기`로
  돌아가지 않습니다.

## 갱신과 수명

- 스냅샷은 홈 화면이 `STARTED` 이상일 때만 500 ms 주기로 돕니다(`produceState` +
  `repeatOnLifecycle(Lifecycle.State.STARTED)`). 앱이 뒤로 가거나 화면이 꺼지면 루프가 멈추고,
  돌아오면 즉시 한 번 새로 찍습니다. 첫 값은 `remember { activityCardsNow() }`로 한 번만 계산합니다.
- 정렬은 `lastUsedAt` 내림차순, 동률은 안정 키 오름차순입니다. 키 순서가 바뀔 때만 `OrderGate`가
  300 ms 동안 새 순서가 안정되기를 기다렸다가 적용하고, 상태·배지 문구만 바뀔 때는 즉시 반영합니다.
  스트립을 스크롤하는 동안에는 재정렬을 미루고, 사용자가 맨 앞에 있을 때만 새 1등 카드를 보여 줍니다.
- 카드는 홈 `LazyColumn`의 자기 `LazyRow` 항목 하나라서 목록의 스크롤을 건드리지 않습니다.
- 기록은 프로세스 메모리에만 있습니다(디스크 없음). 기능 좌석 16개·세션 좌석 64개 상한, 24시간 넘게
  안 쓴 좌석은 카드에서 내려가고, 카드는 최대 12장입니다.

## 민감 정보 0 B

- 카드로 나가는 문구는 `ActivityCardCore.sanitize`를 거친 한 줄(최대 40자)뿐입니다: 줄바꿈은 공백,
  제어문자·유니코드 형식문자(zero-width/BiDi) 제거, URL userinfo·쿼리·fragment 삭제,
  `password=`/`token=`/`secret=`/`api_key=`/`sig=`/`session=` 등 값 삭제, `ghp_`·`github_pat_`·`sk-`·
  `AIza`·JWT 형태 삭제.
- 수집 경계에서도 정제합니다: 레코더는 도구 이름·`featureOf` 가족 키·argv에서 뽑은 가족 키·성공/실패·
  도구 수·시각만 보관하며, 도구 인자·결과 본문·메일 본문·페이지 제목은 전달하지 않습니다. 슬롯
  라벨은 기존 `ExtraTab.label`(호스트)만 씁니다. URL 전체·쿠키·입력값은 카드로 가지 않습니다.

## 테스트로 고정한 것

`app/src/test/java/kr/kivilab/appbot/ActivityCardCoreTest.kt` — 정렬/동률/단일 좌석/상한/정제/`featureOf`,
`tapSlot`(브라우저 탭 카드만 누를 수 있음), `beginToolCall`↔`Call.end` 진행 카운트(실행 중 → 방금
사용 → 유휴, 두 호출 동시 진행, `Call.end` 1회성, 기능 `실행 중`, 오류 표시, 카운트 0 하한), `OrderGate`
디바운스.
`app/src/test/java/kr/kivilab/appbot/HomeActivityCardsInitializeTest.kt` — 실제 `McpDispatcher.dispatch`의
`initialize` 경로를 지나는 시험: 확인된 세션이 `initialize`만 하고 도구를 한 번도 부르지 않아도 `대기`·
`도구 0회` 세션 카드가 생기고(제목 `claude-code`, 누를 수 없음, 기능 좌석은 그대로 비어 있음),
확인되지 않은 세션 헤더나 헤더 없는 `initialize`는 좌석을 만들지 않는다.
`app/src/test/java/kr/kivilab/appbot/ui/HomeActivityCardsSourceTest.kt` — 소스 수준 고정: 카드
`onClick`은 `tapSlot`이 값을 줄 때만 넘기고, 폴링은 `repeatOnLifecycle(STARTED)` 안에서 돌며,
첫 스냅샷은 `remember`로 감싼다. Compose 시맨틱(`hasClickAction`/`hasNoClickAction`)은 이 리포에
계측 UI 테스트 하네스가 없어 JVM 테스트로는 고정하지 못하며, 에뮬레이터 스크린샷 잡은 배치만 확인한다.
