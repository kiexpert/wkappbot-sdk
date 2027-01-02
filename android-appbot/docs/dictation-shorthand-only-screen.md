# 받아쓰기 화면: 순수 속기 전용 + 고정폭 폰트 + 스위치/토글 제거

Owner direction (2027-01-02):
**"스위치는 제거하고 속기외엔 화면에 나오지않게하고 고정폰트 써주삼. 줄전체가 쓸데없이 흔들림"**
이어서 **"그리고 인식된글자는 속삭토큰 표시 안해도됨"**.
`#1816` (2027-01-02 15:46 KST): **"#1816 Base64url 대신 ▁▂▃▄ 막대 글자로 전환해 진행해 주세요!"**
— 2026-12-24 `#1164`의 Base64url 표시를 기일님이 명시적으로 막대 글자로 변경 확정.

Base: `#1798` head `00c739dc` (그 PR이 외부 ASR 옵트인 스위치 `dictation_external_asr_switch` 자체를 이미 삭제).
이 PR은 그 위에서 받아쓰기 화면에 남아 있던 표시 토글·비속기 출력을 지우고, 화면에 남는
유일한 갱신 텍스트(속기 줄과 마이크 상태 줄)를 고정폭으로 그린다.

## 화면에 그리는 것 / 그리지 않는 것

| 구분 | 내용 |
|---|---|
| **그린다 (순수 속기)** | 라이브 속기 줄 = ① 이미 한글로 **인식된 글자**(`LocalCaptionPreview.View.stable`)만, 또는 ② 아직 판독 전인 음향 글리프의 **속삭토큰 막대**(실제 글리프 문자 `·▁▂▃▄⠁⠃⠇⡇`, 최신 12글리프, 모노 스타일로 그림) |
| **그린다 (필수 제어)** | 시작(`자동 속삭속기 켜기`/`속삭속기 다시 시작`)·정지(`속삭속기 중지`/`준비 취소`) 버튼, 마이크/알림 권한 안내 문구, 실제 실패 안내(`마이크 준비에 실패했어요.`, `마이크 중단`, `직전 실패: …`) |
| **그린다 (이동)** | `속삭속기 기록 보기`(기록 화면), `뒤로`, 기록 화면의 `기기 내 Git 저장` |
| **그리지 않는다** | 스위치/토글(외부 ASR 스위치는 `#1798`에서 삭제됨), 상태 배지와 `측정값 펼치기` 상세 토글, 메트릭 그래프, 큐/경로 라벨(`처리 상태: …`, `모노(경로 없음)` 등), 약한 음향 단서 카운터, 화자 모델 다운로드 행, 방향 기준 문구, 상태 이벤트 행, 리뷰 오버레이(잡음 요약 접기/펼치기, ⓘ 검토 표시, 검토 상세·후보 문장), 중간 추측 텍스트(미확정 `tentative`), 외부 ASR 문장, `(대기 중)…`/`(속기 중)…` 같은 상태 자리표시, 가짜 화자 라벨(`언논 1 :`), 빈 기록 안내 |

### 인식된 글자는 토큰을 반복하지 않는다 (`DictationShorthandPresentation`)

`ui/DictationShorthandPresentation.kt` (순수 Kotlin, `wkhush` 전용):

- `recognized(row)` = `row.view.stable.trim()` — **확정된 한글 글자만**. `tentative`(추측)는 그리지 않는다.
- `unreadToken(row, unassigned)` — 판독 전 음향 글리프의 **속삭토큰 막대**(`source.shorthand`의 실제 글리프 문자, 최신 12글리프 = `MAX_TOKEN_GLYPHS`).
  Base64url 등 인코딩이 아니라 화면에 그릴 글리프 문자를 그대로 돌려준다. `row.finished`거나
  `SourceState.ENDED`면 null. 인식된 글자가 있는 행에서는 절대 토큰을 내지 않는다.
  **허용 9글자 밖의 문자가 그릴 구간(최신 12글리프)에 섞이면 null(아무것도 안 그림)** — 이전
  `encodeAcoustic`(Base64url)이 9글자(`·▁▂▃▄⠁⠃⠇⡇`) 밖 문자에서 null을 돌려줘 아무것도 안 그리던
  계약을 그대로 유지한다(`DictationShorthandPresentation.GLYPH_ALPHABET`).
- `liveLine(row, unassigned)` — ① 인식된 글자가 있으면 **그 글자만**(토큰 중복 표시 없음),
  ② 없고 판독 전 글리프가 있으면 **글리프 막대만**, ③ 둘 다 없으면 `null`(아무것도 그리지 않음).

> **r2303 회귀 수정 + 방향 전환**: 초기 `#1802` 구현은 `unreadToken()`이 `DictationChatPresentation.encodeAcoustic(...)`
> Base64url 문자열(예: `8SIiIiIiIg`)을 돌려줘 라이브 화면에 속기 막대 대신 코드가 찍혔다.
> 기일님이 2027-01-02 15:46 KST에 `#1164`의 Base64url 대신 막대 글자 전환을 확정했고,
> 지금은 `glyphs.substring(start).takeLast(MAX_TOKEN_GLYPHS)`를 그대로 반환하되, 그 절단 구간에
> 허용 9글자 밖 문자가 있으면 null을 돌려준다(이전 `encodeAcoustic`과 같은 거부 계약).
> `DictationChatPresentation.encodeAcoustic`/`CompactAcousticDisplayCodec`(Base64url)는 다른 순수 로직·
> 전송/DB 경로에서 쓰는 기존 인코딩으로 남아 있으며 화면 렌더러는 호출하지 않는다.
> 대변인 검수(`#1816` comment 8296951286) 보완 ①에 해당한다.

### 9글자 고정폭 실측 결과 (API 34 에뮬레이터 CI 계측)

대변인 검수(`#1816` comment 8296951286) 보완 ②에 해당한다. 컨테이너 호스트에는 Android SDK/에뮬레이터가
없어 호스트 쪽 확인은 `UNVERIFIED_ON_EMULATOR`였고, 실제 측정은 CI 계측 잡
**"Private dictation Git Android UI + native archive (synthetic)"**의 API 34 에뮬레이터에서 했다.

- 호스트에서 확인한 AOSP Android 14 폰트 사실: `data/fonts/fonts.xml`의 `monospace` 패밀리는
  `DroidSansMono.ttf` 하나뿐이고, AOSP `android14-release`의 `DroidSansMono.ttf`에는 `·`(U+00B7,
  advance 0.600em)만 있고 `▁▂▃▄`(U+2581–2584)와 `⠁⠃⠇⡇`(U+2801/2803/2807/2847) 8글자는 누락이다
  → 그 8글자는 프레임워크 폴백 폰트로 그려진다.
- 실측 경로: `android-git-proof`의 `DictationLocalGitInstrumentation` (`proveMonospaceGlyphAdvances`)가
  `Paint(Typeface.MONOSPACE, 13sp/14sp, tnum, letterSpacing=0)`로 9글자 advance를 재서(13sp=홈 compact 카드,
  14sp=타임라인 — `dictationMemoStyle(compact)`가 쓰는 두 크기)
  `MEASURE mono glyph advances @13sp/@14sp: … min=…px max=…px equal=true/false` 줄을 계측 결과 스트림과 logcat에 남긴다.
- **실측값 (run `53263092556` job `164947010803`, API 34 에뮬레이터, 14sp)**:
  `·`(U+00B7)=**22.00px**, `▁▂▃▄⠁⠃⠇⡇` 8글자=`25.00px` 각각, min=22.00px max=25.00px **equal=false**.
  - 막대·점자 8글자는 서로 같은 25.00px 폭이다(폴백 폰트의 0.68em).
  - `·`만 DroidSansMono의 0.60em(22.00px)로 3px 좁다. `LiveAcousticShorthand.glyph()`는
    `mean < 32`인 거의 무음 블록에 `·`를 내므로, `·`와 다른 글자가 섞인 막대는 글자 수만큼 최대 12×3=36px까지 폭이 달라진다.
  - 따라서 **"9글자 모두 동일 폭"은 에뮬레이터 실측에서 성립하지 않는다(equal=false)**. 고정폭 보장은 후속 수정
    (예: `·` 포함 전 글자 셀 폭 고정 또는 막대 글리프 폰트/문자 정책 결정)이 필요하며, 이 PR은 동일 폭을 주장하지 않는다.

