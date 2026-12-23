# 카카오톡 로컬 기록: 공식 API 확인과 AppBot 인계

## 먼저 공식 기능 확인

| 필요한 일 | 카카오 공식 기능 | AppBot 결론 |
| --- | --- | --- |
| 나와의 채팅에 보내기 | [메시지 REST API](https://developers.kakao.com/docs/ko/kakaotalk-message/rest-api)의 `POST /v2/api/talk/memo/default/send` 등 | 발송 전용. 기존 메시지를 가져오지 않는다. |
| 개인·단체·나와의 채팅 기록 읽기 | [공개 REST 목록](https://developers.kakao.com/docs/ko/rest-api/reference)에 없음. [카카오 데브톡 답변](https://devtalk.kakao.com/t/api-or-sdk/127685)도 대화 내용 API 미제공을 명시 | 수신 OAuth나 비공개 프로토콜을 새로 붙이지 않는다. |
| 수신 웹훅 | [카카오톡 공유 웹훅](https://developers.kakao.com/docs/ko/kakaotalk-share/js-link)은 해당 공유 발송 성공 통지. [채널 REST](https://developers.kakao.com/docs/ko/kakaotalk-channel/rest-api)는 채널 관계·고객 관리 | 개인 채팅 수신이나 과거 메시지 조회와 다르다. |
| 과거 기록 이관 | [톡클라우드](https://www.kakaocorp.com/page/service/service/talkcloud)는 사용자의 카카오톡 데이터 백업·복원 | AppBot이 읽는 API 아님. 필요하면 사용자가 공식 앱에서 직접 내보낸 파일을 가져오는 경로를 별도로 검토하고, 내보내기 가용 범위부터 확인한다. 현재 미구현. |

## 구현별 책임과 검증 상태

| 변경 | 동작 | 검증 (2026-12-19 KST 시점 기록) |
| --- | --- | --- |
| [#1008 기기 알림/로컬 Git](https://github.com/kiexpert/wkappbot-sdk/pull/1008) | Android가 제공한 알림을 앱 구분 없이 수집. 앱 전용 SQLite에 먼저 적고 원격 없는 로컬 Git에 커밋. Git 오류 시 대기열 보존 및 상태 조회 시 재시도. 카카오톡이 이미 연 화면은 표시/창 ID를 고정해서 수동 보강할 수 있다. | 로컬 Git 2건 및 초기 에뮬레이터의 수동 보강 통과. 초기 CI 마지막 알림 테스트는 재설치 뒤 MCP를 너무 일찍 호출해 실패. 순서 수정 후 [재시험](https://github.com/kiexpert/wkappbot-sdk/actions/runs/50461530352) 통과. |
| [#1010 지능 알림 조회](https://github.com/kiexpert/wkappbot-sdk/pull/1010) | `ai_device_notifications` / `ai device-notifications`. 기존 AI 메시지 수신과 분리. Android 알림 원문만 명시적으로 공유한 연결에 반환. 기기/출처 앱, 제공된 대화명·보낸 사람·본문·링크와 화면 탐색 힌트 반환. 액빌 보강 기록은 공유하지 않는다. | 로컬 6건 통과. [CI](https://github.com/kiexpert/wkappbot-sdk/actions/runs/50461536111) 통과. 허용 연결 A/격리 B/철회 실기 검증은 별도. |
| [#1011 카카오톡 화면 보강](https://github.com/kiexpert/wkappbot-sdk/pull/1011) | 안내의 고급 설정에서 선택. 실제 포커스된 카카오톡 창만 읽고 두 번 확인된 가시 메시지 영역을 저장. 발신자와 본문을 같은 메시지에서 확인할 때만 구조화. 대화 목록·검색·입력 중인 초안은 메시지로 처리하지 않는다. | 로컬 5건 통과, [카카오톡 대역 앱 CI](https://github.com/kiexpert/wkappbot-sdk/actions/runs/50462145615) 실패(에뮬레이터 MCP 검사 단계). 실제 앱 및 실기 미검증. |

위 변경은 문서 작성 시점에 병합·배포되지 않았다. #1010과 #1011은 각각 #1008 위에서 작업한다. 같은 앱·테스트 파일을 수정하므로 합칠 때 정확한 합친 커밋에서 다시 검증한다.

## 놓치지 말아야 할 것

- 알림 수집과 화면 보강은 다른 출처다. 같은 본문이 반복되더라도 별개의 메시지일 수 있다. 화면에서 못 본 발신자는 추측하지 않고, 모르는 대화도 합치지 않는다.
- 나와의 채팅처럼 알림이 없을 수 있는 곳은 화면 보강 경로로 검증한다. **현재 열려 실제로 보이는 범위**만 처리한다. 현재 구현은 과거 전체 대화 복구나 자동 화면 열기·스크롤을 보장하지 않는다.
- 패키지명, 알림 발행 앱 및 인텐트 생성자 정보는 화면 탐색 힌트다. 대상 노드가 확인되기 전에는 `grap: null`이며 풀그랩식으로 취급하지 않는다. 열기 전에 확인할 수 없다면 **화면 열기 필요**로 구분한다.
- 실기 합격 기준: 테스트 기기에서 비민감한 문구로 ① 다른 앱 알림도 커밋, ② 알림 없는 테스트 대화를 사용자가 열었을 때 정확한 발신자·본문 자동 커밋, ③ 보강 중 포커스 유지, ④ 초안·동일 스냅샷 중복·다른 창 혼입 없음, ⑤ 공유 철회와 다른 연결 격리, ⑥ Git 쓰기 실패 뒤 재시도 복구. 커밋 존재와 원격 미설정까지 확인한다. 모의 테스트·에뮬레이터와 실기를 별도로 기록하고 실제 대화 본문이나 인증정보를 이슈/로그에 첨부하지 않는다.

## 같은 작업의 인계 링크

- [#1009 닷의 반성문](https://github.com/kiexpert/wkappbot-sdk/pull/1009): 요청별 완료 증거·누락·자의적 제한을 잡는 작업 체크. 새 공통 실행 차단이 아니다.
- [#1007 연결된 브라우저 창](https://github.com/kiexpert/wkappbot-sdk/pull/1007), [#1006 로그인 인계](https://github.com/kiexpert/wkappbot-sdk/pull/1006): 별도 기능. 채팅 기록 보강의 전제도 아니고 관련 CI를 채팅 검증으로 간주하지 않는다.
