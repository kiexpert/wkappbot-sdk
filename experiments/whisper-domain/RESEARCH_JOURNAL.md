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