즉 "인식된 글자 옆에 (=토큰)"을 붙이던 이전 `liveTail` 합성 표시와 `(=code)` 괄호 장식,
`(미확정 =code)` 접미사는 화면에서 사라졌다. 순수 로직 `DictationChatPresentation`/`DictationLiveRows`
등은 기존 단위 테스트·Phase 2 정리를 위해 그대로 남겨 두고, 화면 렌더러만 새 규칙을 쓴다.

### 리뷰/진단은 화면이 아니라 MCP·로컬 DB 주석으로 (UI/DB 주석 분리)

- **UI 텍스트 = 순수 `wkhush`만.** 외부 ASR/장치 해석기 비교값은 로컬 DB 주석
  (`annot_kind`/`annot_note`, 비공개 코어) 전용이며 화면 페이로드가 아니다.
- `dictation_status`(MCP)의 카운터·큐·어절검토 RTF·VAD 확률·`live_model` 상태 등은 그대로
  유지한다(화면에서만 뺐다). `DictationStatusBadge`·`DictationMetricHistory`·`DictationQueuePresentation`
  순수 클래스와 테스트도 유지.
- 기록 화면(`DictationRecordsScreen`)의 저장된 기록 목록·편집 대화상자는 별도 화면이며 그대로 둔다
  (shipped wkhush-only 경로는 문장을 아카이브하지 않으므로 새 기록은 없다). 편집 대화상자에서
  Whisper 리뷰 오버레이(검토 상세·후보 문장)만 제거했다. 라이브 스트립은 기록 화면에서도 속기 전용.
- 홈 받아쓰기 카드(compact)는 라이브 속기 줄만 그린다 — 아카이브 문장·상태 이벤트·리뷰·배지 없음.
- `appbot_ui_slot`(기본 OFF 개발 옵트인) 호스트 슬롯 경로는 손대지 않았다.

### 고정폭 폰트 스타일 (줄 흔들림 제거 시도 — 9글자 동일 폭 실측은 위 참고)

`DictationCompactGuideHeader.kt`:

- `dictationMonoStyle(base)` = `base.copy(fontFamily = FontFamily.Monospace,
  fontFeatureSettings = DictationShorthandPresentation.TABULAR_FIGURES_FEATURE /* "tnum" */, letterSpacing = 0.sp)`
- `dictationMemoStyle(compact)`(라이브 속기 줄·기록 줄)가 `dictationMonoStyle`을 사용한다.
- 갱신되는 마이크 상태 줄(`DictationCompactGuideHeader`의 `dictation_guide_current_state`,
  기록/고급 화면의 상태 줄, 권한 안내 `status` 문구)도 같은 고정폭 스타일.
- 카운터·타이머·dB·RTF·그래프는 화면에서 제거했으므로 흔들릴 숫자 텍스트 자체가 없다.
  이후 그런 줄을 다시 추가한다면 반드시 `dictationMonoStyle`을 쓴다.

## 제거한 스위치/토글·비속기 출력 목록

- (base `#1798`에서 이미 삭제) `dictation_external_asr_switch` "외부 ASR 실험 모드" 스위치.
- `DictationLiveStrip.kt`: `DictationStatusBadgeLine`(클릭 `측정값 펼치기/접기` 토글 + 상세 + `DictationMetricGraph`) 삭제,
  `DictationLiveStrip`/`DictationCompactFeed`의 `badge`/`badgeDetails`/`metricHistory` 인자 삭제, 보이는
  `실시간 속기` 라벨 텍스트 삭제(접근성 stateDescription만 유지). `DictationMetricGraph.kt` 파일 삭제.
