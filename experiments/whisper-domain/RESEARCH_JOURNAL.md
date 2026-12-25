# WKAppBot 속삭속기 연구일지

기준: [연구개발 계획 v1.0](RESEARCH_PLAN.md)의 R1–R7. 본 문서는 논문 초안의 주장과 공개 소스·검증 이력을 연결하는 연구 기록이다. 미확인 단계는 미확인으로 유지한다. 2026-12-25 KST 작성 기준 첫 통합 기록이며 이전 실험의 정확한 시각을 추정하지 않는다.

## 2026-12-22~25 — 개발 기반 및 논문 초안

| 작업 | 조건과 관찰 | 근거/판단 |
|---|---|---|
| R1 음절 사전·다중 속도 | 11,172 현대 한글 음절 ×3 유형 33,516 합성 참조행. 여섯 속도 67,032 조건 중 66,987 유효; 45개는 4배속 활성 구간 부족. 사람 검증 0. 같은 원본 399개 3.5배속 Top-1 282/399, Top-5 379/399; 실제 독립 사람 음성 4개 Top-1/5 0/4. | [#1235](https://github.com/kiexpert/wkappbot-sdk/pull/1235) 공식 러너 17/17. 합성 데이터 및 검색 연구, 실제 속삭임 인식률 아님. |
| R3/R6 통합 처리 계약 | 입력 시간, 음향 속기, 후보, 익명·잡음/겹침 힌트, ASR 검토의 오프라인 연구 계약 v3. 원본 음성이나 개인정보를 저장하는 기기 기능으로 해석하지 않는다. | [#1238](https://github.com/kiexpert/wkappbot-sdk/pull/1238), [#1240](https://github.com/kiexpert/wkappbot-sdk/pull/1240), [#1242](https://github.com/kiexpert/wkappbot-sdk/pull/1242) 공식 연구 소스. |
| R5 처리 지연·검토 워커 | 실제 호스트 완료 파일 39개, 비동기 최초 속기 p95 7381.4→47.2ms, 최종 검토 p95 7532.7→10336.5ms. 워커2 비교 처리량 +37%, 원시 준비 p95 +32.8%, 추가115MiB. | 실제 호스트 파일 시험이며 Fold5 연속 마이크·UI 실측 아님. 원시 표시와 정확한 후속 검토의 부하를 따로 최적화. |

## 2026-12-25 — 실제 영어 속삭임·신뢰도와 배포

| 연구 및 제품 작업 | 실제 결과와 제한 | 공식 소스 / 상태 |
|---|---|---|
| R2 조용한 속삭임 레벨 보조 | MIT 공개 영어 3 속삭임/2 일반, raw72→21/418(최대+6dB); 대부분 반복 삽입 감소. 일반10/284 동일. 한 화자, 특정 녹음 집중. | [#1246](https://github.com/kiexpert/wkappbot-sdk/pull/1246), [#1247](https://github.com/kiexpert/wkappbot-sdk/pull/1247) 공식 연구 병합. |
| R2 반복 보존 | CC BY4.0 다른 코퍼스 속삭임8 WER263→239/931(28.25→25.67%). 일반 실제 반복5-그램2/2 유지, 비음성 삽입103→62이나 양성 파일8→9/10 악화. | [#1248](https://github.com/kiexpert/wkappbot-sdk/pull/1248) 공식 연구 병합·CI. 자동 반복 삭제 없음. |
| R4 익명 검토 후보 | 연속성·유사도·길이·독립 근거·잡음 충돌 구간/경쟁 마진, 누락은 미확인으로 유지. 가상11/11, 기존 연동7/7. | [#1249](https://github.com/kiexpert/wkappbot-sdk/pull/1249) 공식 연구 병합·CI. 가중치는 미학습, 정답률 미검증. |
| R4 단어 신뢰도 보정 | 5 공개 실제 녹음, 717 출력 단어/40 오답, 별도 삭제2. 원시 vs 로지스틱 ECE3.04→1.65%, 90% 이상 확신 오답6개 동일. 같은 화자·두 대본 holdout. | [#1250](https://github.com/kiexpert/wkappbot-sdk/pull/1250) 공식 연구 병합·CI. 인식률 개선과 동일하지 않음. |
| R6/R7 경로 전환 회귀 | 실제 Android Play unit 실패를 테스트에서 결정론적으로 재현, 이전 경로 경계 프레임 폐기와 안정화 확인 후 실제 새 프레임 검증. 호스트168/168, 반복200/200. | [#1252](https://github.com/kiexpert/wkappbot-sdk/pull/1252) Android 전체·Security 녹색 후 공식 병합75d516c5. 테스트 전용. 후속 Android 빌드는 최신 소스에 의해 대체되어 실제 배포 증거 아님. |
| R3 stock VAD | 공개24개/48 decode. hey 속삭임 raw263→878/931, 1개 완전 누락, 보존42.112/496.811초. 비음성103→1 삽입(새 양성1개). Daniel 속삭임72→73/418. | [#1253](https://github.com/kiexpert/wkappbot-sdk/pull/1253) 공식 연구 병합. 독립 검수, 5/5 검사. 기본 VAD 하드 억제 부적합. |
| R4/R6 Android 소스 포트 | Kotlin 후보 평가기 unknown overlap 보류, all candidates, 300개 보존. 7/7 실제 Kotlin 단위 테스트. | [#1254](https://github.com/kiexpert/wkappbot-sdk/pull/1254) Android 전체·보안·연구 CI 통과, 공식 e6c5fc0b. 서명 패키지 및 실시간 후보 입력 연결·실기 효과는 별도 미확인. |
| R3 민감도 | 24×7 VAD와 신규 ASR48회; raw/.5/.05/.1 hey WER 오류263/878/571/630 per931, noise inserts103/1/49/1. .05에서 새 환각47단어. | [#1255](https://github.com/kiexpert/wkappbot-sdk/pull/1255) 공식 연구 CI 통과 및 병합. 임계값을 낮추는 것만으로 안전한 기본값을 만들지 못함. |
| R4/R6 실제 토큰 메타정보 | 기존 디코더 선택 lexical score 최솟값/4구간 개수 및 16kHz 전체 입력 span. 기존 expanded review 화면만, 신규 음성/추가 인식/전사 수정 없음. 호스트170/170·SQLite20/20(최종 표시 문구 변경 전). | [#1256](https://github.com/kiexpert/wkappbot-sdk/pull/1256) 정확한 Android CI 진행. 최종 소스·서명 APK·실기 미확인. |
| R2 경쟁 독립 엔진 | 공식 Vosk small 영어0.15 Apache2 및 base.en 동일 공개24개. hey whisper Vosk608/base263 per931 (2.31×), Daniel86/72 per418 (1.19×). 비음성4/103 삽입, 1개 Daniel에서는 Vosk27/base61. | [#1257](https://github.com/kiexpert/wkappbot-sdk/pull/1257) 실제 독립 검수 및 공식 병합. 호스트 시간은 통제된 같은 기기 비교 아님. 9× 제품 목표 미달/미검증. |
| R4 다중 모델 불일치 | 같은24개, 48 실제 재인식. 우선19·일반4·미확정1; 9/10 비음성 출력 후보 모두 우선; 정상 반복1개도 우선. base 이전 오류수24/24, Vosk20/24만 재현; 4개 변화. | [#1258](https://github.com/kiexpert/wkappbot-sdk/pull/1258) 독립 검수 및 공식 연구 병합. 79% 우선 비율은 검토 부담, 자동 확정/삭제 없음. |

실험 코드 및 결과는 링크된 PR과 각 실험 디렉터리의 README, 집계 JSON, 모델·자료 SHA 및 CI를 원본 근거로 삼는다. 논문 초안은 이 기록에서 검증된 범위만 인용한다.

## 2026-12-25 — 독립 한국어 속삭임 자료 확보

- [Basis Global Emotions](https://huggingface.co/datasets/basis-ai/basis-global-emotions): 한국어 전체 유형 77명, 1,536 녹음, 6.21h, 동일 화자 일반/속삭임 연구 후보. 라이선스는 승인 및 명시적 수락 조건, 접근은 수동 gate (익명 요청 401), 대본은 검증 전사 아님. 음원 미취득. 혼합 singing 유형을 함께 받지 않으며, 승인과 허용 범위의 선별 취득 및 독립 검수 정답 확보가 필요하다.
- [ASMR-WS](https://doi.org/10.3389/fnins.2023.1120311): 한국어 실제 녹음 연구 확인; 공개된 언어 분류 자료와 실제 정답 전사는 다르다. 검증 전사본과 직접 공개 자료로 확인되지 않아 현재 인식률 평가에 사용하지 않는다.
- 이번 확인 범위에서 독립 한국어 실제 속삭임/검증 전사/적절한 권리/접근 가능을 모두 만족하는 자료는 확보되지 않았다. 이는 그러한 자료가 존재하지 않는다는 주장이 아니다. 합성 속삭임이나 일반 사람 음성을 실제 속삭임으로 표시하지 않는다.

## 현재 배포 병렬 트랙 — 2026-12-25 14:39 KST

- #1254 Android 검증 및 공식 소스 병합 확인. Main Android run [51732474107](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107) 실행 중. 서명된 공개 패키지·구체적인 버전·실기 설치 여부를 후속 확인한다.
- #1256 UI 메타정보는 PR의 Android run [51730372823](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51730372823) 진행 중. PR source와 실제 APK/활성/설치 여부를 구분한다.
- 연구는 #1258까지 독립 검수와 공식 연구 소스 병합 완료. 연구 성과를 실제 동작이나 배포의 대체 증거로 사용하지 않는다.

- 14:41 KST 추가 확인: #1254 main의 서명 APK 제작 job [159925241084](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107/job/159925241084) 성공. 동일 APK 검증 job [159928085926](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107/job/159928085926) 실행 중. 공식 배포 및 실제 설치는 아직 미확인.

- 14:45 KST 후속: 동일 서명 APK 검증 job [159928085926](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107/job/159928085926)도 성공. 업그레이드 설치 검증 job159925241030 및 공식 배포/버전은 아직 미확인.

- 14:51 KST R6/R7 후속: #1254 동일 run의 업그레이드 설치 검증 [159925241030](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107/job/159925241030) 성공, 서명 APK와 동일 패키지 실행 검증도 성공 상태 유지. MCP 에뮬레이터 검사 [159926439331](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107/job/159926439331) 진행 중이므로 공식 공개 배포는 아직 미확인. #1256 PR의 정확한 head `c78d0fa28e61232844f426a9fdc42deaaf5ba033`에 대한 Android·보안·템포 CI 모두 성공. PR 병합 및 서명 배포는 별도 검증 대상으로 유지한다.

## R1 — 2026-12-25 14:55 KST, 전체 합성 발음의 속도 간 대조 검증

- 가설: 실제 저장된 특징 중심과 속도별 편차로, 관측 특징의 거리 여유를 보수적으로 판정할 수 있는지 확인한다. 사전등록 `5ad4ac5d3a12dbbce3c85ba719574d5462eed0b5`; 모델 학습/튜닝 없이 원본 normal WAV hash 그룹 분할. DB SHA `cedf950525e1640c7569aec924d985073077c7cc9f34105e55cc9320bb3903b0`, 11,172 음절, 66,987 유효 관측, 개발 3,274 그룹/8,460 철자, 홀드아웃 1,046 그룹/2,712 철자, 그룹 교집합 0.
- 실제 보수적 양수 거리 여유(MFCC/landmark, 임의 관측 속도): 초성 0/0 /533쌍, 유사 중성 45/111 /401, 대표 종성 49/171 /682, 동일 계열 종성 철자 0/0 /1,269, 모든 자소가 다른 대조군 2,496/2,575 /2,712. 정상 원본 동일 hash 종성 877/1,269. 4x 미지원 쌍과 동일-source holdout enrichment 별도 표시. 수치상 특징 불일치 증거이지 실제 음성 분류 정확도/원음 복원/인식률이 아니다.
- 재현: [대조 분석](../pronunciation-tts/contrast-audit/README.md), report SHA `bd47446253290f2d46980c7c67d962aa6d2c2b0d7d3f2b9e073d367ec6d24663`, 원본 에이전트 로컬 커밋 `d2137266c01a299425d7072ef3c4afe06be4416e`, 동일 분석 결과 byte-identical, 자산 없는 테스트 7/7. 실제 사람 음성·속삭임·Fold5 검증 아님. 비슷한 발음 복수 후보 보존/문맥 검토, 자동 확정하지 않음. 제품 코드·서명 APK·공개 배포·실기 변경 없음. 연구 코드 CI 별도.

## R2/R4 — 2026-12-25 14:56 KST, 실제 한국어 일반 발화 독립 출처 검토

- Google FLEURS ko_kr TEST CC BY4.0, revision `70bb2e84b976b7e960aa89f1c648e09c59f894dd`, 정해진 순서로 사전 선별한 별개 파일/문장 8개. FLEURS는 일반 낭독 음성; 실제 속삭임·화자 독립 또는 모델 사전학습과 분리됨을 의미하지 않는다. 모델 Systran multilingual base MIT, revision `ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66`, CPU int8; 동일 모델 greedy1/beam5, VAD off. 정답 NFC/casefold, 문자/숫자만 CER로 비교.
- 16회 실제 디코딩, 401 문자 기준 greedy 53 오류(13.22% CER), beam5 50(12.47%). 두 출력 5/8 불일치; 고정 검토 규칙 review 2/routine 후보 6, routine 후보에서 40/318 및 41/318 오류, 5/6 오류 포함. 같은 결과 10/38 오류 사례도 존재하고 greedy 평균 word score는 전부 .76 이상. 두 방식 합의/원시 점수로 자동 확정하지 않음. 일반 한국어만의 소규모 대조로 경쟁사 9배/속삭임 성능/실기 속도는 입증되지 않음.
- [실험 코드와 결과](korean-ordinary-confidence/README.md), report SHA `717fd74433ce6aa2d3c905588d04c6c4b81ebc8742595ba21a08c8eaf3800c29`, 원본 로컬 커밋 `434b7c0e6905bdd5cdb7d430ac85dbb26970516c`; 호스트 median 0.829/1.030초(전화기 아님). 음원/정답/인식문은 저장소 미포함. 검토 전용, 제품·서명 APK·실기 변경 없음.

## R6/R7 실제 배포 확인 — 2026-12-25 14:59 KST

- #1254 main `e6c5fc0bc95ceaf9b197c7f8d02967d251c82c2b` run [51732474107](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51732474107), 마지막 MCP 에뮬레이터 159926439331 및 공개 배포 159934500969 성공. 공식 [r1427](https://github.com/kiexpert/wkappbot-sdk/releases/tag/android-appbot-r1427) 공개 API target SHA·run·서명 APK digest·버전 JSON 대조 완료: 7.14.384.1427, SHA-256 `03e958043c985ff234a6ba361ae99595feeaf0d01ded3345c2b90cd97da8cbfd`. 후보 평가 코드 포함 소스의 서명/실행/업그레이드 검증 및 공개 패키지 확인이지 전화기 설치나 실제 라이브 호출, 인식률 향상 검증은 아니다.
- #1256 정확한 PR CI 통과 및 공식 병합 `cca06d88dd8aa875b390c42e70dff8199d0b5f79` 확인. 기존 확장 검토 화면에 원시 lexical 점수 분포·전체 decoder 입력 길이만 추가한 소스, Android main [51735903621](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51735903621) r1429 시작.
- 15:15 KST 후속: #1261 정확한 head의 Security·Tempo·Pronunciation TTS CI 3종 성공, 공식 연구 소스 `d9e0be4b9badf199d41019b982c824baf4666274`에 병합됨. #1256 main r1429 서명 APK 제작 159936266931·동일 APK 검증 159939095293·업그레이드 159936266790 성공; MCP 159937803207 및 Compose 159937803174 진행 중, 공개 배포 미확인. 연구/배포 독립 검증 유지.

## R2/R5 — 2026-12-25 15:20 KST, 실제 한국어 낭독의 배속 편집 스트레스

- 15:18 KST 새 앱 설치 후 동영상의 문장이 간헐적으로 표시된다는 사용자 보고. 설치 신고 및 관찰이며 정확한 기기 APK 버전, 원문, 인식률/화자/음성 품질 직접 검증은 아님. 현 기기 버전 조회 불가. 실제 영상 원음/자막 미수집.
- #1261 동일 사전 선정 8개 FLEURS CC BY4.0 일반 한국어 녹음: FFmpeg `atempo` 1.5x/2x와 고정 역변환 2x→0.5x(beam5) 진단, 40회 실제 ASR. 원래 샘플레이트의 음높이 보존 목적 시간 압축이며 실제 음높이 검증이나 영상 플랫폼 고유 변환의 재현은 아니다. 동일 정답 401 문자 기준 1x 이전 greedy/beam5 53/50 오류(13.22/12.47%); 1.5x 81/65(20.20/16.21%); 2x 120/107(29.93/26.68%); 역감속 beam5 110(27.43%, 4/8 개선·4/8 악화). 빈 출력 0/40. 1.5x CPU host median decode RTF .105/.125, 2x .148/.166, 역감속 .192(변환 포함 .226). 1x 실측값은 이전 run 재사용; Fold5나 실제 빠른 자연 발화/속삭임/소음/유튜브 성능으로 일반화하지 않는다.
- [배속 분석](korean-ordinary-confidence/FAST-SPEED.md), report SHA `1d3f0ef0b1977562067934ad879482629ed087d404ecef54fbb6a16baddf9b8f`, 에이전트 로컬 `26c5244e687b4906adf93e5ac77fada6755f0511`. 정답/출력 텍스트·원음·개인 식별정보는 저장하지 않는다. 무조건 역감속/후보 자동 선택 미채택. 연구 한정; 제품/실기 개선 증거 아님.
- R6/R7 15:20 KST: #1262 정확한 CI 두 종 성공 후 공식 일지 `b324b16ea9c50d907d89b692ffe6814ca73791a0` 병합. r1429 MCP/공개 job 취소, 후속 #1244 공식 `c00b315fb8cf09fdd08402b44528cc92be9c0982`의 r1430 [51738609152](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51738609152) 시작(#1256 원천 커밋 ancestor 확인). r1429 공개됐다고 주장하지 않음. r1430 공개/실기 검증은 별도.

## R2/R4 — 2026-12-25 15:25 KST, 영어 공개 기술 발표 실제 검토

- 과학기술 설명 영상, 외래어 및 영어 원어 발화를 실전 대조 대상으로 요청받았다. 선호 한국어 기술 영상의 적절한 공식 음성 접근 및 이용 권리 미확인으로 해당 자료를 취득하지 않았다. 국내 [FOSS for All Conference 2026](https://forum.fossforall.org/t/foss-for-all-conference-2026/226) 기술 발표 29편 CC BY4.0 공개 발표 확인, 공식 YouTube 외 선별 직접 음원 경로 미확인. 영어 대조는 [FOSDEM 2026 공식 행사](https://archive.fosdem.org/2026/schedule/event/DCAVDC-how_to_make_package_managers_scream/) Kenneth Hoste 강연, 발표자 동의 [CC BY-SA 녹화](https://archive.fosdem.org/2026/manuals/program/speaker/) 및 [대응 YouTube 영상](https://www.youtube.com/watch?v=PBlDHlFnzGo). 공식 미러 206 prefix 4 MiB만 취득, 자막상 연속 발표 구간 17.720–61.200s(43.48초)만 평가. 실제 YouTube stream이나 한국어 기술 유튜버 평가 아님. 독립 사람 전사/청취 검수 없음.
- 고정 multilingual base CPU int8, forced EN, greedy/beam5 2회 실제 ASR. 공식 VTT 완전 포함 10 cue, 137 단어 (사람 검수 미확인, 오기 가능): 정확히 일치하는 자막 단어129/137=94.16%,126/137=91.97%; 자막 편집 불일치11/137,12/137. 고정 기술용어 유형 4/4 모두 출력에 존재. 용어 등장 실횟수나 정답 WER가 아님. 호스트 2.274/2.685초, RTF .052/.062, Fold5·실제 한국어 속삭임·혼합 언어 성능 미검증. 음원/자막/출력 전문은 저장소에 없음. [검증 코드](technical-talk-coverage/README.md), report SHA `49659d28394d0c413f405c645040db023cef56ae842bb11bf9bd68152decb358`, 원본 로컬 `ccc90b8b65cfc21dfc303e6582c1b976d6efd597`. 자동 확정하지 않음.
- R5/R6: #1263 두 CI 성공으로 연구 source `771d4a445c9403afe6837bc11ca6c08452df406d` 병합. 화면의 기존 1000ms 주기 조회는 이미 저장된 문장에도 최대 약 1초 추가 대기 가능. #1264 PR은 실제 INSERTED와 archive close 후 내용 없는 conflated revision 이벤트 연결, query 전 revision 읽어 race 대비, 기존 I/O/권한/히스토리·실패 poll 유지. 실제 host Kotlin/API34 182/182·SQLite20/20 pass, Android Gradle 및 framework CI 미완료. 음성 인식·IME·route/출력 내용 변경 없음. 공개 앱/실기 지연 개선은 미검증.

## R1/R2/R3/R4 — 2026-12-25 15:34 KST, 뉴스·혼합발화·잡음 지문·교정 후보

- 한국어 뉴스 낭독 유사 Zeroth CC BY4.0 [실측](news-read-pilot/README.md): 기존 선택 241행 제외, 서로 다른 8개 corpus group, 274문자, 32 실제 디코딩. 1x greedy36/beam5 31(13.14/11.31% CER); pitch-preserving 1.5x 58/54(21.17/19.71%). 빈 출력0, 각각6/8·5/8 악화, 나머지 동률. 호스트 실행만, 실제 전문 앵커 아님. [AIHub #71557](https://aihub.or.kr/aihubdata/data/view.do?dataSetSn=71557) 뉴스 앵커1,132h 자료의 접근 신청 제한 확인, 미취득. report SHA70716350b31d0110a5e1804510bbf7807c5c15d278a7892d37f0297af099ccfc. 원본 local0dbdbf6d05e6ac3380584a17c9c32ce078d7d0a0.
- 한국어·영어 혼합 [HiKE 실제 8개](hike-mixed-pilot/README.md): 같은 corpus의 사전 고정 새 ordinal 510,519,522,523,536,545,575,597, 237 정규화 MER 단위, 19 외래어 유형. forced ko greedy/beam5 312/198 오류(131.65/83.54%), auto94/96(39.66/40.51%), strict/equivalent 외래어 유형 greedy10/11→12/13, beam9/10→11/12. 개선 전체가 EN 우세 ordinal545 221/19→3/19에서 발생, 나머지7 동일; KO 우세4 greedy62/114·beam60/114 동일. MER>100은 삽입 오류, 정확도 음수 의미 아님. 동일 모델 전역 언어 선택, 실제 음절별 언어 결정·자동 승인·일반화 근거 없음. report SHA5e3cfc6203ab0b245886f89fab2bfd9b6d0758eff1b21e6578cb34f49928590e, local5137044793ceb61a439ef5de806c4c49d1beed86. 입력 음원/참조/인식문은 Git 미포함.
- [잡음 지문 부분 검색 실측](noisy-partial-retrieval/README.md): 실제 일반 한국어 Zeroth 동일 문장별 다른 녹음 16종, 5/5 disjoint anonymous groups, 개발5/검증11, 절차 유색·충격 잡음. -5dB full logmel→PCEN partial top5 3→6/11, top1 1→2; +10dB top5 7→8, top1 5→2; 0dB top5 7→6, top1 1→0. 모든 noise-only 0/11 검토 gate 통과지만 noisy true도 모두0, shortlist -5dB coverage6/11. 자동 적용 근거 없음; PCEN/partial 독립 ablation 필요. agent in-memory 결과의 코드 그대로 경로 인자만 변경해 루트 재실행, gate와 모든 건수 일치. report SHA6f19065fe85b333a1754df973d70feda2ecca6eb14552e385f939e264b9d9cc8. 위 README에 PCEN·부분 DTW·음향 특징 재평가 등 1차 논문 링크. 실제 속삭임/자소·화자 분리/기기 정확도 미검증.
- [교정 기록 후보](review-correction-alternatives/README.md) 합성 SQL 24 assertions, 실제 private archive 현 schema, 명시 검토된 현 revision만, session별 1표, 충돌을 분모로 포함, 승인된 변경 없음은 반대증거; 수정/삭제 재계산. 빈도와 발화 시각 tie 표시만, strict majority≥2는 검토 후보일 뿐 자동 적용 없음. 실제 aligned acoustic provider 없음, 발음 DB에 가짜 지문 등록하지 않음. 원본 local3c298245605ff77da8147a1b38a8017574747a45, 별도 owner-opened edit dialog read-only top3 후보 UI 개발 및 host SQL31/31 성공, 아직 공식 Android/실기 미검증.
- #1265 exact CI 통과 후 기술 발표 연구 공식 병합 0ca8b635fe3550dbab652703a484e6462d43575d. 실제 MBC 뉴스 브라우저 페이지는 자동 더빙 표시 및 자막 미제공으로 정답 평가 부적합, 앱 엔진으로 음원 입수/전달 확인되지 않음. 해당 영상으로 인식률을 산출하거나 학습하지 않음. 사용자의 구체 원문·미디어·사적 음성·식별정보 미포함.
- R6/R7 #1264 source Android CI 중, r1430 [51738609152](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51738609152) 서명 APK159944947274와 동일 APK 실행159947425185 성공, 업그레이드/MCP 및 공개 배포 미확인. 연구와 배포 검증 독립 유지.

## R3/R5 — 2026-12-25 15:44 KST, 주방 잡음과 실제 경쟁 경험 참고

- 경쟁 제품 [Pickle 공식 소개](https://www.pickle.com/help/start/what-is-pickle)와 [개인정보 안내](https://www.pickle.com/privacy-policy): 대화·음성 통화·자체 브라우저 및 전화 수행을 설명한다. 물리 공폰 직접 제어 혹은 주방 소음 인식률과 알고리즘 직접 증거는 미확인. 설거지 소음 속 대화 품질을 독립 비교의 가설로 둔다. 계정 접속/전화/사용자 음원 전송/경쟁사 측정 없음. [JoCoding 실전 업무 자동화 가이드](https://jocoding.net/macbookguyver/enjoycouple/): 지속 실행 기기, 원격 작업, 결과 검증과 스케줄·이벤트, 인간 검토 중요. 별도 실험/개발 참고로 활용하며 영상/프롬프트 복사 학습이나 외부 서비스 작업 자동 수행은 하지 않는다.
- [주방 환경음 실제 시험](kitchen-noise-pilot/README.md): 저자 public-domain 수도물/그릇 정리 Ogg를 합성(실제 동시 설거지 녹음 아님), 새로운 FLEURS 4 일반 발화 132 문자/40 실제 모델 호출, clean CER10/132=7.58%, 디지털 -18dB 감쇠11/132=8.33%(실제 속삭임 아님). +10dB raw19→Wiener22(14.39→16.67%),0dB48→54(36.36→40.91%). 대상음성 없음 조건 출력 글자124→303,281→408 (정답 분모0, CER undefined); 양성4/4→3/4,4/4→4/4. 별도 소음-only profile 고정 Wiener는 두 조건 모두 오류 증가, 자동 적용하지 않는다. Report SHA03bef048dab533b32ccac74099bf1f806b7025499990437dc1d18d8fb9c08caf, agent local836dd309c7a5778626dc75700e3f97eab76f7509, 사전등록3ada526, 자산 없는4 tests. 실제 Pickle/Fold5 품질·속삭임 평가 또는 우위 입증 아님.
- #1266 공개 [속삭속기 연구노트](RESEARCH_NOTEBOOK.md)와 README 공식 병합 d73b2db6b6123481205ffccf042c1d4d7fc57563 확인. #1267 교정 후보 UI PR 진행: 사용자 편집 대화창의 현재 revision에 대해서만 read-only top3, SQL31/31, Android CI 미완료. #1264 Android CI 대기 및 r1430 공식 공개 미확인(서명·정확 APK 실행·업그레이드 통과). 실제 acoustic DB 학습 증거 아님.

## R2/R5/R6/R7 — 2026-12-25 15:58 KST, 종합 영상 유사 음성·실제 native 경로 검증

- [공개 기술 발표 세 편 실측](technical-multi-video/README.md): FOSDEM 2026 WebAssembly/Kubernetes, Gitoxide, Rust Coreutils/Ubuntu, 각각 YouTube 대응 링크와 공식 CC BY-SA speech recording 범위만 사용(공식 발표자 녹화 동의; 실제 YouTube stream 아님). 154.52초/검수 미확인 VTT 416단어, 12 실제 decode, zero empty; 일반 greedy/beam5 일치372/378(89.42/90.87%), edits51/45, 1.5x greedy/beam5 370/376(88.94/90.38%), edits57/48. 기술 phrase types 1x9/11, 1.5x beam5 10/11, 실제 단어 recall/accuracy 아님. Host median beam5 decode5.316/3.968s, RTF .118/.116, setup/변환 제외. Report SHAa4086fa0f45b3fa2c7b37e7c3d5c36e65967c512a4b5e55b62139ef31f58bd22, manifest SHA36c59c01bde58455c8575f1cf901cf3ab7a32cb482c3dcc2f0f50745ae50734e, agent local2df704689e8b466cb0f0fe83854f29740fe346bc. 원음/전사/출력 전문 저장 안 함.
- [한국어 방송 자료 접근·권리 검토](korean-media-source-survey/README.md): 국내 전문 자료 및 KOGL1 경제 브리핑 일부 로그인·직접 자료 이용/제3자 권리가 미확인. 자연 구어 후보 otoSpeech CC BY4.0은 manual gated 및 전사 없음. 구체 소스 확인은 신규 실제 측정 아님; 0회 신규 ASR, CER/coverage/latency null. 기존 공개 한국어 낭독·혼합 실측과 비교하되 실제 앵커/금융 방송 점수라고 하지 않는다. Agent local8418853bc519515c15f186e62703b0856c8f9eb4.
- [실제 AppBot native host 경로](native-host-speech/README.md): official clean faeed6a4, Whisper.cpp v1.9.6 actual bridge, current pinned small multilingual Q5_1 / Silero exact hashes, Kotlin API34 host/CPU. App Silero→20ms frame bounded endpoint→fixed-ko greedy lexical JNI; 9/9 실제 runs, 이전 승인 FLEURS 2개(78chars), 공개 FOSDEM 영어 caption28단어(검수 미확인) 일부. Korean 1/1.5/2x CER5/9/14 of78(6.41/11.54/17.95%), 각각 two endpoints, host RTF .473/.427/.399. English forced-ko caption disagreement16/28,28/28,28/28, host RTF5.22/3.24/3.22, worst single JNI37.711s, setup .58–2.15s. 영문 normalized output 13/1/0; 비영어 결과 제외한 caption 지표, true WER 아님. Leading silence false endpoint0, 전부 기록, 실제 phone/Android mic/queue pacing/IME/YouTube stream 시험 아님. Report SHA0db85a0e423d2372f4734b64d09aaa56a298f85fc0cc4981f285b49c2e1a8764, agent local f0e2e3f36256c494de3501b95c90fe4b7f74af69. 실제 forced-ko 영문 병목 확인, 별도 host-only EN/auto 대조 후 판단. 제품 언어 default 및 권한 변경 없음.
- #1268 kitchen 연구 공식 faeed6a4 병합. r1430 API36 runtime emulator 메모리 부족으로 앱 종료, 첫 공개 job 생략; 실패 job 재실행159956670065 PASS, 공개 job159958440673 PASS. [공식 immutable r1430](https://github.com/kiexpert/wkappbot-sdk/releases/tag/android-appbot-r1430), source c00b315fb8cf09fdd08402b44528cc92be9c0982/run51738609152, metadata 7.14.391.1430 SHA2562a1a1868fac45ff4c9304d43d7edab405a1cd594fdc5f9e5832b7e5b773b75cc와 release digest 일치. 기기 설치는 미확인. #1264 정확 Android·Security CI 성공, 공식 병합 bd14ed0e8532cf61298c8b332d1419e17eced615, main r1434 [51743469872](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51743469872) 시작. #1267 검수 지속; source/서명/공개/실기 단계 구분.

## R2/R5 — 2026-12-25 16:04 KST, native 언어 모드 동일 입력 대조

- #1270 연구 공식 병합 `905ac428f18f6fc160a2c3e56449c0577c5f2d44`. [실제 native 언어 비교](native-host-speech/language-review/README.md): 기존 고정 한국어 JNI와 **오직 p.language literal**을 바꾼 host-only EN/AUTO 후보. 동일 pinned 모델/PCM/endpoint, 9 이전+21 신규=30 rows, 36 lexical endpoints, 빈 출력0. 10 비교군 동일 input SHA/endpoint spans 확인. 기존과 같은 FLEURS 두 녹음 및 공개 기술 발표, 별개 시간 구간 같은 발표자의 holdout; 독립 화자/사람 전사 검수 아님.
- 영어 1/1.5/2x caption edits (28단어) KO16/28/28 → EN/AUTO7/7/10. 1x host50.529→3.450s(EN), AUTO13.410s; 2x EN14.124s 여전히 RTF2.906. 같은 발표 13.52초 비중첩 holdout, 43 caption words, KO41 errors → EN/AUTO3; host11.646/3.925/13.056s. 한국어 78chars 1/1.5/2x KO/AUTO5/9/14 errors 동일, AUTO host 약2–4배 느림. EN 한국어 오류192/215/195(삽입 포함). 영어 정규화 비영어 제외 caption 지표이며 정확한 WER 아님. 실제 Fold5 성능/속삭임/독립 혼합 언어/경쟁사 대비 입증 아님.
- Report SHA `2a4c45f7bbece0efc68848343cd3e33193a27db88a7e0e8aebebf67d71d4a32a`, 원본 로컬 c25f104f82c5da2cf508419e38c58279b4a41ac2; source-only CI regression. 기본 자동/영어 전환 금지; 다음 독립 bilingual/noise 및 가벼운 언어 추정/검토 후보 실험. 제품/기기/오디오 보관 정책 변경 없음.

## R2/R3/R5/R6 — 2026-12-25 16:16 KST, 저비용 언어 판별·익명 화자 연결 및 UI 상태

- #1271 연구 CI Security51744586702/Tempo51744586832 성공, 공식 848b61fcebe9d184d70b1b2404447ea577383f77 병합. [조기 언어 판별](native-host-speech/early-lid-sector/README.md): 실제 17 classification conditions, 13 paired LID calls, 18 heldout exact native decodes/18 endpoints/0 empty. pinned 모델/PCM 동일, 192 vs 1500 frames host classifier median .876 vs6.493초(7.41x), 실제 prefix acquisition 2.592–4초 별도; live end-to-end 아님. 순수 언어 11조건9 correct/2 abstain/0 wrong accepted, 짧은 두 조건·무음·white noise 모두 abstain, 영어0dB 합성 noise도 abstain. English held-out 49 caption words KO48/AUTO7/modeled choice33 errors, KO chars83 모두0, mixed 176chars KO50/AUTO51/modeled51; conservative missed Coreutils, HiKE545 actual host43.753→1.890s EN one extra error7→8/102. Modeled summed command/capture compute not device or integrated pipeline. Report SHA9201d57962ca56aa9d66726a7162960053698780ee71eb5cc303ce4e09822431, local e62cd157fab13878b1a931acd02f7d831e1dfb13. No global automatic switch.
- [실제 한국어 음성 겹침 연결](../anonymous-speaker-study/overlap-links/README.md): Zeroth CC BY4 신규 8 recordings, earlier 229 rows excluded, four mixtures, 3s windows/1.5s stride. 8/8 adjacent oracle link correct but raw index baseline also8/8; both source separation SI-SDR positive7/8, worst -2.758dB. Single-speech negative2/4 falsely links two outputs: no evidence to assign real track keys or direction. Host separator9.233s /36 processed audio seconds (24 unique mixture), no actual Fold5. Report SHA9af79b39d347788a3fe1464c27f92df23b7d5efad6e33d8c8468408662b99377, local b0f1bd806ce922c3e855c09c7ada4776ec395f35, 6/6 unit tests. No persisted voiceprint, source location or production provider.
- 16:03 user reports new installation (exact version unverified) and UI row tremor. #1273 exact ace6f07e2af20c5f1cb44c6ac98d50f8fa33818c, stable existing compact live row; current real ACTIVE state waiting/processing text, no fake listening/assignment. JVM183/183 Android test-source API34 compile PASS; actual Android CI pending. #1267 original Android/security PASS, combined exact head 78eb81d11fed7c2cc2d01321f48b80c0ab76b121 tree45b2d7cbffbe277772322392b4abc251f67d09a8, local JVM183/183 SQL31/31, new CI. #1274 actual concurrent capture/ASR/hint only, exact 55df84d11a7b636c8207ed5f89717d3606d8ed55, agent host186/186 SQL20/20, stacked CI pending. No actual release yet. [State evidence contract](dictation-ui-contracts/DICTATION-PROCESSING-STAGES.md); [anonymous clock/alias/color/shadow](dictation-ui-contracts/DICTATION-SOURCE-PSEUDONYMS.md) screen front0/right3/back6/left9, 12 sectors with uncertainty/abstention, genuine source track aliases and rainbow rotation gray anonymous/noise, no background fill, accessible contrast/shadow. Actual current producer IDs null so no fabricated colors/names/bearings. No private audio/data access.

## R2/R3/R5 — 2026-12-25 16:23 KST, 별도 음성 근거와 불확실 언어 재검토

- #1275 실제 연구 CI 성공 후 공식 e45131bdf482657c8fef08aef1f383e96ad56d76 병합. [Optional second prefix](native-host-speech/second-prefix-sector/README.md) 19/19 actual classification conditions, 4/4 second attempts disjoint, 11 policy assertions, fresh pure3/4→4/4, fresh natural mixed route3/4→4/4 (no single truth or ASR accuracy). Korean resolved .555→.989, second input ends6.976s, compute1.581s. Prior English Core still abstained, no English recall gain. 0dB synthetic, short/silence/noise controls; equal-RMS mixed voices first EN p.976 cannot prove one source/language. Added classifier median .725s plus acquisition 2.56–2.976s; fresh compute +26%, no phone/queue/ASR test. Report997418bf7da2402817380a575881796d8675f1f58bd56348d2dda451f6220ca3, agent edc7f91aef33e44f53f7d387c32e7346eb8a4627. No automatic switch.
- [Independent source count](../anonymous-speaker-study/source-count-review/README.md) 10 groups (dev4, heldout6), earlier overlap waveform hashes disjoint, 50 actual model windows; 27 threshold combinations, no dev-valid positive with zero negative false. Separate group heldout equal/−12dB6/6 baseline links, single2/3 & public-domain faucet1/3 & silence0/3 false, all-abstain 0/6 true isn't improvement. Report c9fbc9a392fbba93fa93b87d429e5485a4f830afcc118203e5feabbb6a1fc432 agent218757376c44a35b344fd3c340f94669e9f9e33b. Independent source count/track not proven.
- [Per-output actual VAD](../anonymous-speaker-study/source-vad-review/README.md) exact same panel additional diagnostic (not independent validation), Silero v6 pinned MIT, 50 separator windows/100 VAD calls, host VAD1.003s aggregate, separator33.848s. Fixed simultaneous voice frames threshold .5 /10% /160ms: heldout same positives6/6 remain, single false2/3→1/3, faucet1/3→0/3, silence0/3 unchanged; false3/9→1/9. Dev selected zero-false rule still none. Useful noise review evidence but remaining single-source false; no actual source provider, no default promotion or private data. Report6f409a05f42e480006d08ef011ebea6a4c563400a634ae76b96da9aeb0cd661b, agent084de4d69c1f61a97fcc31d0e6bbd8796212852e. Next separate voice/noise/overlap data, real source count proof and device compute needed.

- 16:24 사용자 최종 표시 의도: 글자색은 모두 동일, 실제 화자별 색은 은은한 그림자만, 약한 blur, 익명/확정 잡음 회색, 배경칠 없음. [표시 규격](dictation-ui-contracts/DICTATION-SOURCE-PSEUDONYMS.md) 갱신, 아직 실제 제품 변경 아님.

## R3/R6/R7 — 2026-12-25 16:28 KST, 별도 한국어 음성 및 공식 APK 검증

- #1276 exact source Security51747101858/Tempo51747101629 통과, 공식 22e8b80dfb734083f27863aecb377e4ffea4343a 병합. [고정 VAD 독립 corpus 검토](../anonymous-speaker-study/source-vad-independent/README.md): FLEURS Korean CC BY4, 이전 Zeroth와 별개 corpus, 8 fresh unique sentence IDs/audio hashes (12 prior sentence IDs/그 음원 제외; speaker identity independence 미확인). 실제 공개 PD 그릇 정리 소음, 다른 faucet source, nonoverlap offsets. 동일 고정 .5 score/10% simultaneous frames/160ms, no tuning. Equal4/4→4/4, −12dB4/4→4/4, −18dB2/4→2/4 (two already missed), single0/4, clatter1/4→0/4, silence0/4. True links10/12 유지, false1/12→0/12. 이전 single false 이력 있으므로 실제 소스 수 확정 불가, review only. 48 separator windows/96 VAD calls, host29.619/.839s, source/ASR/phone/per-person accuracy 미검증. Report SHA efab25500edcbec6ff6190c5d3520a83e843f59e1652ed8c2f6cb6880eb714e7 agent53750e4c11e19f2928ace2506e4e41b2d743eb3b, 4/4 unit verification. No default promotion or private data.
- r1434 #1264 official [run51743469872](https://github.com/kiexpert/wkappbot-sdk/actions/runs/51743469872) owner-authorized main bd14ed0e8532cf61298c8b332d1419e17eced615, emulator MCP159962050693 and Publish159971261799 SUCCESS; all required jobs pass. [Immutable APK r1434](https://github.com/kiexpert/wkappbot-sdk/releases/tag/android-appbot-r1434), version7.14.396.1434 code1434, SHA2563c732f9c4856826b2d6a79d42323314515c87e7f205381188db799b729bac94f, release API body/source/run/asset digest and metadata exact match. User link delivered16:27; install/actual latency unverified. r1434 is refresh event, not stable-row repair. #1267+1273 actual Android CI pending.
- #1277 shadow-only product candidate exact dc368f6a49eb6eaa530da21cda6bcc67d29f6aeb stacked on #1274, actual current anonymous text neutral gray shadow, foreground/row pitch/status unchanged. Host187/187 and Android instrumentation source compile passed, actual light/dark/large font Compose fixture CI needed. No invented source labels or colors. 7 colors cycle without source cap per user; real independent stream provider still unverified.

## R3/R5/R6 — 2026-12-25 16:38 KST, 실제 화자 활동 공급자 1차 출처 조사

- [Primary-source model/runtime survey](diarization-provider-review/README.md): NVIDIA Nemotron3 8 anonymous activity slots, 10ms cadence, .32/.64/1.04s model input buffer, published GPU benchmark only, 107MB Q8 candidate, OpenMDW1.1 model/Apache2 runtime. API frame history ~20min and accumulating segments require bounded/purged state; Android/KO whisper proof absent. Compact pyannote/diart comparator and sherpa-ONNX offline API distinction, Conv-TasNet/SepFormer waveform separation not the same task. Current production null source key/ch0 ASR, #1279 source-tagged UI seam not live diarization. No model execution/download; independent QA plan for overlap DER/false births/slot swaps/unknown, current route/capture epoch, actual handset queue/drop/thermal and no private data persistence. Source-only primary survey; no generalization/default promotion.
- #1278 fixed VAD independent corpus official a7d7e18c3788e116457ac6d4f832f178b9783632 after actual Security/Tempo pass. #1279 stable source-local live row proposal head3e09c1fcde826561ddb4ac56e43ff49bdfcb63e8, host189/189, Android instrumentation source compile pass, Compose/emulator pending; source provider actual unverified.

### 다음 순서 (동시에 진행)

1. R2 독립 실제 한국어 속삭임 말뭉치 확보와 전사 정답 검수; R4 두 모델 합의의 과도한 검토 부담을 독립 출처 기반 평가로 낮추기.
2. R1 충돌이 많은 후보의 복수 가능성 유지와 자소/음절 경계의 실제 음향 근거; R3 소음/중첩 대조에서 낮은 발화를 살리는 비교 검증.
3. R6/R7 실제 Android 배포 빌드·서명/패키지·공식 배포 검증 및 합법적으로 승인된 실기 받아쓰기/IME/줄간격 회귀 검사; R5 실제 입력부터 화면까지 지연과 누락/발열 측정.
4. 경쟁 엔진 9배 도전 목표를 동등 입력의 독립 조건에서 평가. 측정 전 목표를 달성했다고 부르지 않는다.

## 후속 연구 기록 양식

- 날짜(시간대), 작업 ID 및 가설:
- 출처/권한/독립 분할, 모델과 입력 버전/해시, 비교 조건:
- 실행 증거(커밋/CI/결과 파일/해시)와 실제 지표(분모 포함):
- 반례, 미측정 한계, 기본 적용/검토 후보의 결정:
- 제품 상태: 소스/Android 빌드/서명 APK/공식 배포/실기 확인 각각:
- 다음 독립 검증과 안정판 배포 단계:
