# Android 원시 lexical 점수 분포 검토 (배포 코드)

현재 승인된 받아쓰기는 `collect_lexical_probabilities` → `WhisperPcmBridge.decodeWithLexicalProbabilities` → `OfflineWhisperSession.probeLexicalReview`로 한 번만 디코딩한다. 해당 native 경로는 완성된 Whisper 상태에서 선택된 lexical token (`id < eot`) 점수만 읽고, 2048개 초과·비정상 값은 점수 전체를 미제공으로 처리한다. token 시간·ID·대안 beam 순위·전체 logits는 Kotlin으로 전달하지 않는다.

이번 변화는 동일한 유효 점수의 최솟값 및 서로 겹치지 않는 네 구간(0≤p<.25, .25≤p<.50, .50≤p<.75, .75≤p≤1) 개수만 계산한다. 원래 기하평균과 .55 검토 기준은 변경하지 않았다. 기존 `BoundedOfflineUtterance`가 보관했던 실제 디코더 입력 sample 수로 전체 입력 구간의 정수 밀리초도 제공한다(16kHz: count/16, 내림). 해당 구간은 lead-in/tail을 포함할 수 있고 단어/글자/토큰 시간이나 발화 속도의 증거가 아니다.

동일한 정상 archive transaction 성공, 실제 route/capture 유효성 확인, 현재 아카이브 키와 revision 0 매칭 이후의 기존 `WhisperReviewStore` 검토 화면만 사용한다. 최근 9개 RAM-only 기존 한도를 유지하며 route 전환·중지·권한 상실에서 기존 clear/off를 그대로 호출한다. 점수가 없는 경우 분포도 없음. 원시 배열은 이전과 같이 즉시 wipe, 신규 저장/로그/네트워크 없음. 점수 배열과 위치, token ID, 문장, 음성의 신규 사본 없음. 새로운 ASR 호출이나 VAD 설정, 권한, 자동 확정, IME, transcript 변경, 잡음 제거, 추가 설정 없음.

## 한계

원시 승자 lexical score의 분포는 정답 확률, 단어별 calibration, 대안 후보 비교, entropy, beam margin, 화자 분류가 아니다. #1250의 영어 공개 데이터 실험 보정 계수는 현 한국어 native 엔진에 이식하지 않았다. 추가적인 검토 지표만 현재 디코더에서 직접 얻은 값으로 출력하며, 분포의 정확도나 Fold5 실제 지연/인식률 개선은 검증되지 않았다. 기존 expanded review 화면을 열었을 때만 보인다. 일반 받아쓰기 각 줄의 간격과 내용은 그대로다.

## 검증

기존 `DeferredRecognitionQueueTest`의 경계·무효값/최대 길이/원본 배열 변경과 `DeferredReviewCanaryTest`의 실제 JVM 그래프 경로(합성 PCM 및 가짜 decoder score), 정확한 archive row, 1회 디코딩, 원문/IME 불변, 잘못된 입력·중복·route/stop revoke/점수 미제공 검증을 포함한다. 이는 실제 native 모델 실행이나 실제 전화기 캡처 시험이 아니다.