- `DictationCanaryControls.kt`: `DictationSpeakerDownloadRow`(화자 모델 확인/다운로드 행) 삭제,
  `DictationQueueStateLabel`·`DictationCaptureRouteLabel` 컴포저블 삭제, 약한 음향 단서 카운터·경로 폴링·
  안내 문단·`동의 후 모델을…` 문구 삭제. `DictationGuidePresentation.summary`는 마이크 단계(＋준비/실패)만
  반환하도록 축소(경로명·큐 상태 없음).
- `DictationTimelineRows.kt` `DictationLiveSourceRow`: 가짜 화자 라벨(`local_dictation_live_speaker_label`),
  `(=code)` 괄호, 상태 접미사, `(대기 중)…`/`(속기 중)…` 자리표시, 스트리밍 단어 레인 렌더 분기 삭제.
- `PrivateDictationTimeline.kt`: 배지·메트릭 그래프, `WhisperReviewStore`/`WhisperReviewPresentation`
  (리뷰 행·잡음 요약 접기 토글·ⓘ), `DictationStatusTimeline` 상태 이벤트 행, 방향 기준 문구·`dictationOrientationBackdrop`,
  compact 모드의 아카이브 조회·빈 안내 문구 삭제.
- `PrivateDictationEditDialog.kt`: `WhisperReviewDetails`·후보 문장(리뷰 오버레이) 삭제.

## 남겨 둔 것 (정직한 경계)

- 시작/정지 버튼과 마이크·알림 권한 안내, 실패 안내(위 표).
- `DictationLiveLanes`(스트리밍 단어 레인 렌더러)와 `DebugDictationLaneScrollFixture`는 남겨 둔다.
  shipped `DictationRecognizerComposition.wkhushOnly`는 `livePreview = null`, `liveStream = null`이라
  라이브 단어를 만들지 않으므로 받아쓰기 화면에는 나타나지 않는다(Phase 2 정리 대상 컴포저블).
- `WhisperReviewStore`·`DictationStatusBadge`·`DictationFeedOrder`·`DictationChatPresentation` 등 순수 로직과
  기존 단위 테스트는 남는다(화면에서 호출하지 않음).
- `DictationNoiseSummaryRow`·`DictationStatusEventRow` 컴포저블은 디버그 합성 픽스처(`noiseSamples`)가 쓴다.

## 검증

- 신규 `DictationShorthandPresentationTest` (순수 JVM): 판독 전 글리프→글리프 막대만(Base64url 코드
  `8SIiIiIiIg` 회귀 방지 포함), 인식된 글자→글자만
  (진행 글리프가 붙어 있어도 토큰 없음), `tentative` 추측 안 그림, `finished`/`ENDED` 토큰 없음,
  미배정 진행 폴백, 12글리프 상한·최신 청크, **허용 9글자(`GLYPH_ALPHABET`) 밖 문자 혼입 시 null(아무것도 안 그림)·
  이전 `encodeAcoustic`과 같은 허용 집합·절단 구간 단위 검사**, 고정폭 계약(`FontFamily.Monospace` + `tnum` + `letterSpacing 0`),
  스위치/토글 없음, 배지·그래프·리뷰·상태 문구 없음, 홈 compact 카드 속기 전용 소스 계약.
  (9글자 폭 동일성은 위 API 34 에뮬레이터 실측 결과 — `·` 22.00px vs 나머지 8글자 25.00px, equal=false.)
- `DictationGuidePresentationTest` 새 계약으로 갱신(경로/큐 문구 없음, 실패 안내만 유지).
- `DictationWkhushOnlyDefaultTest`·`LiveModelTapOnlyTest` 소스 계약 갱신(스위치·화자 다운로드 행·`prepareSpeaker` UI 호출 없음).
- 기존 순수 회귀(퓨전·클립링·카운터·라이브행·배지 등) 로컬 kotlinc 하네스에서 통과.
- 에뮬레이터 Compose 증명 픽스처(`DebugDictation*Fixture`, `DictationMultiSourceVisualProof`,
  `DictationLaneScrollProof`, `DictationLocalGitInstrumentation`)를 새 화면 계약에 맞춰 갱신(CI 실행).
- CI: PR 체크 결과는 PR 코멘트에 기록.
